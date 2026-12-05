package com.linkecosystem.linkviewer.ui.browser

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.view.animation.AnimationUtils
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.MainActivity
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.databinding.FragmentBrowserDialogBinding
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs

class BrowserDialogFragment : DialogFragment() {

    private var _binding: FragmentBrowserDialogBinding? = null
    private val binding get() = _binding!!

    private lateinit var historyDb: BrowserHistoryDb
    private lateinit var bookmarkDb: BrowserBookmarkDb
    private lateinit var downloadDb: BrowserDownloadDb
    private lateinit var printedPdfDb: BrowserPrintedPdfDb
    private lateinit var prefs: BrowserPrefs

    // ── Tab state ─────────────────────────────────────────────────────────────
    private val tabs = mutableListOf<BrowserTab>()
    private var currentTabIndex = -1

    // ── UI state ──────────────────────────────────────────────────────────────
    private var showingPrivateTabs = false
    private var activePanel: View? = null   // currently visible panel
    private var pageBlockedCount = 0        // per-page blocked counter

    private val uiHandler = Handler(Looper.getMainLooper())
    private var zoomBadgeRunnable: Runnable? = null

    companion object {
        const val TAG = "BrowserDialogFragment"
        private const val EXTRA_URL = "extra_url"

        var sessionWidthPx = -1
        var sessionHeightPx = -1

        // Snapshot of the tabs taken when the browser is minimized. If the
        // hosting activity is re-created while the browser is minimized, the
        // dialog window (and its WebViews) can be torn down by the system;
        // this snapshot lets us rebuild every tab instead of starting blank.
        private var minimizedTabs: List<MinimizedTab>? = null
        private var minimizedIndex: Int = -1
        private var hasMinimizedSession: Boolean = false

        fun newInstance(url: String? = null) = BrowserDialogFragment().apply {
            arguments = Bundle().apply { if (url != null) putString(EXTRA_URL, url) }
        }

        /**
         * Opens the browser, reusing the minimized instance when one is alive
         * in [activity]. Used by both MainActivity and ReaderActivity so a
         * minimized session is never replaced by a fresh, empty browser.
         */
        fun open(activity: FragmentActivity, url: String? = null) {
            val existing = activity.supportFragmentManager
                .findFragmentByTag(TAG) as? BrowserDialogFragment
            if (existing != null && existing.isAdded) {
                existing.restoreFromMinimize(url)
            } else {
                newInstance(url).show(activity.supportFragmentManager, TAG)
            }
        }

        private data class MinimizedTab(
            val url: String,
            val title: String,
            val isPrivate: Boolean
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ──────────────────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.BrowserDialogTheme)

        // Tapping outside the floating window must not dismiss the browser:
        // minimize is the only non-destructive way to leave it.
        isCancelable = false

        historyDb    = BrowserHistoryDb(requireContext())
        bookmarkDb   = BrowserBookmarkDb(requireContext())
        downloadDb   = BrowserDownloadDb(requireContext())
        printedPdfDb = BrowserPrintedPdfDb(requireContext())
        prefs        = BrowserPrefs(requireContext())

        AdBlocker.isAdBlockEnabled      = prefs.blockAds
        AdBlocker.isYtAdBlockEnabled    = prefs.blockYtAds
        AdBlocker.isTrackerBlockEnabled = prefs.blockTrackers
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentBrowserDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                onBackPressed()
            } else {
                false
            }
        }

        setupGrabHandle()
        setupResizeHandle()
        setupHeader()
        setupOmnibox()
        setupFindBar()
        setupBottomNav()
        setupSwipeRefresh()
        setupErrorLayout()
        setupHomeScreen()
        setupPanels()
        setupPageMenu()
        setupProtectionPopover()
        setupMainMenuSheet()

        if (savedInstanceState != null) {
            val urls     = savedInstanceState.getStringArrayList("tabUrls")
            val titles   = savedInstanceState.getStringArrayList("tabTitles")
            val privates = savedInstanceState.getBooleanArray("tabPrivates")
            val current  = savedInstanceState.getInt("currentTabIndex", -1)
            if (urls != null && titles != null && privates != null && current >= 0) {
                tabs.clear()
                for (i in urls.indices) {
                    val wv  = WebView(requireContext())
                    setupWebView(wv, privates[i])
                    tabs.add(BrowserTab(webView = wv, isPrivate = privates[i], title = titles[i], url = urls[i]))
                    if (urls[i].isNotEmpty()) wv.loadUrl(urls[i])
                }
                showTab(current)
                return
            }
        }

        // The dialog window can be torn down while minimized (for example on an
        // activity re-creation). Rebuild the last visible session rather than
        // silently starting a new, empty tab.
        val session = if (hasMinimizedSession) minimizedTabs else null
        if (!session.isNullOrEmpty() && tabs.isEmpty()) {
            tabs.clear()
            for (tab in session) {
                val wv = WebView(requireContext())
                setupWebView(wv, tab.isPrivate)
                tabs.add(BrowserTab(webView = wv, isPrivate = tab.isPrivate, title = tab.title, url = tab.url))
                if (tab.url.isNotEmpty()) wv.loadUrl(tab.url)
            }
            showTab(minimizedIndex.coerceIn(0, tabs.size - 1))
            hasMinimizedSession = false
            return
        }

        if (tabs.isEmpty()) addNewTab(arguments?.getString(EXTRA_URL), isPrivate = false)
        else showTab(currentTabIndex)
    }

    override fun onStart() {
        super.onStart()
        dialog?.setCanceledOnTouchOutside(false)
        val window = dialog?.window ?: return
        val dm     = resources.displayMetrics
        val w = if (sessionWidthPx  > 0) sessionWidthPx  else (dm.widthPixels  * 0.90).toInt()
        val h = if (sessionHeightPx > 0) sessionHeightPx else (dm.heightPixels * 0.75).toInt()
        window.setLayout(w, h)
        window.setGravity(Gravity.CENTER)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Never persist private-tab URLs/titles into saved instance state: the
        // bundle can be written to disk and included in backups/transfers.
        outState.putStringArrayList(
            "tabUrls",
            ArrayList(tabs.map { if (it.isPrivate) "" else it.url })
        )
        outState.putStringArrayList(
            "tabTitles",
            ArrayList(tabs.map { if (it.isPrivate) "" else it.title })
        )
        outState.putBooleanArray("tabPrivates",   BooleanArray(tabs.size) { tabs[it].isPrivate })
        outState.putInt("currentTabIndex", currentTabIndex)
    }

    override fun onDestroyView() {
        zoomBadgeRunnable?.let { uiHandler.removeCallbacks(it) }
        zoomBadgeRunnable = null
        super.onDestroyView()
        if (isRemoving) {
            for (tab in tabs) { tab.webView.stopLoading(); tab.webView.destroy() }
            tabs.clear(); currentTabIndex = -1
        }
        _binding = null
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Grab handle drag
    // ──────────────────────────────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGrabHandle() {
        var downX = 0f; var downY = 0f
        var winX  = 0f; var winY  = 0f
        binding.grabHandleArea.setOnTouchListener { _, event ->
            val window = dialog?.window ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    winX  = window.attributes.x.toFloat()
                    winY  = window.attributes.y.toFloat()
                    binding.grabPill.setBackgroundColor(requireContext().getColor(R.color.br_dim))
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val attrs = window.attributes
                    attrs.x = (winX + event.rawX - downX).toInt()
                    attrs.y = (winY + event.rawY - downY).toInt()
                    window.attributes = attrs
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    binding.grabPill.setBackgroundColor(requireContext().getColor(R.color.br_line))
                    true
                }
                else -> false
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Resize handle
    // ──────────────────────────────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun setupResizeHandle() {
        val dm   = resources.displayMetrics
        val minW = (dm.widthPixels  * 0.35).toInt().coerceAtLeast(300.dp)
        val minH = (dm.heightPixels * 0.45).toInt().coerceAtLeast(420.dp)
        val maxW = (dm.widthPixels  * 0.97).toInt()
        val maxH = (dm.heightPixels * 0.97).toInt()

        var startX = 0f; var startY = 0f; var startW = 0; var startH = 0

        binding.resizeHandle.setOnTouchListener { _, event ->
            val window = dialog?.window ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX; startY = event.rawY
                    startW = window.attributes.width; startH = window.attributes.height; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val newW = (startW + event.rawX - startX).toInt().coerceIn(minW, maxW)
                    val newH = (startH + event.rawY - startY).toInt().coerceIn(minH, maxH)
                    window.setLayout(newW, newH); true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    sessionWidthPx  = window.attributes.width
                    sessionHeightPx = window.attributes.height; true
                }
                else -> false
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Header buttons
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupHeader() {
        binding.btnMinimize.setOnClickListener { minimize() }
        binding.btnClose.setOnClickListener { closeBrowser() }
        binding.btnTabs.setOnClickListener { togglePanel(binding.panelTabs) }
    }

    fun restoreFromMinimize(url: String?) {
        val d = dialog
        if (d != null) {
            hasMinimizedSession = false
            d.show()
            if (url != null) addNewTab(url, false)
            return
        }

        // The dialog window was detached while minimized. Rebuild this
        // fragment from the session snapshot instead of showing nothing.
        val host = activity ?: return
        val fm = host.supportFragmentManager
        if (isAdded) {
            fm.beginTransaction().remove(this).commitAllowingStateLoss()
            fm.executePendingTransactions()
        }
        newInstance(url).show(fm, TAG)
    }

    private fun minimize() {
        // Snapshot before the window is hidden so the tabs survive even if the
        // hosting activity re-creates this fragment while minimized.
        minimizedTabs = tabs.map {
            MinimizedTab(url = it.url, title = it.title, isPrivate = it.isPrivate)
        }
        minimizedIndex = currentTabIndex
        hasMinimizedSession = minimizedTabs?.isNotEmpty() == true

        (activity as? MainActivity)?.onBrowserMinimized()
        (activity as? com.linkecosystem.linkviewer.ui.reader.ReaderActivity)?.onBrowserMinimized()
        dialog?.hide()
    }

    private fun closeBrowser() {
        hasMinimizedSession = false
        minimizedTabs = null
        minimizedIndex = -1
        dismissAllowingStateLoss()
        (activity as? MainActivity)?.onBrowserClosed()
        (activity as? com.linkecosystem.linkviewer.ui.reader.ReaderActivity)?.onBrowserClosed()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Omnibox
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupOmnibox() {
        binding.urlInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                // Select all + show full URL
                binding.urlInput.selectAll()
                val wv = currentWebView()
                if (wv?.url != null) binding.urlInput.setText(wv.url)
                showSuggestions()
            } else {
                hideSuggestions()
                restoreOmniboxDisplay()
            }
        }

        binding.urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (binding.urlInput.hasFocus()) updateSuggestions(s?.toString() ?: "")
            }
        })

        binding.urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                val raw = binding.urlInput.text.toString().trim()
                if (raw.isNotEmpty()) { navigateTo(resolveUrl(raw)); hideKeyboard(binding.urlInput) }
                true
            } else false
        }

        binding.btnStop.setOnClickListener { currentWebView()?.stopLoading() }

        binding.btnShield.setOnClickListener { toggleProtectionPopover() }

        // Home screen search button focuses omnibox
        binding.homeSearchBtn.setOnClickListener {
            binding.urlInput.requestFocus()
            showKeyboard(binding.urlInput)
        }
    }

    private fun resolveUrl(raw: String): String {
        return when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            !raw.contains(" ") && raw.contains(".") -> "https://$raw"
            else -> {
                val engines = mapOf(
                    "Brave Search" to "https://search.brave.com/search?q=",
                    "Google"       to "https://www.google.com/search?q=",
                    "Bing"         to "https://www.bing.com/search?q=",
                    "DuckDuckGo"   to "https://duckduckgo.com/?q=",
                    "Startpage"    to "https://www.startpage.com/do/search?q="
                )
                val template = engines[prefs.searchEngine] ?: engines["Brave Search"]!!
                template + Uri.encode(raw)
            }
        }
    }

    private fun restoreOmniboxDisplay() {
        val wv = currentWebView()
        if (wv?.url.isNullOrEmpty() || !wv!!.isVisible) {
            binding.urlInput.setText("")
        } else {
            // Show just the host
            try {
                val host = Uri.parse(wv.url).host ?: wv.url
                binding.urlInput.setText(host)
            } catch (e: Exception) {
                binding.urlInput.setText(wv.url)
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Suggestions layer
    // ──────────────────────────────────────────────────────────────────────────

    private fun showSuggestions() {
        binding.suggestionsLayer.isVisible = true
        updateSuggestions(binding.urlInput.text?.toString() ?: "")
    }

    private fun hideSuggestions() {
        binding.suggestionsLayer.isVisible = false
    }

    private fun updateSuggestions(query: String) {
        val container = binding.suggestionsContainer
        container.removeAllViews()
        val ctx = requireContext()
        val isPrivate = currentTab()?.isPrivate == true

        if (query.isEmpty()) {
            // Header
            val header = TextView(ctx).apply {
                text = if (isPrivate) "Bookmarks" else "Recent"
                setTextColor(ctx.getColor(R.color.br_muted))
                textSize = 12.5f
                setPadding(4.dp, 8.dp, 4.dp, 6.dp)
            }
            container.addView(header)

            val entries = if (isPrivate) bookmarkDb.getAll().take(4) else historyDb.getRecent(4)
            if (entries.isEmpty()) {
                addEmptySuggestion(container)
            } else {
                for (e in entries) {
                    when (e) {
                        is BookmarkEntry  -> addSuggestionRow(container, e.title, e.url, false, e.url)
                        is HistoryEntry   -> addSuggestionRow(container, e.title, e.url, true, e.url)
                    }
                }
            }
        } else {
            // First row: search / go-to
            val isUrl = !query.contains(" ") && query.contains(".")
            addSearchRow(container, query, isUrl)

            // Bookmarks
            val bmarks = bookmarkDb.getAll().filter {
                it.title.contains(query, ignoreCase = true) || it.url.contains(query, ignoreCase = true)
            }.take(5)
            for (b in bmarks) addSuggestionRow(container, b.title, b.url, false, b.url)

            // History (not for private)
            if (!isPrivate) {
                val hist = historyDb.getRecent(150).filter {
                    it.title.contains(query, ignoreCase = true) || it.url.contains(query, ignoreCase = true)
                }.take(5 - bmarks.size)
                for (h in hist) addSuggestionRow(container, h.title, h.url, true, h.url)
            }
        }
    }

    private fun addEmptySuggestion(container: LinearLayout) {
        val v = TextView(requireContext()).apply {
            text = "Suggestions from your bookmarks and history show up here."
            setTextColor(requireContext().getColor(R.color.br_dim))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(8.dp, 24.dp, 8.dp, 8.dp)
        }
        container.addView(v)
    }

    private fun addSearchRow(container: LinearLayout, query: String, isUrl: Boolean) {
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dp, 10.dp, 8.dp, 10.dp)
            setBackgroundColor(ctx.getColor(R.color.br_accent_soft))
            isClickable = true; isFocusable = true
        }
        val tile = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(38.dp, 38.dp)
            setBackgroundResource(R.drawable.bg_br_favicon_tile)
        }
        val icon = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(20.dp, 20.dp, Gravity.CENTER)
            setImageResource(R.drawable.ic_search)
            setColorFilter(ctx.getColor(R.color.br_muted))
        }
        tile.addView(icon)
        row.addView(tile)

        val textBlock = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(12.dp, 0, 0, 0) }
        }
        val line1 = TextView(ctx).apply {
            text = if (isUrl) "Go to ${Uri.parse("https://$query").host ?: query}" else "Search for \"$query\""
            setTextColor(ctx.getColor(R.color.br_text)); textSize = 14.5f; setTypeface(null, android.graphics.Typeface.BOLD)
            ellipsize = android.text.TextUtils.TruncateAt.END; maxLines = 1
        }
        val line2 = TextView(ctx).apply {
            text = if (isUrl) "https://$query" else prefs.searchEngine
            setTextColor(ctx.getColor(R.color.br_muted)); textSize = 12.5f
            ellipsize = android.text.TextUtils.TruncateAt.END; maxLines = 1
        }
        textBlock.addView(line1); textBlock.addView(line2)
        row.addView(textBlock)

        row.setOnClickListener {
            navigateTo(resolveUrl(query))
            hideSuggestions(); hideKeyboard(binding.urlInput)
        }
        container.addView(row)
    }

    private fun addSuggestionRow(container: LinearLayout, title: String, sub: String, isHistory: Boolean, fillUrl: String) {
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dp, 10.dp, 8.dp, 10.dp)
            isClickable = true; isFocusable = true
        }
        val tile = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(38.dp, 38.dp)
            setBackgroundResource(R.drawable.bg_br_favicon_tile)
        }
        val icon = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(18.dp, 18.dp, Gravity.CENTER)
            setImageResource(if (isHistory) R.drawable.ic_history else R.drawable.ic_bookmark)
            setColorFilter(ctx.getColor(R.color.br_muted))
        }
        tile.addView(icon)
        row.addView(tile)

        val textBlock = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(12.dp, 0, 0, 0) }
        }
        val t = TextView(ctx).apply {
            text = title; setTextColor(ctx.getColor(R.color.br_text))
            textSize = 14.5f; setTypeface(null, android.graphics.Typeface.BOLD)
            ellipsize = android.text.TextUtils.TruncateAt.END; maxLines = 1
        }
        val s = TextView(ctx).apply {
            text = sub; setTextColor(ctx.getColor(R.color.br_muted))
            textSize = 12.5f
            ellipsize = android.text.TextUtils.TruncateAt.END; maxLines = 1
        }
        textBlock.addView(t); textBlock.addView(s)
        row.addView(textBlock)

        // Arrow-up-left fill button
        val fillBtn = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(32.dp, 32.dp)
            setImageResource(R.drawable.ic_arrow_forward)
            setColorFilter(ctx.getColor(R.color.br_dim))
            setOnClickListener { binding.urlInput.setText(fillUrl) }
        }
        row.addView(fillBtn)

        row.setOnClickListener {
            navigateTo(fillUrl)
            hideSuggestions(); hideKeyboard(binding.urlInput)
        }
        container.addView(row)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Find bar
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupFindBar() {
        binding.btnFindClose.setOnClickListener { closeFindBar() }
        binding.btnFindNext.setOnClickListener {
            currentWebView()?.findNext(true)
        }
        binding.btnFindPrev.setOnClickListener {
            currentWebView()?.findNext(false)
        }
        binding.findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                currentWebView()?.findAllAsync(s?.toString() ?: "")
            }
        })
    }

    private fun openFindBar() {
        hidePageMenu()
        binding.findBar.isVisible = true
        binding.findInput.requestFocus()
        showKeyboard(binding.findInput)
    }

    private fun closeFindBar() {
        binding.findBar.isVisible = false
        currentWebView()?.clearMatches()
        hideKeyboard(binding.findInput)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Bottom navigation
    // ──────────────────────────────────────────────────────────────────────────
    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setColorSchemeColors(requireContext().getColor(R.color.br_accent))
        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(requireContext().getColor(R.color.br_bg))
        // Only allow pull-to-refresh when the active WebView is scrolled to the very top
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            val wv = currentWebView()
            if (wv == null || !wv.isVisible) return@setOnChildScrollUpCallback true
            wv.scrollY > 0
        }
        binding.swipeRefresh.setOnRefreshListener {
            currentWebView()?.reload()
        }
    }


    private fun setupErrorLayout() {
        binding.btnErrorReload.setOnClickListener {
            binding.errorLayout.isVisible = false
            binding.webviewContainer.isVisible = true
            currentWebView()?.reload()
        }
    }


    private fun setupBottomNav() {
        binding.btnBack.setOnClickListener {
            if (activePanel != null) { hideAllPanels(); return@setOnClickListener }
            val wv = currentWebView()
            if (wv?.canGoBack() == true) wv.goBack()
            else if (wv?.isVisible == true) showHome()
        }
        binding.btnForward.setOnClickListener {
            currentWebView()?.let { if (it.canGoForward()) it.goForward() }
        }
        binding.btnHome.setOnClickListener {
            hideAllPanels(); showHome()
        }
        binding.btnDownloads.setOnClickListener { togglePanel(binding.panelDownloads) }
        binding.btnNavMenu.setOnClickListener { showMainMenuSheet() }
    }

    private fun updateNavButtons() {
        val wv = currentWebView()
        val onPage = wv?.isVisible == true
        binding.btnBack.alpha    = if (onPage && wv!!.canGoBack())    1f else 0.28f
        binding.btnForward.alpha = if (onPage && wv!!.canGoForward()) 1f else 0.28f

        val onHome = !onPage
        binding.iconHome.setColorFilter(
            requireContext().getColor(if (onHome && activePanel == null) R.color.br_accent else R.color.br_muted)
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Home screen
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupHomeScreen() {
        // Home bookmarks grid — 4 columns
        val layoutMgr = GridLayoutManager(requireContext(), 4)
        binding.homeBookmarksGrid.layoutManager = layoutMgr
        refreshHomeBookmarks()
    }

    private fun refreshHomeBookmarks() {
        val bookmarks = bookmarkDb.getAll()
        if (bookmarks.isEmpty()) {
            binding.homeBookmarksEmpty.isVisible = true
            binding.homeBookmarksGrid.isVisible  = false
        } else {
            binding.homeBookmarksEmpty.isVisible = false
            binding.homeBookmarksGrid.isVisible  = true
            binding.homeBookmarksGrid.adapter = HomeBookmarkAdapter(bookmarks.take(8)) { url ->
                navigateTo(url)
            }
        }
    }

    private fun showHome() {
        val tab = currentTab() ?: return
        tab.url = ""
        currentWebView()?.isVisible = false
        binding.homeLayout.isVisible = true
        binding.urlInput.setText("")
        refreshHomeBookmarks()
        updateNavButtons()
        updateShieldIcon()

        // Private mode adjustments
        val isPrivate = tab.isPrivate
        binding.homeLogoIcon.setImageResource(if (isPrivate) R.drawable.ic_night else R.drawable.ic_link)
        binding.homeTitle.text = if (isPrivate) "Private browsing" else "Link Browser"
        binding.homePrivateSub.isVisible = isPrivate
        binding.homeBookmarksGrid.isVisible = !isPrivate
        binding.homeBookmarksEmpty.isVisible = !isPrivate
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Panels (tabs, bookmarks, history, downloads, settings)
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupPanels() {
        // Tabs panel
        binding.btnTabsBack.setOnClickListener { hideAllPanels() }
        binding.btnCloseAllTabs.setOnClickListener { closeAllTabsOfCurrentMode() }
        binding.segNormal.setOnClickListener { showingPrivateTabs = false; refreshTabPanel() }
        binding.segPrivate.setOnClickListener { showingPrivateTabs = true; refreshTabPanel() }
        binding.btnNewTab.setOnClickListener { hideAllPanels(); addNewTab(null, false) }
        binding.btnNewPrivateTab.setOnClickListener { hideAllPanels(); addNewTab(null, true) }

        // Bookmarks panel
        binding.btnBookmarksBack.setOnClickListener { hideAllPanels() }

        // History panel
        binding.btnHistoryBack.setOnClickListener { hideAllPanels() }
        binding.btnClearHistory.setOnClickListener { confirmClearHistory() }

        // Downloads panel
        binding.btnDownloadsBack.setOnClickListener { hideAllPanels() }
        binding.segDlFiles.setOnClickListener { refreshDownloadsFiles() }
        binding.segDlPrinted.setOnClickListener { refreshDownloadsPrinted() }

        // Settings panel
        binding.btnSettingsBack.setOnClickListener { hideAllPanels() }
        setupSettingsPanel()
    }

    private fun togglePanel(panel: View) {
        if (activePanel == panel) hideAllPanels()
        else showPanel(panel)
    }

    private fun showPanel(panel: View) {
        hideAllPanels()
        activePanel = panel
        panel.isVisible = true

        // Slide-up + fade animation
        panel.translationY = 14f.dp
        panel.alpha = 0f
        panel.animate().translationY(0f).alpha(1f).setDuration(260).start()

        // Refresh content based on panel
        when (panel) {
            binding.panelTabs      -> { showingPrivateTabs = false; refreshTabPanel() }
            binding.panelBookmarks -> refreshBookmarksPanel()
            binding.panelHistory   -> refreshHistoryPanel()
            binding.panelDownloads -> { refreshDownloadsFiles() }
        }

        updateNavButtons()
        updateDownloadsTint()
    }

    private fun hideAllPanels() {
        listOf(binding.panelTabs, binding.panelBookmarks, binding.panelHistory,
               binding.panelDownloads, binding.panelSettings).forEach { it.isVisible = false }
        activePanel = null
        updateNavButtons()
        updateDownloadsTint()
    }

    // ── Tab panel ─────────────────────────────────────────────────────────────

    private fun refreshTabPanel() {
        val normalTabs  = tabs.filter { !it.isPrivate }
        val privateTabs = tabs.filter { it.isPrivate }

        // Segment labels
        binding.segNormal.text  = "Tabs ${normalTabs.size}"
        binding.segPrivate.text = "Private ${privateTabs.size}"

        // Segment highlighting
        if (showingPrivateTabs) {
            binding.segPrivate.setBackgroundResource(R.drawable.bg_br_seg_selected)
            binding.segNormal.setBackgroundColor(Color.TRANSPARENT)
        } else {
            binding.segNormal.setBackgroundResource(R.drawable.bg_br_seg_selected)
            binding.segPrivate.setBackgroundColor(Color.TRANSPARENT)
        }

        val displayTabs = if (showingPrivateTabs) privateTabs else normalTabs
        binding.btnCloseAllTabs.isVisible = displayTabs.isNotEmpty()

        // Show "Close all" or hide
        val layoutMgr = GridLayoutManager(requireContext(), 2)
        binding.tabsGrid.layoutManager = layoutMgr
        binding.tabsGrid.adapter = BrTabAdapter(
            tabs       = displayTabs,
            activeTab  = currentTab(),
            onSelected = { tab ->
                val idx = tabs.indexOf(tab)
                hideAllPanels(); showTab(idx)
            },
            onClosed = { tab ->
                val idx = tabs.indexOf(tab)
                closeTab(idx)
            }
        )
    }

    private fun closeAllTabsOfCurrentMode() {
        val toClose = tabs.filter { it.isPrivate == showingPrivateTabs }.toList()
        for (tab in toClose) {
            val idx = tabs.indexOf(tab)
            if (idx >= 0) closeTab(idx)
        }
        if (tabs.isEmpty()) { closeBrowser(); return }
        refreshTabPanel()
    }

    // ── Bookmarks panel ───────────────────────────────────────────────────────

    private fun refreshBookmarksPanel() {
        val bookmarks = bookmarkDb.getAll()
        binding.bookmarksEmpty.isVisible = bookmarks.isEmpty()
        binding.bookmarksList.isVisible  = bookmarks.isNotEmpty()
        if (bookmarks.isEmpty()) return

        binding.bookmarksList.layoutManager = LinearLayoutManager(requireContext())
        binding.bookmarksList.adapter = BrBookmarkAdapter(bookmarks,
            onClick = { url -> hideAllPanels(); navigateTo(url) },
            onDelete = { bookmark ->
                showConfirmDialog(
                    title   = "Remove bookmark?",
                    body    = "\"${bookmark.title}\" will be removed from your bookmarks.",
                    action  = "Remove"
                ) {
                    bookmarkDb.remove(bookmark.url)
                    showBrToast("Bookmark removed")
                    refreshBookmarksPanel()
                }
            }
        )
    }

    // ── History panel ─────────────────────────────────────────────────────────

    private fun refreshHistoryPanel() {
        val history = historyDb.getRecent(150)
        binding.historyEmpty.isVisible = history.isEmpty()
        binding.historyList.isVisible  = history.isNotEmpty()
        if (history.isEmpty()) return

        binding.historyList.layoutManager = LinearLayoutManager(requireContext())
        binding.historyList.adapter = BrHistoryAdapter(history,
            onClick = { url -> hideAllPanels(); navigateTo(url) }
        )
    }

    private fun confirmClearHistory() {
        showConfirmDialog("Clear history?", "All browsing history will be removed.", "Clear") {
            historyDb.clearAll()
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            showBrToast("History & cache cleared")
            refreshHistoryPanel()
        }
    }

    // ── Downloads panel ───────────────────────────────────────────────────────

    private var showingDownloadFiles = true

    private fun refreshDownloadsFiles() {
        showingDownloadFiles = true
        binding.segDlFiles.setBackgroundResource(R.drawable.bg_br_seg_selected)
        binding.segDlPrinted.setBackgroundColor(Color.TRANSPARENT)

        val downloads = downloadDb.getAll()
        binding.downloadsEmpty.isVisible = downloads.isEmpty()
        binding.downloadsList.isVisible  = downloads.isNotEmpty()
        if (downloads.isEmpty()) return

        binding.downloadsList.layoutManager = LinearLayoutManager(requireContext())
        binding.downloadsList.adapter = BrDownloadAdapter(downloads,
            onOpen = { entry ->
                val f = File(requireContext().getExternalFilesDir(null), "downloads/${entry.filename}")
                if (f.exists()) {
                    if (com.linkecosystem.linkviewer.data.model.DocumentType.isSupportedDocument(entry.filename)) {
                        com.linkecosystem.linkviewer.ui.reader.ReaderActivity.launch(
                            requireContext(),
                            android.net.Uri.fromFile(f),
                            entry.filename,
                            com.linkecosystem.linkviewer.data.model.DocumentType.fromFilenameOrUri(entry.filename).mimeType
                        )
                    } else {
                        val uri = androidx.core.content.FileProvider.getUriForFile(
                            requireContext(), "${requireContext().packageName}.fileprovider", f)
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "*/*")
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(intent)
                    }
                }
            },
            onDelete = { entry ->
                showConfirmDialog("Remove download?", "\"${entry.filename}\" will be removed.", "Delete") {
                    // Delete from DB + file
                    val db = downloadDb.writableDatabase
                    db.delete("downloads", "id = ?", arrayOf(entry.id.toString()))
                    refreshDownloadsFiles()
                }
            }
        )
    }

    private fun refreshDownloadsPrinted() {
        showingDownloadFiles = false
        binding.segDlPrinted.setBackgroundResource(R.drawable.bg_br_seg_selected)
        binding.segDlFiles.setBackgroundColor(Color.TRANSPARENT)

        val pdfs = printedPdfDb.getAll()
        binding.downloadsEmpty.isVisible = pdfs.isEmpty()
        binding.downloadsList.isVisible  = pdfs.isNotEmpty()
        if (pdfs.isEmpty()) {
            binding.downloadsEmpty.isVisible = true
            (binding.downloadsEmpty.getChildAt(1) as? TextView)?.text = "No printed pages"
            (binding.downloadsEmpty.getChildAt(2) as? TextView)?.text = "Choose \"Save page as PDF\" from the page menu to keep a copy of any page here."
            return
        }

        // Reuse BrDownloadAdapter with adapter for printed PDFs
        binding.downloadsList.layoutManager = LinearLayoutManager(requireContext())
        binding.downloadsList.adapter = BrPrintedPdfAdapter(pdfs,
            onOpen = { pdf ->
                val f = File(requireContext().getExternalFilesDir(null), "printed_pdfs/${pdf.filename}")
                if (f.exists()) {
                    try {
                        com.linkecosystem.linkviewer.ui.reader.ReaderActivity.launch(requireContext(), f.absolutePath)
                    } catch (e: Exception) { /* fallback */ }
                }
            }
        )
    }

    private fun updateDownloadsTint() {
        val panelOpen = activePanel == binding.panelDownloads
        val tint = if (panelOpen) requireContext().getColor(R.color.br_accent) else requireContext().getColor(R.color.br_muted)
        binding.iconDownloads.setColorFilter(tint)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Settings panel
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupSettingsPanel() {
        with(binding) {
            toggleBlockAds.isChecked      = prefs.blockAds
            toggleBlockYt.isChecked       = prefs.blockYtAds
            toggleBlockTrackers.isChecked = prefs.blockTrackers
            toggleZoomAll.isChecked       = prefs.enableZoomAll
            toggleShowFab.isChecked       = prefs.showFab
            toggleAskDownload.isChecked   = prefs.askDownloadLocation
            valSearchEngine.text          = prefs.searchEngine
            valHomepage.text              = if (prefs.blankHomepage) "Blank page" else "Link Home"
            valSaveLocation.text          = prefs.saveLocation

            toggleBlockAds.setOnCheckedChangeListener { _, v ->
                prefs.blockAds = v; AdBlocker.isAdBlockEnabled = v
            }
            toggleBlockYt.setOnCheckedChangeListener { _, v ->
                prefs.blockYtAds = v; AdBlocker.isYtAdBlockEnabled = v
            }
            toggleBlockTrackers.setOnCheckedChangeListener { _, v ->
                prefs.blockTrackers = v; AdBlocker.isTrackerBlockEnabled = v
            }
            toggleZoomAll.setOnCheckedChangeListener { _, v ->
                prefs.enableZoomAll = v
                applyZoomSettingToCurrentTab()
            }
            toggleShowFab.setOnCheckedChangeListener { _, v ->
                prefs.showFab = v
                (activity as? MainActivity)?.updateFabVisibility(v)
            }
            toggleAskDownload.setOnCheckedChangeListener { _, v ->
                prefs.askDownloadLocation = v
            }

            rowSearchEngine.setOnClickListener { showSearchEnginePicker() }
            rowHomepage.setOnClickListener {
                prefs.blankHomepage = !prefs.blankHomepage
                valHomepage.text = if (prefs.blankHomepage) "Blank page" else "Link Home"
            }
            rowClearData.setOnClickListener { confirmClearHistory() }
            rowSaveLocation.setOnClickListener { /* TODO: save location picker */ }
        }
    }

    private fun showSearchEnginePicker() {
        val engines = listOf("Brave Search", "Google", "Bing", "DuckDuckGo", "Startpage")
        val current = engines.indexOf(prefs.searchEngine).coerceAtLeast(0)
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("Search Engine")
            .setSingleChoiceItems(engines.toTypedArray(), current) { dialog, which ->
                prefs.searchEngine = engines[which]
                binding.valSearchEngine.text = engines[which]
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyZoomSettingToCurrentTab() {
        val wv = currentWebView() ?: return
        wv.settings.setSupportZoom(prefs.enableZoomAll)
        wv.settings.builtInZoomControls = prefs.enableZoomAll
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Page menu popover
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupPageMenu() {
        binding.btnMenu.setOnClickListener { togglePageMenu() }
        binding.pageMenuScrim.setOnClickListener { hidePageMenu() }

        binding.pmReload.setOnClickListener {
            hidePageMenu()
            currentWebView()?.reload()
        }
        binding.pmBookmark.setOnClickListener {
            hidePageMenu()
            toggleBookmark()
        }
        binding.pmSavePdf.setOnClickListener {
            hidePageMenu()
            printCurrentPage()
        }
        binding.pmCopyLink.setOnClickListener {
            hidePageMenu()
            val url = currentWebView()?.url ?: return@setOnClickListener
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("URL", url))
            showBrToast("Link copied")
        }
        binding.pmFind.setOnClickListener {
            hidePageMenu()
            openFindBar()
        }
        binding.pmDesktopRow.setOnClickListener {
            val wv = currentWebView() ?: return@setOnClickListener
            val isDesktop = wv.settings.userAgentString.contains("X11")
            wv.settings.userAgentString = if (isDesktop) "" else
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
            binding.pmDesktopSwitch.isChecked = !isDesktop
            wv.reload()
        }
        binding.pmDesktopSwitch.setOnCheckedChangeListener { _, checked ->
            val wv = currentWebView() ?: return@setOnCheckedChangeListener
            wv.settings.userAgentString = if (checked)
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36" else ""
            wv.reload()
        }
    }

    private fun togglePageMenu() {
        val visible = binding.pageMenu.isVisible
        if (!visible) {
            binding.pageMenuScrim.isVisible = true
            binding.pageMenu.isVisible = true
            // Update bookmark label
            val url = currentWebView()?.url
            val bookmarked = url != null && bookmarkDb.isBookmarked(url)
            binding.pmBookmark.text = if (bookmarked) "Remove bookmark" else "Bookmark this page"
            // Update disabled state when on home
            val onPage = currentWebView()?.isVisible == true
            val alpha = if (onPage) 1f else 0.35f
            listOf(binding.pmBookmark, binding.pmSavePdf, binding.pmCopyLink,
                   binding.pmFind, binding.pmDesktopRow).forEach { it.alpha = alpha; it.isEnabled = onPage }
        } else hidePageMenu()
    }

    private fun hidePageMenu() {
        binding.pageMenu.isVisible = false
        binding.pageMenuScrim.isVisible = false
    }

    private fun toggleBookmark() {
        val url   = currentWebView()?.url ?: return
        val title = currentWebView()?.title ?: url
        if (bookmarkDb.isBookmarked(url)) {
            showConfirmDialog("Remove bookmark?", "\"$title\" will be removed from your bookmarks.", "Remove") {
                bookmarkDb.remove(url)
                showBrToast("Bookmark removed")
            }
        } else {
            bookmarkDb.add(url, title)
            showBrToast("Bookmark saved")
            refreshHomeBookmarks()
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Protection popover
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupProtectionPopover() {
        binding.protToggleAds.isChecked = prefs.blockAds
        binding.protToggleTrackers.isChecked = prefs.blockTrackers
        binding.protToggleAds.setOnCheckedChangeListener { _, v ->
            prefs.blockAds = v; AdBlocker.isAdBlockEnabled = v
            updateProtectionInfo()
        }
        binding.protToggleTrackers.setOnCheckedChangeListener { _, v ->
            prefs.blockTrackers = v; AdBlocker.isTrackerBlockEnabled = v
            updateProtectionInfo()
        }
    }

    private fun toggleProtectionPopover() {
        val visible = binding.protectionPopover.isVisible
        binding.protectionPopover.isVisible = !visible
        if (!visible) updateProtectionInfo()
    }

    private fun updateProtectionInfo() {
        val total = prefs.adsBlockedCount + prefs.ytAdsBlockedCount
        binding.protectionTotal.text = "$total blocked in total"
        binding.protectionBlockedCount.text = when {
            !prefs.blockAds && !prefs.blockTrackers -> "Ad and tracker blocking is off."
            pageBlockedCount == 0 -> "Nothing blocked on this page yet."
            else -> "$pageBlockedCount ads and trackers blocked on this page."
        }
        updateShieldIcon()
    }

    private fun updateShieldIcon() {
        val allOff = !prefs.blockAds && !prefs.blockTrackers
        binding.iconShield.setColorFilter(
            requireContext().getColor(if (allOff) R.color.br_dim else R.color.br_accent)
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Main menu sheet
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupMainMenuSheet() {
        binding.menuSheetScrim.setOnClickListener { hideMainMenuSheet() }
        binding.menuNewTab.setOnClickListener { hideMainMenuSheet(); addNewTab(null, false) }
        binding.menuPrivateTab.setOnClickListener { hideMainMenuSheet(); addNewTab(null, true) }
        binding.menuBookmarks.setOnClickListener { hideMainMenuSheet(); showPanel(binding.panelBookmarks) }
        binding.menuHistory.setOnClickListener { hideMainMenuSheet(); showPanel(binding.panelHistory) }
        binding.menuDownloads.setOnClickListener { hideMainMenuSheet(); showPanel(binding.panelDownloads) }
        binding.menuSettings.setOnClickListener { hideMainMenuSheet(); showPanel(binding.panelSettings) }
    }

    private fun showMainMenuSheet() {
        binding.menuSheetScrim.isVisible = true
        binding.menuSheet.isVisible = true
        // Animate up
        binding.menuSheet.translationY = binding.menuSheet.height.toFloat() + 50f
        binding.menuSheet.animate().translationY(0f).setDuration(250).start()
    }

    private fun hideMainMenuSheet() {
        binding.menuSheetScrim.isVisible = false
        binding.menuSheet.isVisible = false
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Tab management
    // ──────────────────────────────────────────────────────────────────────────

    private fun addNewTab(url: String?, isPrivate: Boolean) {
        val wv = WebView(requireContext())
        setupWebView(wv, isPrivate)
        val tab = BrowserTab(webView = wv, isPrivate = isPrivate, title = "New Tab", url = url ?: "")
        tabs.add(tab)
        showTab(tabs.size - 1)
        if (url != null) wv.loadUrl(url)
        updateTabCount()
    }

    private fun showTab(index: Int) {
        if (index < 0 || index >= tabs.size) return

        // Capture thumbnail for outgoing tab
        if (currentTabIndex in tabs.indices) {
            val old = tabs[currentTabIndex].webView
            if (old.width > 0 && old.height > 0) {
                runCatching {
                    val bm = Bitmap.createBitmap(old.width, old.height, Bitmap.Config.ARGB_8888)
                    old.draw(Canvas(bm)); tabs[currentTabIndex].thumbnail = bm
                }
            }
        }

        currentTabIndex = index
        val tab = tabs[index]

        // Detach all WebViews
        val parent = binding.contentArea
        for (i in parent.childCount - 1 downTo 0) {
            if (parent.getChildAt(i) is WebView) parent.removeViewAt(i)
        }

        // Attach new WebView (at index 1 = behind overlays)
        tab.webView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        binding.webviewContainer.addView(tab.webView)

        pageBlockedCount = 0

        if (tab.url.isEmpty()) showHome()
        else {
            binding.homeLayout.isVisible = false
            tab.webView.isVisible = true
            restoreOmniboxDisplay()
        }

        updateNavButtons()
        updateTabCount()
        updateShieldIcon()
    }

    private fun closeTab(index: Int) {
        if (index < 0 || index >= tabs.size) return
        val tab = tabs.removeAt(index)
        tab.webView.destroy()

        if (tabs.isEmpty()) {
            // Create a fresh start-page tab so we always have at least one
            addNewTab(null, false); return
        }

        if (tab.isPrivate && tabs.none { it.isPrivate }) {
            WebStorage.getInstance().deleteAllData()
        }

        val newIdx = when {
            currentTabIndex >= tabs.size -> tabs.size - 1
            currentTabIndex == index     -> currentTabIndex.coerceAtLeast(0)
            currentTabIndex > index      -> currentTabIndex - 1
            else                         -> currentTabIndex
        }
        showTab(newIdx)
        refreshTabPanel()
    }

    private fun updateTabCount() {
        val mode = currentTab()?.isPrivate == true
        val count = tabs.count { it.isPrivate == mode }
        binding.tabCount.text = count.toString()
    }

    private fun currentTab()   = if (currentTabIndex in tabs.indices) tabs[currentTabIndex] else null
    private fun currentWebView() = currentTab()?.webView

    // ──────────────────────────────────────────────────────────────────────────
    // WebView setup
    // ──────────────────────────────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupWebView(wv: WebView, isPrivate: Boolean) {
        wv.settings.apply {
            javaScriptEnabled    = true
            domStorageEnabled    = !isPrivate
            databaseEnabled      = !isPrivate
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            setSupportZoom(prefs.enableZoomAll)
            builtInZoomControls  = prefs.enableZoomAll
            displayZoomControls  = false
            useWideViewPort      = true
            loadWithOverviewMode = true
        }
        CookieManager.getInstance().setAcceptCookie(!isPrivate)

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (currentTab()?.webView == view) {
                    binding.pageProgress.progress  = newProgress
                    binding.pageProgress.isVisible = newProgress < 100
                    binding.btnStop.isVisible = newProgress < 100
                }
            }
            override fun onReceivedTitle(view: WebView?, title: String?) {
                tabs.find { it.webView == view }?.title = title ?: "New Tab"
            }
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                val nw = WebView(requireContext()); setupWebView(nw, isPrivate)
                val tab = BrowserTab(webView = nw, isPrivate = isPrivate, title = "New Tab", url = "")
                tabs.add(tab); updateTabCount()
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = nw; resultMsg.sendToTarget()
                showTab(tabs.size - 1); return true
            }
            override fun onCloseWindow(window: WebView?) {
                val idx = tabs.indexOfFirst { it.webView == window }
                if (idx >= 0) closeTab(idx)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val tab = tabs.find { it.webView == view } ?: return
                tab.url = url ?: ""
                pageBlockedCount = 0
                if (currentTab() == tab) {
                    binding.homeLayout.isVisible = false
                    binding.errorLayout.isVisible = false
                    binding.webviewContainer.isVisible = true
                    view?.isVisible = true
                    binding.pageProgress.isVisible = true
                    binding.btnStop.isVisible = true
                    updateNavButtons()
                    updateShieldIcon()
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                val tab = tabs.find { it.webView == view } ?: return
                tab.url = url ?: ""
                if (currentTab() == tab) {
                    binding.pageProgress.isVisible = false
                    binding.btnStop.isVisible = false
                    binding.swipeRefresh.isRefreshing = false
                    restoreOmniboxDisplay()
                    updateNavButtons()
                    if (!isPrivate && !url.isNullOrEmpty()) {
                        historyDb.insert(url, view?.title ?: url)
                    }
                }
            }
            
            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                super.onReceivedError(view, errorCode, description, failingUrl)
                showErrorPage(errorCode.toString())
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    showErrorPage(error?.errorCode?.toString() ?: "Unknown Error")
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: android.webkit.WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    showErrorPage("HTTP ${errorResponse?.statusCode}")
                }
            }

    private fun showErrorPage(code: String) {
        activity?.runOnUiThread {
            binding.webviewContainer.isVisible = false
            binding.errorLayout.isVisible = true
            binding.swipeRefresh.isRefreshing = false
            binding.errorSubtitle.text = "ERR_$code"
        }
    }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (AdBlocker.isAdOrTracker(url)) {
                    val isYt = url.contains("youtube.com") || url.contains("googlevideo.com")
                    activity?.runOnUiThread {
                        if (isYt) prefs.ytAdsBlockedCount++ else prefs.adsBlockedCount++
                        pageBlockedCount++
                        updateProtectionInfo()
                    }
                    return WebResourceResponse("text/plain", "UTF-8", null)
                }
                return null
            }
        }

        // Long-press context menu
        wv.setOnLongClickListener {
            val result = wv.hitTestResult
            val linkUrl = result.extra
            if (!linkUrl.isNullOrBlank() && result.type in listOf(
                    WebView.HitTestResult.SRC_ANCHOR_TYPE,
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                    WebView.HitTestResult.IMAGE_TYPE)) {
                showLinkContextMenu(linkUrl); true
            } else false
        }

        // Download listener — intercept and save in-app
        wv.setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, contentLength ->
            val ctx = requireContext().applicationContext
            Thread {
                var finalUrl = dlUrl
                var finalFilename = resolveFilename(dlUrl, contentDisposition, mimeType)
                var finalTotal = contentLength
                var destFile: File? = null
                var rowId = -1L
                
                try {
                    var conn = URL(finalUrl).openConnection() as HttpURLConnection
                    conn.setRequestProperty("User-Agent", userAgent)
                    val ck = CookieManager.getInstance().getCookie(dlUrl)
                    if (ck != null) conn.setRequestProperty("Cookie", ck)
                    conn.instanceFollowRedirects = false
                    conn.connect()
                    
                    var redirects = 0
                    while ((conn.responseCode == 301 || conn.responseCode == 302 || conn.responseCode == 303 || conn.responseCode == 307 || conn.responseCode == 308) && redirects < 10) {
                        val loc = conn.getHeaderField("Location")
                        if (loc != null) {
                            finalUrl = loc
                            conn = URL(finalUrl).openConnection() as HttpURLConnection
                            conn.setRequestProperty("User-Agent", userAgent)
                            val ck2 = CookieManager.getInstance().getCookie(finalUrl)
                            if (ck2 != null) conn.setRequestProperty("Cookie", ck2)
                            conn.instanceFollowRedirects = false
                            conn.connect()
                        } else {
                            break
                        }
                        redirects++
                    }
                    
                    val cDisp = conn.getHeaderField("Content-Disposition")
                    val len = conn.contentLengthLong
                    if (len > 0) finalTotal = len
                    finalFilename = resolveFilename(finalUrl, cDisp ?: contentDisposition, conn.contentType ?: mimeType)
                    
                    val destDir = File(ctx.getExternalFilesDir(null), "downloads").also { it.mkdirs() }
                    destFile = uniqueFile(destDir, finalFilename)
                    
                    rowId = downloadDb.insert(finalUrl, finalFilename, finalTotal, "downloading")
                    val stats = ActiveDownloadStats(totalBytes = finalTotal)
                    BrowserDownloadsManager.activeStats[rowId] = stats
                    
                    activity?.runOnUiThread {
                        showBrToast("Downloading $finalFilename")
                        binding.downloadsDot.isVisible = true
                        if (showingDownloadFiles && activePanel == binding.panelDownloads) refreshDownloadsFiles()
                    }
                    
                    var received = 0L
                    var lastUpdate = System.currentTimeMillis()
                    var lastReceived = 0L
                    
                    FileOutputStream(destFile).use { out ->
                        conn.inputStream.use { inp ->
                            val buf = ByteArray(8192)
                            var n: Int
                            while (inp.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n); received += n
                                
                                val now = System.currentTimeMillis()
                                val dt = now - lastUpdate
                                if (dt >= 500) { 
                                    val spd = ((received - lastReceived) * 1000) / dt
                                    stats.receivedBytes = received
                                    stats.speedBytesPerSec = spd
                                    if (spd > 0 && finalTotal > 0) {
                                        stats.remainingSecs = (finalTotal - received) / spd
                                    }
                                    lastUpdate = now
                                    lastReceived = received
                                    downloadDb.updateProgress(rowId, received)
                                }
                            }
                        }
                    }
                    
                    downloadDb.updateStatus(rowId, "completed", received)
                    BrowserDownloadsManager.activeStats.remove(rowId)
                    
                    activity?.runOnUiThread {
                        showBrToast("$finalFilename downloaded")
                        binding.downloadsDot.isVisible = false
                        if (showingDownloadFiles && activePanel == binding.panelDownloads) refreshDownloadsFiles()
                    }
                } catch (e: Exception) {
                    if (rowId != -1L) {
                        downloadDb.updateStatus(rowId, "failed", BrowserDownloadsManager.activeStats[rowId]?.receivedBytes ?: 0L)
                        BrowserDownloadsManager.activeStats.remove(rowId)
                    }
                    activity?.runOnUiThread {
                        showBrToast("$finalFilename failed")
                        binding.downloadsDot.isVisible = false
                        if (showingDownloadFiles && activePanel == binding.panelDownloads) refreshDownloadsFiles()
                    }
                }
            }.start()
        }
    }

    private fun resolveFilename(url: String, contentDisposition: String?, mimeType: String?): String {
        // Try Content-Disposition: filename*=UTF-8''name or filename="name"
        var name: String? = null
        if (contentDisposition != null) {
            val rfc5987 = Regex("""filename\*\s*=\s*UTF-8''(.+)""", RegexOption.IGNORE_CASE)
            val quoted  = Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
            val bare    = Regex("""filename\s*=\s*([^\s;]+)""", RegexOption.IGNORE_CASE)
            name = rfc5987.find(contentDisposition)?.groupValues?.get(1)?.let { Uri.decode(it) }
                ?: quoted.find(contentDisposition)?.groupValues?.get(1)
                ?: bare.find(contentDisposition)?.groupValues?.get(1)
        }
        if (name.isNullOrBlank()) {
            name = try { Uri.parse(url).lastPathSegment } catch (e: Exception) { null }
        }
        if (name.isNullOrBlank()) name = "download"

        // Sanitize
        name = name!!.replace(Regex("""[\\\/:*?"<>|]"""), "_")
            .trimStart('.').trim().take(180)

        // Add extension if missing
        if (!name.contains(".") && mimeType != null) {
            val ext = mapOf("application/pdf" to "pdf", "image/png" to "png", "image/jpeg" to "jpg",
                "text/plain" to "txt", "text/html" to "html", "application/zip" to "zip",
                "application/epub+zip" to "epub")
            ext[mimeType]?.let { name += ".$it" }
        }
        return name ?: "download"
    }

    private fun uniqueFile(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot >= 0) name.substring(0, dot) else name
        val ext  = if (dot >= 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($i)$ext")
            i++
        }
        return candidate
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Navigation helpers
    // ──────────────────────────────────────────────────────────────────────────

    private fun navigateTo(url: String) {
        val tab = currentTab() ?: return
        tab.url = url
        tab.webView.loadUrl(url)
        tab.webView.isVisible = true
        binding.homeLayout.isVisible = false
        hideAllPanels()
        hideSuggestions()
        hideKeyboard(binding.urlInput)
    }

    // For child fragments / external callers
    fun navigateToFromDestination(url: String) = navigateTo(url)

    // ──────────────────────────────────────────────────────────────────────────
    // Print / Save as PDF
    // ──────────────────────────────────────────────────────────────────────────

    @SuppressLint("WrongThread")
    private var pdfRenderer: android.graphics.pdf.PdfRenderer? = null
    private var tempPdfFile: java.io.File? = null

    private fun printCurrentPage() {
        val wv = currentWebView() ?: return
        val pageTitle = wv.title ?: wv.url ?: "Page"
        val safeTitle = (pageTitle.replace(Regex("[^a-zA-Z0-9_\\- ]"), "").trim().take(80)).ifBlank { "page" }
        val pageUrl   = wv.url ?: ""
        val ctx       = requireContext()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_s1))
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }

        val hdr = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(20.dp, 16.dp, 16.dp, 12.dp)
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_s2))
        }
        val hdrIcon = android.widget.ImageView(ctx).apply {
            setImageResource(android.R.drawable.ic_menu_share)
            setColorFilter(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_accent))
            layoutParams = LinearLayout.LayoutParams(20.dp, 20.dp)
        }
        val hdrText = android.widget.TextView(ctx).apply {
            text = "Print Preview"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(10.dp, 0, 0, 0) }
        }
        val subText = android.widget.TextView(ctx).apply {
            text = pageTitle
            textSize = 11f
            setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_muted))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        hdr.addView(hdrIcon)
        hdr.addView(hdrText)
        root.addView(hdr)

        val urlRow = android.widget.TextView(ctx).apply {
            text = pageUrl
            textSize = 11f
            setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_dim))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(20.dp, 6.dp, 20.dp, 10.dp)
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_s2))
        }
        root.addView(urlRow)

        val settingsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(16.dp, 8.dp, 16.dp, 8.dp)
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_s1))
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val sizeSpinner = android.widget.Spinner(ctx).apply {
            adapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, arrayOf("ISO A4", "NA Letter"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val styleSpinner = android.widget.Spinner(ctx).apply {
            adapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, arrayOf("Portrait", "Landscape"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        
        settingsRow.addView(android.widget.TextView(ctx).apply { text = "Size: "; setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_text)) })
        settingsRow.addView(sizeSpinner)
        settingsRow.addView(android.widget.TextView(ctx).apply { text = "  Style: "; setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_text)) })
        settingsRow.addView(styleSpinner)
        root.addView(settingsRow)

        root.addView(android.view.View(ctx).apply {
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_line))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))

        val previewContainer = android.widget.FrameLayout(ctx).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
        }
        val recyclerView = androidx.recyclerview.widget.RecyclerView(ctx).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(ctx)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val progressBar = android.widget.ProgressBar(ctx).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.CENTER }
        }
        previewContainer.addView(recyclerView)
        previewContainer.addView(progressBar)

        root.addView(previewContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(android.view.View(ctx).apply {
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_line))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            setPadding(12.dp, 12.dp, 12.dp, 12.dp)
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_s2))
        }
        val btnCancel = android.widget.TextView(ctx).apply {
            text = "Cancel"
            textSize = 13f
            setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_muted))
            setPadding(16.dp, 10.dp, 16.dp, 10.dp)
            isClickable = true; isFocusable = true
        }
        val btnSave = android.widget.TextView(ctx).apply {
            text = "Save PDF"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_accent_ink))
            setBackgroundColor(ctx.getColor(com.linkecosystem.linkviewer.R.color.br_accent))
            setPadding(20.dp, 10.dp, 20.dp, 10.dp)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(8.dp, 0, 0, 0) }
            isClickable = true; isFocusable = true
            isEnabled = false
            alpha = 0.5f
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnSave)
        root.addView(btnRow)

        val dlg = androidx.appcompat.app.AlertDialog.Builder(ctx).setView(root).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)

        btnCancel.setOnClickListener { 
            dlg.dismiss() 
            pdfRenderer?.close()
            pdfRenderer = null
        }
        dlg.setOnCancelListener {
            pdfRenderer?.close()
            pdfRenderer = null
        }

        btnSave.setOnClickListener {
            dlg.dismiss()
            pdfRenderer?.close()
            pdfRenderer = null
            tempPdfFile?.let { tmp ->
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault()).format(java.util.Date())
                val filename = "${safeTitle}_${stamp}.pdf"
                val destDir = java.io.File(ctx.getExternalFilesDir(null), "printed_pdfs").also { it.mkdirs() }
                val dest = uniqueFile(destDir, filename)
                Thread {
                    try {
                        tmp.copyTo(dest, true)
                        printedPdfDb.insert(pageUrl, dest.name)
                        activity?.runOnUiThread { showBrToast("Saved \"${dest.name}\" in Printed PDFs") }
                    } catch (e: Exception) {
                        activity?.runOnUiThread { showBrToast("Failed to save PDF") }
                    }
                }.start()
            }
        }

        dlg.show()
        val dm = resources.displayMetrics
        dlg.window?.setLayout((dm.widthPixels * 0.88).toInt(), (dm.heightPixels * 0.75).toInt())

                // Capture picture once on main thread
        val picture = try { wv.capturePicture() } catch(e: Exception) { null }

        fun generatePdf() {
            progressBar.visibility = android.view.View.VISIBLE
            recyclerView.visibility = android.view.View.GONE
            btnSave.isEnabled = false
            btnSave.alpha = 0.5f
            
            pdfRenderer?.close()
            pdfRenderer = null

            if (picture == null || picture.width <= 0 || picture.height <= 0) {
                showBrToast("Failed to capture page.")
                progressBar.visibility = android.view.View.GONE
                return
            }

            val isPortrait = styleSpinner.selectedItemPosition == 0
            val isA4 = sizeSpinner.selectedItemPosition == 0

            val pageWidth = if (isA4) (if (isPortrait) 595 else 842) else (if (isPortrait) 612 else 792)
            val pageHeight = if (isA4) (if (isPortrait) 842 else 595) else (if (isPortrait) 792 else 612)

            val tempFile = java.io.File(ctx.cacheDir, "temp_preview.pdf")
            tempPdfFile = tempFile

            Thread {
                try {
                    val pdfDoc = android.graphics.pdf.PdfDocument()
                    val scale = pageWidth.toFloat() / picture.width
                    val scaledDocHeight = (picture.height * scale)
                    val numPages = Math.ceil((scaledDocHeight / pageHeight).toDouble()).toInt().coerceAtLeast(1)

                    for (i in 0 until numPages) {
                        val info = android.graphics.pdf.PdfDocument.PageInfo.Builder(pageWidth, pageHeight, i + 1).create()
                        val page = pdfDoc.startPage(info)
                        val canvas = page.canvas
                        
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.save()
                        canvas.translate(0f, -(i * pageHeight).toFloat())
                        canvas.scale(scale, scale)
                        picture.draw(canvas)
                        canvas.restore()
                        
                        pdfDoc.finishPage(page)
                    }

                    java.io.FileOutputStream(tempFile).use { out ->
                        pdfDoc.writeTo(out)
                    }
                    pdfDoc.close()

                    activity?.runOnUiThread {
                        try {
                            val fd = android.os.ParcelFileDescriptor.open(tempFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                            pdfRenderer = android.graphics.pdf.PdfRenderer(fd)
                            recyclerView.adapter = PdfPreviewAdapter(pdfRenderer!!)
                            progressBar.visibility = android.view.View.GONE
                            recyclerView.visibility = android.view.View.VISIBLE
                            btnSave.isEnabled = true
                            btnSave.alpha = 1f
                        } catch (e: Exception) {
                            showBrToast("Failed to preview PDF")
                            progressBar.visibility = android.view.View.GONE
                        }
                    }
                } catch (e: Exception) {
                    activity?.runOnUiThread {
                        showBrToast("PDF generation failed: ${e.message}")
                        progressBar.visibility = android.view.View.GONE
                    }
                }
            }.start()
        }

        var initialized = false
        val listener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (initialized) generatePdf()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        sizeSpinner.onItemSelectedListener = listener
        styleSpinner.onItemSelectedListener = listener
        initialized = true
        generatePdf()
    }

    class PdfPreviewAdapter(private val renderer: android.graphics.pdf.PdfRenderer) : androidx.recyclerview.widget.RecyclerView.Adapter<PdfPreviewAdapter.VH>() {
        inner class VH(val img: android.widget.ImageView) : androidx.recyclerview.widget.RecyclerView.ViewHolder(img)
        override fun getItemCount() = renderer.pageCount
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val img = android.widget.ImageView(parent.context).apply {
                layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                adjustViewBounds = true
                setPadding(0, 0, 0, 32)
                setBackgroundColor(android.graphics.Color.WHITE)
            }
            return VH(img)
        }
        override fun onBindViewHolder(holder: VH, position: Int) {
            val page = renderer.openPage(position)
            // scale bitmap to screen width for preview
            val w = holder.itemView.resources.displayMetrics.widthPixels
            val h = (w.toFloat() / page.width * page.height).toInt()
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            canvas.drawColor(android.graphics.Color.WHITE)
            page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            page.close()
            holder.img.setImageBitmap(bmp)
        }
    }


        // ──────────────────────────────────────────────────────────────────────────
    // Confirm dialog
    // ──────────────────────────────────────────────────────────────────────────

    private fun showConfirmDialog(title: String, body: String, action: String, onConfirm: () -> Unit) {
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(action) { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Toast (spec-styled — uses system for simplicity but custom colors)
    // ──────────────────────────────────────────────────────────────────────────

    private fun showBrToast(msg: String) {
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Zoom badge
    // ──────────────────────────────────────────────────────────────────────────

    private fun showZoomBadge(percent: Int) {
        val b = _binding ?: return
        b.zoomBadge.text = "$percent%"
        b.zoomBadge.isVisible = true
        zoomBadgeRunnable?.let { uiHandler.removeCallbacks(it) }
        zoomBadgeRunnable = Runnable { _binding?.zoomBadge?.isVisible = false }
        uiHandler.postDelayed(zoomBadgeRunnable!!, 900)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Link context menu
    // ──────────────────────────────────────────────────────────────────────────

    private fun showLinkContextMenu(url: String) {
        val items = arrayOf("Open in New Tab", "Copy Link")
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setItems(items) { _, which ->
                when (which) {
                    0 -> addNewTab(url, currentTab()?.isPrivate == true)
                    1 -> {
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Link", url))
                        showBrToast("Link copied")
                    }
                }
            }.show()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Back key handling
    // ──────────────────────────────────────────────────────────────────────────

    fun onBackPressed(): Boolean {
        return when {
            binding.protectionPopover.isVisible -> { binding.protectionPopover.isVisible = false; true }
            binding.pageMenu.isVisible          -> { hidePageMenu(); true }
            binding.menuSheet.isVisible         -> { hideMainMenuSheet(); true }
            binding.findBar.isVisible           -> { closeFindBar(); true }
            binding.suggestionsLayer.isVisible  -> { hideSuggestions(); true }
            activePanel != null                 -> { hideAllPanels(); true }
            currentWebView()?.canGoBack() == true -> { currentWebView()?.goBack(); true }
            currentWebView()?.isVisible == true  -> { showHome(); true }
            else                                -> { minimize(); true }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Utilities
    // ──────────────────────────────────────────────────────────────────────────

    private val Int.dp get() = (this * resources.displayMetrics.density + 0.5f).toInt()
    private val Float.dp get() = this * resources.displayMetrics.density

    private fun showKeyboard(v: View) {
        v.post {
            (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard(v: View) {
        (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(v.windowToken, 0)
    }
}

// ── Adapters ──────────────────────────────────────────────────────────────────

class BrTabAdapter(
    private val tabs: List<BrowserTab>,
    private val activeTab: BrowserTab?,
    private val onSelected: (BrowserTab) -> Unit,
    private val onClosed: (BrowserTab) -> Unit
) : RecyclerView.Adapter<BrTabAdapter.VH>() {

    inner class VH(val v: View) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_tab_card, parent, false)
        return VH(v)
    }

    override fun getItemCount() = tabs.size

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: VH, position: Int) {
        val tab = tabs[position]
        val v   = holder.v

        v.findViewById<TextView>(R.id.tab_title).text = tab.title
        v.findViewById<TextView>(R.id.tab_sub).text = when {
            tab.url.isEmpty() && tab.isPrivate -> "Private start page"
            tab.url.isEmpty()                  -> "Start page"
            else -> try { Uri.parse(tab.url).host ?: tab.url } catch (e: Exception) { tab.url }
        }

        val thumb = v.findViewById<ImageView>(R.id.tab_thumbnail)
        val tile  = v.findViewById<FrameLayout>(R.id.tab_favicon_tile)
        if (tab.thumbnail != null) {
            thumb.setImageBitmap(tab.thumbnail); thumb.isVisible = true; tile.isVisible = false
        } else {
            thumb.isVisible = false; tile.isVisible = true
            // Color favicon tile by host hash
            val host = try { Uri.parse(tab.url).host ?: "L" } catch (e: Exception) { "L" }
            val letter = host.firstOrNull()?.uppercaseChar()?.toString() ?: "L"
            val hue = (host.hashCode() and 0x7FFFFFFF) % 360
            val letter_view = v.findViewById<TextView>(R.id.tab_favicon_letter)
            letter_view.text = letter
            letter_view.setTextColor(Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.85f, 0.72f)))
        }

        // Active border
        v.setBackgroundResource(if (tab == activeTab) R.drawable.bg_br_tab_card_active else R.drawable.bg_br_tab_card)

        v.setOnClickListener { onSelected(tab) }
        v.findViewById<View>(R.id.btn_close_tab).setOnClickListener { onClosed(tab) }
    }
}

class BrBookmarkAdapter(
    private val bookmarks: List<BookmarkEntry>,
    private val onClick: (String) -> Unit,
    private val onDelete: (BookmarkEntry) -> Unit
) : RecyclerView.Adapter<BrBookmarkAdapter.VH>() {

    inner class VH(val v: View) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_2, parent, false)
        return VH(v)
    }

    override fun getItemCount() = bookmarks.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val b = bookmarks[position]
        holder.v.findViewById<TextView>(android.R.id.text1).apply {
            text = b.title; setTextColor(context.getColor(R.color.br_text)); textSize = 14.5f
        }
        holder.v.findViewById<TextView>(android.R.id.text2).apply {
            text = try { Uri.parse(b.url).host ?: b.url } catch (e: Exception) { b.url }
            setTextColor(context.getColor(R.color.br_muted)); textSize = 12.5f
        }
        holder.v.setOnClickListener { onClick(b.url) }
        holder.v.setOnLongClickListener { onDelete(b); true }
    }
}

class BrHistoryAdapter(
    private val history: List<HistoryEntry>,
    private val onClick: (String) -> Unit
) : RecyclerView.Adapter<BrHistoryAdapter.VH>() {

    inner class VH(val v: View) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_2, parent, false)
        return VH(v)
    }

    override fun getItemCount() = history.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val h = history[position]
        holder.v.findViewById<TextView>(android.R.id.text1).apply {
            text = h.title; setTextColor(context.getColor(R.color.br_text)); textSize = 14.5f
        }
        holder.v.findViewById<TextView>(android.R.id.text2).apply {
            val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
            text = "${try { Uri.parse(h.url).host ?: h.url } catch (e: Exception) { h.url }}  ${sdf.format(Date(h.visitedAt))}"
            setTextColor(context.getColor(R.color.br_muted)); textSize = 12.5f
        }
        holder.v.setOnClickListener { onClick(h.url) }
    }
}


