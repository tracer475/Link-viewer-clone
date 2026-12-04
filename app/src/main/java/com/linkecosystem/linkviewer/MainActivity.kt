package com.linkecosystem.linkviewer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.navigateUp
import androidx.navigation.ui.setupActionBarWithNavController
import androidx.navigation.ui.setupWithNavController
import com.linkecosystem.linkviewer.ads.Ads
import com.linkecosystem.linkviewer.data.model.DocumentType
import com.linkecosystem.linkviewer.databinding.ActivityMainBinding
import com.linkecosystem.linkviewer.ui.reader.ReaderActivity
import com.linkecosystem.linkviewer.utils.AppLogger
import com.linkecosystem.linkviewer.utils.FileUtils

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var appBarConfiguration: AppBarConfiguration

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        android.webkit.WebView.enableSlowWholeDocumentDraw()
        AppLogger.i("MainActivity.onCreate: inflating layout")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        AppLogger.i("MainActivity.onCreate: layout set")

        setupNavigation()
        Ads.attach(binding.adBannerContainer.adBanner)
        setupBrowserFab()

        handleExternalPdfIntent(intent)
        AppLogger.i("MainActivity.onCreate: done")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalPdfIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        binding.fabBrowser.visibility = if (prefs.showFab) android.view.View.VISIBLE else android.view.View.GONE
    }

    // ── In-app floating browser button ────────────────────────────────────────

    private fun setupBrowserFab() {
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        val fab = binding.fabBrowser
        fab.visibility = if (prefs.showFab) android.view.View.VISIBLE else android.view.View.GONE

        // Drag logic
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f; var startY = 0f
        var originX = 0f; var originY = 0f
        var isDragging = false

        fab.setOnTouchListener { v, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX; startY = event.rawY
                    originX = v.x; originY = v.y
                    isDragging = false
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (!isDragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        v.x = originX + dx
                        v.y = originY + dy
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        snapFabToEdge()
                    } else {
                        openBrowser()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapFabToEdge() {
        val fab = binding.fabBrowser
        val parent = fab.parent as android.view.View
        val midX = parent.width / 2f
        val fabW = fab.width.toFloat()
        val fabH = fab.height.toFloat()
        val margin = 16 * resources.displayMetrics.density

        // Snap horizontally to nearest edge
        val targetX = if (fab.x + fabW / 2 < midX) margin else parent.width - fabW - margin
        // Clamp vertically
        val targetY = fab.y.coerceIn(margin, parent.height - fabH - margin)

        fab.animate().x(targetX).y(targetY).setDuration(150).start()
    }

    fun openBrowser(url: String? = null) {
        val tag = com.linkecosystem.linkviewer.ui.browser.BrowserDialogFragment.TAG
        val existing = supportFragmentManager.findFragmentByTag(tag)
            as? com.linkecosystem.linkviewer.ui.browser.BrowserDialogFragment
        
        if (existing != null && existing.isAdded) {
            existing.restoreFromMinimize(url)
        } else {
            val frag = com.linkecosystem.linkviewer.ui.browser.BrowserDialogFragment.newInstance(url)
            frag.show(supportFragmentManager, tag)
        }
    }

    fun onBrowserMinimized() {
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        if (prefs.showFab) binding.fabBrowser.visibility = android.view.View.VISIBLE
    }

    fun onBrowserClosed() {
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        if (prefs.showFab) binding.fabBrowser.visibility = android.view.View.VISIBLE
    }

    fun updateFabVisibility(show: Boolean) {
        // Called from BrowserSettingsActivity result or toggle
        binding.fabBrowser.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    // ── Navigation ────────────────────────────────────────────────────────────

    private fun setupNavigation() {
        val navHost = supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHost.navController

        setSupportActionBar(binding.toolbar)

        appBarConfiguration = AppBarConfiguration(
            setOf(
                R.id.libraryFragment,
                R.id.bookmarksFragment,
                R.id.settingsFragment,
                R.id.aboutFragment
            ),
            binding.drawerLayout
        )
        setupActionBarWithNavController(navController, appBarConfiguration)
        binding.navView.setupWithNavController(navController)
    }

    override fun onSupportNavigateUp(): Boolean {
        val navHost = supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        return navHost.navController.navigateUp(appBarConfiguration) || super.onSupportNavigateUp()
    }

    /**
     * Handles ACTION_VIEW / ACTION_SEND for PDF and PowerPoint documents,
     * routing directly into the Reader and indexing the file into the Library + Recent files.
     */
    private fun handleExternalPdfIntent(intent: Intent?) {
        intent ?: return
        val action = intent.action
        val uri: Uri? = when (action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri == null || action == null) return

        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            openBrowser(uri.toString())
            return
        }

        val mimeType = intent.type ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        val displayName = FileUtils.queryDisplayName(this, uri)
        val isKnownDoc = DocumentType.isSupportedDocument(uri.toString(), mimeType, displayName)
        val sniffedType = if (!isKnownDoc) FileUtils.sniffDocumentType(this, uri) else null

        if (isKnownDoc || sniffedType != null) {
            val effectiveMime = mimeType?.takeIf { it != "*/*" && it != "application/octet-stream" }
                ?: sniffedType?.mimeType
            ReaderActivity.launch(this, uri, displayName, effectiveMime)
        } else {
            Toast.makeText(this, R.string.reader_open_failed, Toast.LENGTH_SHORT).show()
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
    }
}
