package com.linkecosystem.linkviewer.ui.reader

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.linkecosystem.linkviewer.databinding.ActivityPresentationBinding
import com.linkecosystem.linkviewer.utils.AppLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Full-screen presentation mode for PowerPoint documents. Opens in landscape
 * by default and offers a one-tap portrait/landscape switch.
 */
class PresentationActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_FILE_PATH = "extra_file_path"
        private const val EXTRA_SLIDE = "extra_slide"
        private const val STATE_LANDSCAPE = "state_landscape"

        fun start(context: Context, file: File, initialSlide: Int) {
            val intent = Intent(context, PresentationActivity::class.java).apply {
                putExtra(EXTRA_FILE_PATH, file.absolutePath)
                putExtra(EXTRA_SLIDE, initialSlide)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var binding: ActivityPresentationBinding
    private var renderer: PptxDocumentRenderer? = null
    private var renderJob: Job? = null
    private var currentSlide = 0
    private var slideCount = 0
    private var isLandscape = true
    private var chromeVisible = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPresentationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        isLandscape = savedInstanceState?.getBoolean(STATE_LANDSCAPE, true) ?: true
        applyOrientation()

        currentSlide = savedInstanceState?.getInt(EXTRA_SLIDE, 0)
            ?: intent.getIntExtra(EXTRA_SLIDE, 0)
        currentSlide = currentSlide.coerceAtLeast(0)
        val path = intent.getStringExtra(EXTRA_FILE_PATH)
        if (path.isNullOrBlank()) {
            finish()
            return
        }

        setupChrome()
        loadPresentation(File(path))
    }

    private fun loadPresentation(file: File) {
        lifecycleScope.launch {
            val ppt = PptxDocumentRenderer(this@PresentationActivity, file)
            try {
                ppt.initialize(this@PresentationActivity)
                if (ppt.pageCount <= 0) {
                    AppLogger.w("PresentationActivity: presentation has no slides: ${file.name}")
                    finish()
                    return@launch
                }
                renderer = ppt
                slideCount = ppt.pageCount
                currentSlide = currentSlide.coerceIn(0, slideCount - 1)
                binding.presentationTitle.text = file.name
                binding.slideImage.post { renderCurrentSlide() }
            } catch (t: Throwable) {
                AppLogger.e("PresentationActivity: failed to open ${file.name}", t)
                finish()
            }
        }
    }

    private fun setupChrome() {
        binding.btnClosePresentation.setOnClickListener { finish() }
        binding.btnRotatePresentation.setOnClickListener {
            isLandscape = !isLandscape
            applyOrientation()
        }
        binding.btnPrevSlide.setOnClickListener { showSlide(currentSlide - 1) }
        binding.btnNextSlide.setOnClickListener { showSlide(currentSlide + 1) }
        binding.slideImage.setOnClickListener { toggleChrome() }
        binding.presentationTopBar.setOnClickListener { toggleChrome() }
        binding.presentationBottomBar.setOnClickListener { toggleChrome() }
        updateChrome()
    }

    private fun applyOrientation() {
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        // Let the slide ImageView settle into its new bounds before rendering.
        binding.slideImage.post { renderCurrentSlide() }
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        updateChrome()
    }

    private fun updateChrome() {
        binding.presentationTopBar.isVisible = chromeVisible
        binding.presentationBottomBar.isVisible = chromeVisible
    }

    private fun showSlide(index: Int) {
        if (slideCount <= 0) return
        val target = index.coerceIn(0, slideCount - 1)
        if (target == currentSlide) return
        currentSlide = target
        renderCurrentSlide()
    }

    private fun renderCurrentSlide() {
        val ppt = renderer ?: return
        val view = binding.slideImage
        val width = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        if (width <= 0 || height <= 0) return

        binding.presentationCounter.text = if (slideCount > 0) {
            "${currentSlide + 1} / $slideCount"
        } else {
            ""
        }
        binding.btnPrevSlide.isEnabled = currentSlide > 0
        binding.btnNextSlide.isEnabled = currentSlide < slideCount - 1

        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            val bitmap = try {
                ppt.renderPage(currentSlide, width, height)
            } catch (t: Throwable) {
                AppLogger.e("PresentationActivity: failed to render slide $currentSlide", t)
                null
            }
            if (bitmap != null) {
                binding.slideImage.setImageBitmap(bitmap)
            }
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LANDSCAPE, isLandscape)
        outState.putInt(EXTRA_SLIDE, currentSlide)
    }

    override fun onDestroy() {
        renderJob?.cancel()
        renderer?.close()
        renderer = null
        super.onDestroy()
    }
}