data class ActiveDownloadStats(
    var receivedBytes: Long = 0L,
    var totalBytes: Long = 0L,
    var speedBytesPerSec: Long = 0L,
    var remainingSecs: Long = -1L
)

object BrowserDownloadsManager {
    val activeStats = java.util.concurrent.ConcurrentHashMap<Long, ActiveDownloadStats>()
    
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.2f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }
}

class BrDownloadAdapter(
    private val downloads: List<DownloadEntry>,
    private val onOpen: (DownloadEntry) -> Unit,
    private val onDelete: (DownloadEntry) -> Unit
) : RecyclerView.Adapter<BrDownloadAdapter.VH>() {

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val updateRunnable = object : Runnable {
        override fun run() {
            var needsUpdate = false
            for (d in downloads) {
                if (d.status == "downloading" || BrowserDownloadsManager.activeStats.containsKey(d.id)) {
                    needsUpdate = true
                    break
                }
            }
            if (needsUpdate) {
                notifyDataSetChanged()
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        handler.post(updateRunnable)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        handler.removeCallbacks(updateRunnable)
    }

    inner class VH(val v: LinearLayout, val tvName: TextView, val tvDetails: TextView, val pb: ProgressBar) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 30, 40, 30)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundResource(com.linkecosystem.linkviewer.R.drawable.bg_br_menu_row)
            isClickable = true
            isFocusable = true
        }
        val tvName = TextView(ctx).apply {
            setTextColor(ctx.getColor(R.color.br_text))
            textSize = 14.5f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val pb = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.br_accent))
            setPadding(0, 16, 0, 16)
        }
        val tvDetails = TextView(ctx).apply {
            setTextColor(ctx.getColor(R.color.br_muted))
            textSize = 12.5f
        }
        layout.addView(tvName)
        layout.addView(pb)
        layout.addView(tvDetails)
        return VH(layout, tvName, tvDetails, pb)
    }

    override fun getItemCount() = downloads.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val d = downloads[position]
        holder.tvName.text = d.filename

        val stats = BrowserDownloadsManager.activeStats[d.id]
        if (d.status == "downloading" && stats != null) {
            holder.pb.visibility = View.VISIBLE
            val total = if (stats.totalBytes > 0) stats.totalBytes else d.sizeBytes
            val received = stats.receivedBytes
            
            if (total > 0) {
                holder.pb.isIndeterminate = false
                holder.pb.max = 100
                val pct = if (total > 0) (received * 100 / total).toInt() else 0
                holder.pb.progress = pct
                
                val speedStr = BrowserDownloadsManager.formatSize(stats.speedBytesPerSec) + "/s"
                val sizeStr = "${BrowserDownloadsManager.formatSize(received)} / ${BrowserDownloadsManager.formatSize(total)}"
                val timeStr = if (stats.remainingSecs >= 0) "${stats.remainingSecs / 60}m ${stats.remainingSecs % 60}s left" else "Calculating..."
                holder.tvDetails.text = "Downloading... $pct%\n$sizeStr — $speedStr — $timeStr"
            } else {
                holder.pb.isIndeterminate = true
                val speedStr = BrowserDownloadsManager.formatSize(stats.speedBytesPerSec) + "/s"
                holder.tvDetails.text = "Downloading...\n${BrowserDownloadsManager.formatSize(received)} — $speedStr"
            }
        } else {
            holder.pb.visibility = View.GONE
            val total = if (d.sizeBytes > 0) d.sizeBytes else d.receivedBytes
            holder.tvDetails.text = "${d.status.replaceFirstChar { it.uppercase() }} — ${BrowserDownloadsManager.formatSize(total)}"
        }

        holder.v.setOnClickListener { if (d.status == "completed") onOpen(d) }
        holder.v.setOnLongClickListener { onDelete(d); true }
    }
}

