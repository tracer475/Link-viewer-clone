package com.linkecosystem.linkviewer.ui.reader

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.ads.Ads
import com.linkecosystem.linkviewer.data.model.Bookmark
import com.linkecosystem.linkviewer.data.model.ColorMode
import com.linkecosystem.linkviewer.data.model.ReadingMode
import com.linkecosystem.linkviewer.databinding.ActivityReaderBinding
import com.linkecosystem.linkviewer.databinding.DialogPageJumpBinding
import com.linkecosystem.linkviewer.databinding.DialogSearchBinding
import com.linkecosystem.linkviewer.utils.PdfTextIndex
import com.rajat.pdfviewer.PdfRendererView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import android.widget.PopupWindow
import android.graphics.RectF
import android.graphics.Color
import com.linkecosystem.linkviewer.data.model.PdfAnnotation
import com.linkecosystem.linkviewer.ui.reader.PdfSelectionView
import com.linkecosystem.linkviewer.databinding.ViewSelectionPopupBinding
import com.linkecosystem.linkviewer.databinding.ViewAnnotationActionPopupBinding

/**
 * Continuous-scroll PDF reader with auto-hiding chrome, page slider, in-document
 * search, bookmarks, per-file night/sepia rendering and the always-visible
 * fixed AdMob banner strip below the canvas.
 */

import android.graphics.Canvas
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.RecyclerView
import android.graphics.Rect

class PageDecoration(val context: Context, private val totalPages: () -> Int) : RecyclerView.ItemDecoration() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#8F9193")
        textSize = 9f * context.resources.displayMetrics.scaledDensity
        try {
            typeface = ResourcesCompat.getFont(context, R.font.jetbrains_mono)
        } catch (e: Exception) {}
    }
    
    private val density = context.resources.displayMetrics.density
    private val space8 = (8 * density).toInt()
    private val space18 = (18 * density).toInt()

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        outRect.left = space8
        outRect.right = space8
        outRect.bottom = if (position == (totalPages() - 1)) space18 else space8
        if (position == 0) outRect.top = space8 else outRect.top = 0
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val pos = parent.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION) continue
            
            val text = "${pos + 1}"
            val textWidth = paint.measureText(text)
            
            val x = child.right - (14 * density) - textWidth
            val y = child.bottom - (10 * density)
            c.drawText(text, x, y, paint)
        }
    }
}

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private val viewModel: ReaderViewModel by viewModels {
        ReaderViewModel.factory(loadRequestFrom(intent))
    }

    private var totalPages = 0
    private var currentPage = 0
    private var searchMatches: List<PdfTextIndex.Match> = emptyList()
    private var searchIndex = -1
    private var hideJob: Job? = null
    private var sliderTracking = false
    private var toolbarVisible = true
    private val firstRenderDone = AtomicBoolean(false)
    private var viewerReady = false
    private var pdfInitialized = false
    private var revealListenerAttached = false
    private var activeSearchDialog: androidx.appcompat.app.AlertDialog? = null
    private var activeSearchBinding: DialogSearchBinding? = null

    private var selectionPopup: PopupWindow? = null
    private var activeSelectionText: String? = null
    private var activeSelectionRects: List<RectF>? = null
    private var activeSelectionView: PdfSelectionView? = null
    private var lastUsedColor = Color.parseColor("#FFFF00") // Yellow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Ads.attach(binding.adBannerContainer.adBanner)
        setupViewerCallbacks()
        setupChrome()

        // Browser FAB setup — reuse a minimized browser session instead of
        // replacing it with a fresh, empty instance.
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        binding.fabBrowser.visibility = if (prefs.showFab) android.view.View.VISIBLE else android.view.View.GONE
        binding.fabBrowser.setOnClickListener {
            com.linkecosystem.linkviewer.ui.browser.BrowserDialogFragment.open(this)
        }
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) {
            binding.adBannerContainer.root.isVisible = false
            binding.fabBrowser.isVisible = false
        }

        observeState()
    }

    // ------------------------------------------------------------------ browser host

    /** Called by the browser dialog when it is minimized. */
    fun onBrowserMinimized() {
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        binding.fabBrowser.isVisible = prefs.showFab
    }

    /** Called by the browser dialog when it is fully closed. */
    fun onBrowserClosed() {
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        binding.fabBrowser.isVisible = prefs.showFab
    }

    // ------------------------------------------------------------------ pdf viewer

    private fun setupViewerCallbacks() {
        val pdf = binding.pdfView
        pdf.statusListener = object : PdfRendererView.StatusCallBack {
            override fun onPdfLoadSuccess(absolutePath: String) {
                viewerReady = true
                totalPages = pdf.totalPageCount
                viewModel.setPageCount(totalPages)
                attachCanvasRevealListener()

                binding.pdfView.recyclerView.apply {
                    while (itemDecorationCount > 0) removeItemDecorationAt(0)
                    addItemDecoration(PageDecoration(this@ReaderActivity) { totalPages })
                }


                binding.pdfView.recyclerView.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                    override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                        if (selectionPopup?.isShowing == true) {
                            updateSelectionPopupPosition()
                        }
                    }
                })

                binding.pdfView.zoomListener = object : com.rajat.pdfviewer.PdfRendererView.ZoomListener {
                    override fun onZoomChanged(isZoomedIn: Boolean, scale: Float) {
                        if (selectionPopup?.isShowing == true) {
                            updateSelectionPopupPosition()
                        }
                    }
                }
            }

            override fun onError(error: Throwable) {
                runOnUiThread {
                    Toast.makeText(this@ReaderActivity, R.string.reader_open_failed, Toast.LENGTH_LONG).show()
                }
            }

            override fun onPdfRenderSuccess() {
                if (firstRenderDone.compareAndSet(false, true)) {
                    val initial = viewModel.effectiveSettings.value.lastReadPage
                    if (initial in 0 until totalPages) {
                        binding.pdfView.jumpToPage(initial, smoothScroll = false)
                    }
                }
            }

            override fun onPageChanged(page: Int, total: Int) {
                runOnUiThread { handlePageChanged(page, total) }
            }
        }

        binding.pdfView.selectionListener = object : PdfSelectionView.Listener {
            override fun onSelectionChanged(hasSelection: Boolean, rects: List<RectF>?, text: String?, isDragging: Boolean, view: PdfSelectionView) {
                if (hasSelection && rects != null && text != null) {
                    activeSelectionText = text
                    activeSelectionRects = rects
                    activeSelectionView = view
                    if (!isDragging) {
                        showSelectionPopup(rects, view)
                    } else {
                        selectionPopup?.dismiss()
                    }
                } else {
                    selectionPopup?.dismiss()
                }
            }
            
            override fun onAnnotationClicked(annotation: PdfAnnotation, rect: RectF) {
                showAnnotationActionPopup(annotation, rect)
            }
            
            override fun onPageSingleTapped() {
                if (immersiveMode) {
                    toggleImmersiveMode()
                } else {
                    revealChrome()
                }
            }
        }
    }

    private fun handlePageChanged(page: Int, total: Int) {
        // PdfRendererView reports 1-based pages; we keep everything 0-based internally.
        currentPage = (page - 1).coerceAtLeast(0)
        totalPages = total
        
        val percent = if (total > 1) ((currentPage * 100f) / (total - 1)).roundToInt() else 100
        binding.progressChip.text = getString(R.string.reader_page_progress, currentPage + 1, total, percent)
        
        val ratio = if (total > 1) currentPage.toFloat() / (total - 1) else 1f
        val lp1 = binding.progressTrackFill.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
        lp1.matchConstraintPercentWidth = ratio
        binding.progressTrackFill.requestLayout()

        val lp2 = binding.immersiveProgressTrackFill.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
        lp2.matchConstraintPercentWidth = ratio
        binding.immersiveProgressTrackFill.requestLayout()

        viewModel.setLastReadPage(currentPage)
        viewModel.setPageCount(total)
        refreshSearchStatusIfOpen()
    }

    private fun refreshSearchStatusIfOpen() {
        if (!binding.searchBarDock.isVisible || searchMatches.isEmpty()) return
        val idx = searchMatches.indexOfFirst { it.page == currentPage }
        if (idx >= 0) searchIndex = idx
        updateSearchStatus()
    }

    // ------------------------------------------------------------------ chrome

    private fun setupChrome() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearch.setOnClickListener { showSearchDialog() }
        binding.btnContents.setOnClickListener { showContentsSheet() }
        binding.btnOverflow.setOnClickListener { showPopupMenu(binding.btnOverflow) }

        binding.btnPrevPage.setOnClickListener { binding.pdfView.scrollToPreviousPage() }
        binding.btnNextPage.setOnClickListener { binding.pdfView.scrollToNextPage() }

        binding.progressTrackTouch.setOnTouchListener { view, event ->
            if (totalPages > 0) {
                val ratio = (event.x / view.width).coerceIn(0f, 1f)
                val targetPage = (ratio * (totalPages - 1)).roundToInt()
                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                    sliderTracking = true
                    binding.pdfView.jumpToPage(targetPage, smoothScroll = false)
                } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                    sliderTracking = false
                }
            }
            true
        }

        binding.fabFocus.setOnClickListener {
            toggleImmersiveMode()
        }

        // Tap or touch the page area to reveal the toolbar; the listener is
        // attached to the inner RecyclerView (attached once the pdf loads) because
        // the RecyclerView consumes all MotionEvents before the parent FrameLayout
        // ever sees them.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                viewModel.document.collect { doc ->
                    if (doc != null) binding.readerTitle.text = doc.filename
                }
            }
        }
    }

    /**
     * Attaches the tap-to-reveal listener to the PDF RecyclerView. Single tap
     * always shows the chrome (never hides it) and re-arms the auto-hide timer,
     * so controls reappear on tap and disappear again after the delay.
     */
    private var immersiveMode = false
    private var originalOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    private fun toggleImmersiveMode() {
        immersiveMode = !immersiveMode
        if (immersiveMode) {
            originalOrientation = requestedOrientation
            requestedOrientation = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            
            // Hide everything
            binding.readerToolbar.isVisible = false
            binding.adBannerContainer.root.isVisible = false
            binding.fabBrowser.isVisible = false
            binding.fabFocus.isVisible = false
            binding.btnPrevPage.isVisible = false
            binding.btnNextPage.isVisible = false
            binding.immersiveProgressTrackFill.isVisible = true
            
            // Hide system bars
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            androidx.core.view.WindowInsetsControllerCompat(window, binding.root).let { controller ->
                controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            hideJob?.cancel()
        } else {
            requestedOrientation = originalOrientation
            
            binding.immersiveProgressTrackFill.isVisible = false
            binding.adBannerContainer.root.isVisible = false
            val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
            binding.fabBrowser.isVisible = prefs.showFab
            binding.fabFocus.isVisible = true
            val singlePage = viewModel.effectiveSettings.value.readingMode == com.linkecosystem.linkviewer.data.model.ReadingMode.SINGLE_PAGE
            binding.btnPrevPage.isVisible = singlePage
            binding.btnNextPage.isVisible = singlePage
            
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            androidx.core.view.WindowInsetsControllerCompat(window, binding.root).show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            
            revealChrome()
        }
    }

    private var gestureDetector: android.view.GestureDetector? = null

    private fun attachCanvasRevealListener() {
        if (revealListenerAttached) return
        revealListenerAttached = true
        
        binding.pdfView.recyclerView.apply {
            while (itemDecorationCount > 0) removeItemDecorationAt(0)
            addItemDecoration(PageDecoration(this@ReaderActivity) { totalPages })
        }
        
        gestureDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (immersiveMode) {
                    toggleImmersiveMode()
                } else {
                    revealChrome()
                }
                return true
            }
        })

        binding.pdfView.recyclerView.setOnTouchListener { _, event ->
            gestureDetector?.onTouchEvent(event)
            false
        }
    }

    private fun revealChrome() {
        if (!toolbarVisible) {
            toolbarVisible = true
            binding.readerToolbar.isVisible = true
        }
        scheduleAutoHide()
    }

    private fun scheduleAutoHide() {
        hideJob?.cancel()
        hideJob = lifecycleScope.launch {
            delay(viewModel.effectiveSettings.value.toolbarDelaySeconds * 1000L)
            if (toolbarVisible && !immersiveMode) {
                toolbarVisible = false
                binding.readerToolbar.isVisible = false
            }
        }
    }

    // ------------------------------------------------------------------ state


    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    viewModel.effectiveSettings.collect { settings ->
                        if (isDestroyed || isFinishing) return@collect
                        applyColorMode(settings.colorMode)
                        val singlePage = settings.readingMode == ReadingMode.SINGLE_PAGE
                        binding.btnPrevPage.isVisible = singlePage
                        binding.btnNextPage.isVisible = singlePage
                        if (viewerReady) {
                            binding.pdfView.recyclerView.setMinZoomScale(MIN_ZOOM_SCALE)
                            binding.pdfView.recyclerView.setMaxZoomScale(MAX_ZOOM_SCALE)
                        }
                        if (settings.keepScreenOn) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
                }
                launch {
                    viewModel.powerPointRenderer.collect { renderer ->
                        if (isDestroyed || isFinishing) return@collect
                        val file = viewModel.fileCache.value
                        if (renderer != null && file != null && !pdfInitialized) {
                            pdfInitialized = true
                            binding.pdfView.initWithDocumentRenderer(file, renderer)
                        }
                    }
                }
                launch {
                    viewModel.fileCache.collect { file ->
                        if (isDestroyed || isFinishing) return@collect
                        if (file != null && !viewModel.documentType.value.isPowerPoint && !pdfInitialized) {
                            pdfInitialized = true
                            binding.pdfView.initWithFile(file)
                        }
                    }
                }
                launch {
                    viewModel.loadError.collect { err ->
                        if (isDestroyed || isFinishing) return@collect
                        if (err != null) {
                            Toast.makeText(this@ReaderActivity, err, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                launch {
                    viewModel.annotations.collect { annos ->
                        if (isDestroyed || isFinishing) return@collect
                        binding.pdfView.annotations = annos
                    }
                }

            }
        }
    }

    private fun applyColorMode(mode: ColorMode) {
        if (!viewerReady) return
        val target = binding.pdfView.recyclerView
        when (mode) {
            ColorMode.DARK -> target.setLayerType(View.LAYER_TYPE_NONE, null)
            ColorMode.NIGHT -> {
                val paint = Paint().apply {
                    colorFilter = ColorMatrixColorFilter(
                        ColorMatrix(floatArrayOf(
                            -1f, 0f, 0f, 0f, 255f,
                            0f, -1f, 0f, 0f, 255f,
                            0f, 0f, -1f, 0f, 255f,
                            0f, 0f, 0f, 1f, 0f
                        ))
                    )
                }
                target.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }
            ColorMode.SEPIA -> {
                val paint = Paint().apply {
                    colorFilter = ColorMatrixColorFilter(
                        ColorMatrix(floatArrayOf(
                            0.393f, 0.769f, 0.189f, 0f, 0f,
                            0.349f, 0.686f, 0.168f, 0f, 0f,
                            0.272f, 0.534f, 0.131f, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f
                        ))
                    )
                }
                target.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }
        }
    }

    // ------------------------------------------------------------------ bookmarks

    private fun toggleBookmark() {
        lifecycleScope.launch {
            val isBookmarked = viewModel.isBookmarked(currentPage)
            if (isBookmarked) {
                viewModel.removeBookmarkByPage(currentPage)
                Toast.makeText(this@ReaderActivity, R.string.bookmark_removed, Toast.LENGTH_SHORT).show()
            } else {
                val added = viewModel.addBookmark(currentPage)
                Toast.makeText(
                    this@ReaderActivity,
                    if (added) getString(R.string.reader_bookmark_added, currentPage + 1)
                    else getString(R.string.reader_bookmark_exists, currentPage + 1),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }



    private fun showSearchDialog() {
        binding.searchBarDock.isVisible = true
        binding.dockedPanel.isVisible = false
        
        binding.searchInput.setText("")
        binding.searchCounter.text = "0/0"
        searchMatches = emptyList()
        searchIndex = -1
        
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else false
        }
        
        binding.btnSearchPrev.setOnClickListener { navigateMatch(-1) }
        binding.btnSearchNext.setOnClickListener { navigateMatch(1) }
        binding.btnSearchDone.setOnClickListener {
            binding.searchBarDock.isVisible = false
            searchMatches = emptyList()
            searchIndex = -1
        }
        
        binding.searchInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(binding.searchInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun runSearch() {
        val query = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) return
        lifecycleScope.launch {
            val matches = withContext(Dispatchers.IO) {
                viewModel.search(query)
            }
            searchMatches = matches
            searchIndex = if (matches.isEmpty()) -1 else 0
            updateSearchStatus()
            if (matches.isNotEmpty()) {
                binding.pdfView.jumpToPage(matches[0].page, smoothScroll = true)
            }
        }
    }

    private fun navigateMatch(direction: Int) {
        if (searchMatches.isEmpty()) return
        searchIndex = (searchIndex + direction + searchMatches.size) % searchMatches.size
        val page = searchMatches[searchIndex].page
        binding.pdfView.jumpToPage(page, smoothScroll = true)
        // status is updated on next page change via handlePageChanged
    }

    private fun updateSearchStatus() {
        if (searchMatches.isEmpty()) {
            binding.searchCounter.text = "0/0"
        } else {
            binding.searchCounter.text = "${searchIndex + 1}/${searchMatches.size}"
        }
    }

    // ------------------------------------------------------------------ overflow / sheets

    // Color definitions shared between popup and annotation color change
    private val annotationColors = listOf(
        Color.parseColor("#FBC02D") to "Yellow",
        Color.parseColor("#4CAF50") to "Green",
        Color.parseColor("#2196F3") to "Blue",
        Color.parseColor("#E91E63") to "Pink",
        Color.parseColor("#FF9800") to "Orange"
    )

    private fun showSelectionPopup(rects: List<RectF>, view: PdfSelectionView) {
        selectionPopup?.dismiss()
        val popupBinding = ViewSelectionPopupBinding.inflate(layoutInflater)

        // Sync swatch to current color
        popupBinding.colorSwatchIndicator.backgroundTintList =
            android.content.res.ColorStateList.valueOf(lastUsedColor)

        // Measure before showing
        popupBinding.root.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        )
        val popupWidth = popupBinding.root.measuredWidth
        val popupHeight = popupBinding.root.measuredHeight

        val popup = PopupWindow(
            popupBinding.root,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        )
        popup.isOutsideTouchable = true
        popup.elevation = 24f
        selectionPopup = popup

        // --- Action buttons ---
        popupBinding.btnCopy.setOnClickListener {
            activeSelectionText?.let { t ->
                val cb = getSystemService(android.content.ClipboardManager::class.java)
                cb.setPrimaryClip(android.content.ClipData.newPlainText("PDF Text", t))
                android.widget.Toast.makeText(this, "Copied to clipboard", android.widget.Toast.LENGTH_SHORT).show()
            }
            popup.dismiss()
        }

        popupBinding.btnHighlight.setOnClickListener {
            saveAnnotation("HIGHLIGHT", lastUsedColor)
        }

        popupBinding.btnUnderline.setOnClickListener {
            saveAnnotation("UNDERLINE", lastUsedColor)
        }

        // --- Color picker dropdown ---
        popupBinding.btnColorPicker.setOnClickListener { anchor ->
            val colorMenu = PopupMenu(this, anchor)
            annotationColors.forEachIndexed { idx, (_, name) ->
                colorMenu.menu.add(0, idx, idx, name)
            }
            colorMenu.setOnMenuItemClickListener { item ->
                val (color, _) = annotationColors[item.itemId]
                lastUsedColor = color
                popupBinding.colorSwatchIndicator.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(color)
                true
            }
            colorMenu.show()
        }

        popup.showAtLocation(binding.root, android.view.Gravity.NO_GRAVITY, 0, 0)
        updateSelectionPopupPosition()
    }

    private fun updateSelectionPopupPosition() {
        val popup = selectionPopup ?: return
        val view = activeSelectionView ?: return
        val rects = activeSelectionRects ?: return

        var minTop = Float.MAX_VALUE
        var maxBottom = 0f
        var minLeft = Float.MAX_VALUE
        var maxRight = 0f
        rects.forEach {
            if (it.top < minTop) minTop = it.top
            if (it.bottom > maxBottom) maxBottom = it.bottom
            if (it.left < minLeft) minLeft = it.left
            if (it.right > maxRight) maxRight = it.right
        }

        val rv = binding.pdfView.recyclerView
        val zoomScale = rv.getZoomScale()
        val panX = rv.getPanX()
        val panY = rv.getPanY()

        val rvLoc = IntArray(2)
        rv.getLocationInWindow(rvLoc)

        val viewLoc = IntArray(2)
        view.getLocationInWindow(viewLoc)

        val viewCanvasX = viewLoc[0] - rvLoc[0]
        val viewCanvasY = viewLoc[1] - rvLoc[1]

        val screenTop    = (viewCanvasY + minTop) * zoomScale + panY + rvLoc[1]
        val screenBottom = (viewCanvasY + maxBottom) * zoomScale + panY + rvLoc[1]
        val screenLeft   = (viewCanvasX + minLeft) * zoomScale + panX + rvLoc[0]
        val screenRight  = (viewCanvasX + maxRight) * zoomScale + panX + rvLoc[0]

        val popupWidth = popup.contentView.measuredWidth
        val popupHeight = popup.contentView.measuredHeight

        val screenCenterX = (screenLeft + screenRight) / 2f
        var x = (screenCenterX - popupWidth / 2f).toInt()

        val screenWidth = resources.displayMetrics.widthPixels
        if (x < 24) x = 24
        if (x + popupWidth > screenWidth - 24) x = screenWidth - popupWidth - 24

        val density = resources.displayMetrics.density
        val cmMargin = (32 * density).toInt()

        var y = screenTop.toInt() - popupHeight - cmMargin
        if (y < 120) {
            y = screenBottom.toInt() + cmMargin
        }

        popup.update(x, y, -1, -1)
    }
    
    private fun saveAnnotation(type: String, color: Int) {
        val rects = activeSelectionRects ?: return
        val pageLayout = binding.pdfView.recyclerView.layoutManager as LinearLayoutManager
        val first = pageLayout.findFirstVisibleItemPosition()
        val last = pageLayout.findLastVisibleItemPosition()
        if (first < 0) return

        var targetPage = -1
        var targetSelectionView: PdfSelectionView? = null

        for (i in first..last) {
            val holder = binding.pdfView.recyclerView.findViewHolderForAdapterPosition(i)
                as? com.rajat.pdfviewer.PdfViewAdapter.PdfPageViewHolder ?: continue
            val sv = holder.itemView.findViewById<PdfSelectionView>(R.id.selectionView)
            if (sv != null && sv.hasSelection()) {
                targetPage = i
                targetSelectionView = sv
                break
            }
        }

        if (targetPage < 0 || targetSelectionView == null) return
        val sv = targetSelectionView
        val data = sv.pageTextData ?: return
        if (sv.width <= 0 || sv.height <= 0 || data.pageWidth <= 0 || data.pageHeight <= 0) return

        val scaleX = sv.width.toFloat() / data.pageWidth
        val scaleY = sv.height.toFloat() / data.pageHeight
        val pdfRects = rects.map { r ->
            RectF(r.left / scaleX, r.top / scaleY, r.right / scaleX, r.bottom / scaleY)
        }
        viewModel.addAnnotation(targetPage, type, color, PdfSelectionView.serializeRects(pdfRects))
        sv.clearSelection()
        selectionPopup?.dismiss()
    }
    
    private fun showAnnotationActionPopup(anno: PdfAnnotation, rect: RectF) {
        val popupBinding = ViewAnnotationActionPopupBinding.inflate(layoutInflater)
        popupBinding.root.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        )
        val popupWidth = popupBinding.root.measuredWidth
        val popupHeight = popupBinding.root.measuredHeight

        val popup = PopupWindow(popupBinding.root, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.elevation = 24f
        
        popupBinding.btnRemove.setOnClickListener {
            viewModel.removeAnnotation(anno.id)
            popup.dismiss()
        }
        
        popupBinding.btnChangeColor.setOnClickListener {
            val colors = annotationColors.map { it.first }
            var nextIndex = (colors.indexOf(anno.color) + 1) % colors.size
            if (nextIndex < 0) nextIndex = 0
            val updated = anno.copy(color = colors[nextIndex])
            viewModel.updateAnnotation(updated)
            popup.dismiss()
        }
        
        val pageLayout = binding.pdfView.recyclerView.layoutManager as LinearLayoutManager
        val pageView = pageLayout.findViewByPosition(pageLayout.findFirstVisibleItemPosition())
        
        val location = IntArray(2)
        pageView?.getLocationInWindow(location)
        val pageX = location[0]
        val pageY = location[1]

        val screenCenterX = rect.centerX() + pageX
        var x = (screenCenterX - (popupWidth / 2)).toInt()
        
        val screenWidth = resources.displayMetrics.widthPixels
        if (x < 24) x = 24
        if (x + popupWidth > screenWidth - 24) x = screenWidth - popupWidth - 24

        val density = resources.displayMetrics.density
        val cmMargin = (32 * density).toInt()

        var y = (rect.top + pageY).toInt() - popupHeight - cmMargin
        if (y < 120) {
            y = (rect.bottom + pageY).toInt() + cmMargin
        }

        popup.showAtLocation(binding.root, android.view.Gravity.NO_GRAVITY, x, y)
    }

    private fun showPopupMenu(anchor: View) {
        val popupView = layoutInflater.inflate(R.layout.popup_overflow_menu, null)
        val popup = PopupWindow(popupView, (212 * resources.displayMetrics.density).toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.elevation = 24f
        
        // Dim background slightly. We can do this by setting a dim behind the popup, or by dimming the root view.
        // Spec says: "the page behind it is dimmed with black at 55% and slightly blurred"
        val root = window.decorView.rootView
        val dimView = View(this).apply {
            setBackgroundColor(android.graphics.Color.parseColor("#8C000000")) // 55% black
        }
        val params = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        addContentView(dimView, params)
        
        popup.setOnDismissListener {
            (dimView.parent as? android.view.ViewGroup)?.removeView(dimView)
        }
        
        popupView.findViewById<View>(R.id.action_bookmark_this_page).setOnClickListener {
            toggleBookmark()
            popup.dismiss()
        }
        popupView.findViewById<View>(R.id.action_bookmarks).setOnClickListener {
            showBookmarksSheet()
            popup.dismiss()
        }
        popupView.findViewById<View>(R.id.action_jump_to_page).setOnClickListener {
            showJumpToPageDialog()
            popup.dismiss()
        }
        popupView.findViewById<View>(R.id.action_page_overview).setOnClickListener {
            showThumbnailsSheet()
            popup.dismiss()
        }
        val speakerNotesRow = popupView.findViewById<View>(R.id.action_speaker_notes)
        speakerNotesRow.isVisible = viewModel.documentType.value.isPowerPoint
        speakerNotesRow.setOnClickListener {
            popup.dismiss()
            val notes = viewModel.getSpeakerNotes(currentPage)
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.reader_speaker_notes))
                .setMessage(notes.ifBlank { getString(R.string.reader_no_speaker_notes) })
                .setPositiveButton(R.string.close, null)
                .show()
        }

        val presentationRow = popupView.findViewById<View>(R.id.action_presentation)
        presentationRow.isVisible = viewModel.documentType.value.isPowerPoint
        presentationRow.setOnClickListener {
            popup.dismiss()
            openPresentation()
        }
        
        val nightSwitch = popupView.findViewById<android.widget.Switch>(R.id.switch_night_mode)
        nightSwitch.isChecked = viewModel.effectiveSettings.value.colorMode == ColorMode.NIGHT
        popupView.findViewById<View>(R.id.action_night_mode).setOnClickListener {
            val current = viewModel.effectiveSettings.value.colorMode
            viewModel.setColorMode(if (current == ColorMode.NIGHT) ColorMode.DARK else ColorMode.NIGHT)
            popup.dismiss()
        }
        
        popupView.findViewById<View>(R.id.action_file_settings).setOnClickListener {
            showFileSettingsSheet()
            popup.dismiss()
        }
        popupView.findViewById<View>(R.id.action_share).setOnClickListener {
            sharePdf()
            popup.dismiss()
        }
        popupView.findViewById<View>(R.id.action_open_with).setOnClickListener {
            openWith()
            popup.dismiss()
        }
        
        val xoff = -(12 * resources.displayMetrics.density).toInt()
        val yoff = (12 * resources.displayMetrics.density).toInt()
        popup.showAsDropDown(anchor, xoff, yoff, android.view.Gravity.END)
    }

    
    private var panelAdapter: DockedPanelAdapter? = null

    private fun showDockedPanel(isBookmarks: Boolean, items: List<Any>) {
        binding.dockedPanel.isVisible = true
        binding.searchBarDock.isVisible = false
        
        binding.panelTitle.text = if (isBookmarks) "BOOKMARKS" else "CONTENTS"
        binding.panelCount.text = items.size.toString()
        binding.panelFilter.hint = if (isBookmarks) "Filter bookmarks…" else "Filter contents…"
        binding.panelFilter.setText("")
        
        panelAdapter = DockedPanelAdapter(isBookmarks, items) { page ->
            binding.pdfView.jumpToPage(page, smoothScroll = true)
            binding.dockedPanel.isVisible = false
        }
        binding.panelList.layoutManager = LinearLayoutManager(this)
        binding.panelList.adapter = panelAdapter
        
        binding.btnPanelClose.setOnClickListener {
            binding.dockedPanel.isVisible = false
        }
        
        binding.panelFilter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                panelAdapter?.filter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
    }

    private fun showContentsSheet() {
        val outline = viewModel.getContents()
        showDockedPanel(false, outline)
    }

    private fun showFileSettingsSheet() {
        val settings = viewModel.effectiveSettings.value
        val sheet = FileSettingsBottomSheet().apply {
            configure(
                lastReadPage = settings.lastReadPage,
                colorMode = settings.colorMode,
                readingMode = settings.readingMode,
                zoom = settings.zoom,
                colorOverride = settings.colorOverride,
                readingOverride = settings.readingOverride
            )
            setListener(object : FileSettingsBottomSheet.Listener {
                override fun onReadingModeChanged(mode: ReadingMode?) = viewModel.setReadingMode(mode)
                override fun onColorModeChanged(mode: ColorMode?) = viewModel.setColorMode(mode)
                override fun onZoomChanged(zoom: Float) = viewModel.setZoom(zoom)
                override fun onResetToGlobalDefaults() = viewModel.resetToGlobalDefaults()
            })
        }
        // Fresh instance every time: re-showing a previously shown DialogFragment
        // is unsupported and silently fails on the 2nd+ open.
        sheet.show(supportFragmentManager, FileSettingsBottomSheet.TAG)
    }

    private fun showBookmarksSheet() {
        val bookmarks = viewModel.bookmarks.value ?: emptyList()
        showDockedPanel(true, bookmarks)
    }

    private fun showThumbnailsSheet() {
        val sheet = ThumbnailsBottomSheet().apply {
            configure(viewModel.fileCache.value, totalPages, viewModel.powerPointRenderer.value)
            setListener(object : ThumbnailsBottomSheet.Listener {
                override fun onPageClick(page: Int) {
                    binding.pdfView.jumpToPage(page, smoothScroll = true)
                }
            })
        }
        sheet.show(supportFragmentManager, ThumbnailsBottomSheet.TAG)
    }

    private fun openPresentation() {
        val file = viewModel.fileCache.value ?: run {
            Toast.makeText(this, R.string.reader_open_failed, Toast.LENGTH_SHORT).show()
            return
        }
        PresentationActivity.start(this, file, currentPage)
    }

    private fun showJumpToPageDialog() {
        val dialogBinding = DialogPageJumpBinding.inflate(layoutInflater)
        dialogBinding.jumpInputLayout.hint =
            getString(R.string.reader_page_placeholder, totalPages)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reader_jump_to_page)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.go) { _, _ ->
                val target = dialogBinding.jumpInput.text?.toString()?.trim()?.toIntOrNull()
                if (target != null && target in 1..totalPages) {
                    binding.pdfView.jumpToPage(target - 1, smoothScroll = true)
                } else {
                    Toast.makeText(this, R.string.reader_page_out_of_range, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
    }

    private fun shareableUri(): android.net.Uri? {
        val raw = viewModel.document.value?.uri ?: return viewModel.fileCache.value?.let {
            androidx.core.content.FileProvider.getUriForFile(this, "${packageName}.fileprovider", it)
        }
        val parsed = android.net.Uri.parse(raw)
        if (parsed.scheme == "file" || parsed.scheme == null) {
            val f = viewModel.fileCache.value ?: parsed.path?.let { java.io.File(it) }
            if (f != null && f.exists()) {
                return runCatching {
                    androidx.core.content.FileProvider.getUriForFile(this, "${packageName}.fileprovider", f)
                }.getOrNull()
            }
        }
        return parsed
    }

    private fun sharePdf() {
        val uri = shareableUri() ?: return
        val mime = viewModel.documentType.value.mimeType
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.reader_share)))
    }

    private fun openWith() {
        val uri = shareableUri() ?: return
        val mime = viewModel.documentType.value.mimeType
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.reader_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onStop() {
        super.onStop()
        // Flush the last-read page immediately (the debounced save may be pending).
        viewModel.updateFileSettings { it.copy(lastReadPage = currentPage) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLandscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) {
            binding.adBannerContainer.root.isVisible = false
            binding.fabBrowser.isVisible = false
        } else if (!immersiveMode) {
            binding.adBannerContainer.root.isVisible = false
            val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
            binding.fabBrowser.isVisible = prefs.showFab
        }
    }

    override fun onDestroy() {
        hideJob?.cancel()
        activeSearchDialog?.dismiss()
        try {
            binding.pdfView.closePdfRender()
        } catch (e: Exception) {
            com.linkecosystem.linkviewer.utils.AppLogger.e("Error closing pdf render", e)
        }
        super.onDestroy()
    }

    
    private inner class DockedPanelAdapter(
        private val isBookmarks: Boolean,
        private var items: List<Any>, // Either PdfContentsExtractor.OutlineEntry or Bookmark
        private val onPageClick: (Int) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<DockedPanelAdapter.Holder>() {

        private var filtered = items

        inner class Holder(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
            val divider: View = view.findViewById(R.id.row_divider)
            val title: android.widget.TextView = view.findViewById(R.id.row_title)
            val page: android.widget.TextView = view.findViewById(R.id.row_page)
            val container: View = view.findViewById(R.id.row_container)
            val icon: android.widget.ImageView = view.findViewById(R.id.row_icon)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val view = layoutInflater.inflate(R.layout.item_docked_panel_row, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.divider.isVisible = position > 0
            val item = filtered[position]
            var targetPage = 0
            
            if (isBookmarks) {
                val b = item as Bookmark
                holder.title.text = b.label ?: "Page ${b.pageNumber + 1}"
                targetPage = b.pageNumber
                holder.icon.setImageResource(R.drawable.ic_bookmark)
                holder.title.setPadding(0, 0, 0, 0)
            } else {
                val o = item as com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry
                holder.title.text = o.title
                targetPage = o.page
                holder.icon.setImageResource(R.drawable.ic_list_view)
                holder.title.setPadding(o.level * 24, 0, 0, 0)
            }
            
            holder.page.text = (targetPage + 1).toString()
            
            val isCurrent = targetPage == currentPage
            if (isCurrent) {
                holder.container.setBackgroundColor(android.graphics.Color.parseColor("#22FF6600"))
            } else {
                holder.container.setBackgroundResource(0)
            }
            
            holder.itemView.setOnClickListener {
                onPageClick(targetPage)
            }
        }

        override fun getItemCount() = filtered.size

        fun filter(query: String) {
            filtered = if (query.isEmpty()) {
                items
            } else {
                items.filter {
                    val title = if (isBookmarks) {
                        val b = it as Bookmark
                        b.label ?: "Page ${b.pageNumber + 1}"
                    } else {
                        (it as com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry).title
                    }
                    title.contains(query, ignoreCase = true)
                }
            }
            notifyDataSetChanged()
        }
    }

    companion object {
        private const val EXTRA_DOC_ID = "extra_doc_id"
        private const val EXTRA_URI = "extra_uri"
        private const val EXTRA_PAGE = "extra_page"
        private const val EXTRA_DISPLAY_NAME = "extra_display_name"
        private const val EXTRA_MIME_TYPE = "extra_mime_type"

        // Zoom limits per user request (10% to 500%)
        private const val MIN_ZOOM_SCALE = 0.1f
        private const val MAX_ZOOM_SCALE = 5.0f

        fun launch(context: Context, documentId: Long, initialPage: Int? = null) {
            context.startActivity(
                Intent(context, ReaderActivity::class.java).apply {
                    putExtra(EXTRA_DOC_ID, documentId)
                    if (initialPage != null) putExtra(EXTRA_PAGE, initialPage)
                }
            )
        }

        fun launch(context: Context, uri: String) {
            launch(context, android.net.Uri.parse(uri))
        }

        fun launch(
            context: Context,
            uri: android.net.Uri,
            displayName: String? = null,
            mimeType: String? = null
        ) {
            context.startActivity(
                Intent(context, ReaderActivity::class.java).apply {
                    if (uri.scheme == "content") {
                        data = uri
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    putExtra(EXTRA_URI, uri.toString())
                    if (!displayName.isNullOrBlank()) putExtra(EXTRA_DISPLAY_NAME, displayName)
                    if (!mimeType.isNullOrBlank()) putExtra(EXTRA_MIME_TYPE, mimeType)
                }
            )
        }

        private fun loadRequestFrom(intent: Intent): LoadRequest {
            return if (intent.hasExtra(EXTRA_DOC_ID)) {
                LoadRequest.ById(
                    intent.getLongExtra(EXTRA_DOC_ID, -1L),
                    intent.getIntExtra(EXTRA_PAGE, -1).takeIf { it >= 0 }
                )
            } else {
                LoadRequest.ByUri(
                    uri = intent.getStringExtra(EXTRA_URI)
                        ?: intent.data?.toString()
                        ?: "content://invalid",
                    displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME),
                    mimeType = intent.getStringExtra(EXTRA_MIME_TYPE) ?: intent.type
                )
            }
        }
    }
}