class BrPrintedPdfAdapter(
    private val pdfs: List<PrintedPdfEntry>,
    private val onOpen: (PrintedPdfEntry) -> Unit
) : RecyclerView.Adapter<BrPrintedPdfAdapter.VH>() {

    inner class VH(val v: View) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_2, parent, false)
        return VH(v)
    }

    override fun getItemCount() = pdfs.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val p = pdfs[position]
        holder.v.findViewById<TextView>(android.R.id.text1).apply {
            text = p.filename; setTextColor(context.getColor(R.color.br_text)); textSize = 14.5f
        }
        holder.v.findViewById<TextView>(android.R.id.text2).apply {
            val sdf = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault())
            text = sdf.format(Date(p.savedAt))
            setTextColor(context.getColor(R.color.br_muted)); textSize = 12.5f
        }
        holder.v.setOnClickListener { onOpen(p) }
    }
}

class HomeBookmarkAdapter(
    private val bookmarks: List<BookmarkEntry>,
    private val onClick: (String) -> Unit
) : RecyclerView.Adapter<HomeBookmarkAdapter.VH>() {

    inner class VH(val v: View) : RecyclerView.ViewHolder(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val cell = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
            isClickable = true; isFocusable = true
        }
        val tile = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(54.dp(ctx), 54.dp(ctx))
            setBackgroundResource(R.drawable.bg_br_favicon_tile)
        }
        val letter = TextView(ctx).apply {
            id = android.R.id.text1
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            gravity = Gravity.CENTER; textSize = 21f; setTypeface(null, android.graphics.Typeface.BOLD)
        }
        tile.addView(letter)
        cell.addView(tile)
        val label = TextView(ctx).apply {
            id = android.R.id.text2
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 4.dp(ctx), 0, 0) }
            gravity = Gravity.CENTER; textSize = 11.5f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(ctx.getColor(R.color.br_muted))
        }
        cell.addView(label)
        return VH(cell)
    }

    override fun getItemCount() = bookmarks.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val b   = bookmarks[position]
        val ctx = holder.v.context
        val host = try { Uri.parse(b.url).host ?: b.url } catch (e: Exception) { b.url }
        val letter = host.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val hue = (host.hashCode() and 0x7FFFFFFF) % 360

        holder.v.findViewById<TextView>(android.R.id.text1).apply {
            text = letter
            setTextColor(Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.85f, 0.72f)))
        }
        holder.v.findViewById<TextView>(android.R.id.text2).text = host
        holder.v.setOnClickListener { onClick(b.url) }
    }

    private fun Int.dp(ctx: Context) = (this * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
data class BrowserTab(
    val id: String = java.util.UUID.randomUUID().toString(),
    val webView: android.webkit.WebView,
    var title: String = "New Tab",
    var url: String = "",
    var isPrivate: Boolean = false,
    var thumbnail: android.graphics.Bitmap? = null
)
