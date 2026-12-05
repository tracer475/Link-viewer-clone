package com.rajat.pdfviewer

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.databinding.ListItemPdfPageBinding
import com.rajat.pdfviewer.util.CommonUtils
import com.linkecosystem.linkviewer.data.model.PdfAnnotation
import com.linkecosystem.linkviewer.ui.reader.PdfSelectionView
import com.linkecosystem.linkviewer.utils.PdfTextExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal class PdfViewAdapter(
    private val context: Context,
    private val renderer: PageRendererCore,
    private val parentView: PdfRendererView,
    private val pageSpacing: Rect,
    private val enableLoadingForPages: Boolean,
    var selectionListener: PdfSelectionView.Listener? = null,
    var annotations: List<PdfAnnotation> = emptyList()
) : RecyclerView.Adapter<PdfViewAdapter.PdfPageViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PdfPageViewHolder =
        PdfPageViewHolder(
            ListItemPdfPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

    override fun getItemCount(): Int = renderer.getPageCount()

    override fun onBindViewHolder(holder: PdfPageViewHolder, position: Int) {
        holder.bind(position)
    }

    override fun onViewRecycled(holder: PdfPageViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelJobs()
    }

    override fun onViewAttachedToWindow(holder: PdfPageViewHolder) {
        super.onViewAttachedToWindow(holder)
        holder.renderIfMissing()
    }

    override fun onViewDetachedFromWindow(holder: PdfPageViewHolder) {
        super.onViewDetachedFromWindow(holder)
        holder.handleDetach()
    }

    inner class PdfPageViewHolder(private val itemBinding: ListItemPdfPageBinding) :
        RecyclerView.ViewHolder(itemBinding.root) {

        private var currentBoundPage: Int = -1
        private var displayedBitmap: android.graphics.Bitmap? = null
        private var hasRetried: Boolean = false
        private var hasTriggeredFallbackRender: Boolean = false
        private var bindGeneration: Int = 0
        private val fallbackHandler = Handler(Looper.getMainLooper())
        private var scope = MainScope()

        fun bind(position: Int) {
            val isSamePage = currentBoundPage == position
            cancelJobs()
            currentBoundPage = position
            if (!isSamePage) {
                clearDisplayedBitmapReference()
                itemBinding.pageView.setImageDrawable(null)
            }
            hasRetried = false
            hasTriggeredFallbackRender = false
            bindGeneration++
            scope = MainScope()

            val displayWidth = itemBinding.pageView.width.takeIf { it > 0 }
                ?: context.resources.displayMetrics.widthPixels

            if (!isSamePage) {
                itemBinding.root.layoutParams = itemBinding.root.layoutParams.apply {
                    this.height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
            }

            itemBinding.pageLoadingLayout.pdfViewPageLoadingProgress.visibility =
                if (enableLoadingForPages) View.VISIBLE else View.GONE

            itemBinding.selectionView.clearSelection()
            itemBinding.selectionView.pageTextData = null // Clear stale data from recycled view
            itemBinding.selectionView.listener = selectionListener
            updateAnnotations()

            scope.launch {
                // Restore cached page pixels first. Text extraction can be comparatively slow
                // and must not leave an otherwise cached page blank while scrolling.
                val cached = withContext(Dispatchers.IO) {
                    renderer.getBitmapFromCache(position)
                }
                if (currentBoundPage != position) return@launch
                if (cached != null && !hasLiveBitmap()) {
                    applyCachedBitmap(cached, displayWidth)
                }

                val textData = if (parentView.isPdfDocument) {
                    withContext(Dispatchers.IO) {
                        parentView.pdfFile?.let { PdfTextExtractor.getPageTextData(it, position) }
                    }
                } else null
                if (currentBoundPage == position) {
                    itemBinding.selectionView.pageTextData = textData
                }

                if (cached != null) return@launch

                renderer.getPageDimensionsAsync(position) { size ->
                    if (currentBoundPage != position) return@getPageDimensionsAsync

                    val aspectRatio = size.width.toFloat() / size.height.toFloat()
                    val height = (displayWidth / aspectRatio).toInt()
                    itemBinding.updateLayoutParams(height)

                    renderAndApplyBitmap(position, displayWidth, height)
                }
            }

            startPersistentFallbackRender(position)
        }
        
        fun updateAnnotations() {
            val pageAnnos = annotations.filter { it.pageNumber == currentBoundPage }
            itemBinding.selectionView.annotations = pageAnnos
        }

        private fun renderAndApplyBitmap(page: Int, width: Int, height: Int) {
            // Render at supersampled resolution (RENDER_SCALE x the display width) so
            // canvas zoom stays sharp; the ImageView downscales it to fit at 1x.
            val renderWidth = renderWidthFor(width)
            val renderHeight = renderHeightFor(renderWidth, width, height)
            val bitmap = CommonUtils.Companion.BitmapPool.getBitmap(renderWidth, maxOf(1, renderHeight))
            val expectedGeneration = bindGeneration

            renderer.renderPage(page, bitmap) { success, pageNo, rendered ->
                var bitmapConsumed = false

                if (rendered != null && rendered !== bitmap) {
                    CommonUtils.Companion.BitmapPool.recycleBitmap(bitmap)
                    bitmapConsumed = true
                }

                if (success && rendered === bitmap) {
                    // PdfRendererCore caches the same bitmap instance before invoking us.
                    // Once render succeeds, the cache owns this bitmap even if this holder
                    // has gone stale, so it must not be returned to the reuse pool.
                    bitmapConsumed = true
                }

                if (expectedGeneration != bindGeneration) {
                    if (!bitmapConsumed) {
                        CommonUtils.Companion.BitmapPool.recycleBitmap(bitmap)
                    }
                    return@renderPage
                }

                if (success && currentBoundPage == pageNo) {
                    if (applyBitmapToView(rendered ?: bitmap, width)) {
                        bitmapConsumed = true
                    }

                    val fallbackHeight = itemBinding.pageView.height.takeIf { it > 0 }
                        ?: context.resources.displayMetrics.heightPixels

                    renderer.schedulePrefetch(
                        currentPage = pageNo,
                        width = renderWidth,
                        height = (fallbackHeight.toFloat() * CommonUtils.RENDER_SCALE).toInt(),
                        direction = parentView.getScrollDirection()
                    )
                } else {
                    if (currentBoundPage == page && !hasRetried) {
                        hasRetried = true
                        retryRenderOnce(page, width, height)
                    }
                }

                if (!bitmapConsumed) {
                    CommonUtils.Companion.BitmapPool.recycleBitmap(bitmap)
                }
            }
        }

        private fun retryRenderOnce(page: Int, width: Int, height: Int) {
            val renderWidth = renderWidthFor(width)
            val renderHeight = renderHeightFor(renderWidth, width, height)
            val retryBitmap = CommonUtils.Companion.BitmapPool.getBitmap(renderWidth, renderHeight)
            val expectedGeneration = bindGeneration
            renderer.renderPage(page, retryBitmap) { success, retryPageNo, rendered ->
                var bitmapConsumed = false

                if (rendered != null && rendered !== retryBitmap) {
                    CommonUtils.Companion.BitmapPool.recycleBitmap(retryBitmap)
                    bitmapConsumed = true
                }

                if (success && rendered === retryBitmap) {
                    // Successful renders are already stored in cache by PdfRendererCore.
                    bitmapConsumed = true
                }

                if (expectedGeneration != bindGeneration) {
                    if (!bitmapConsumed) {
                        CommonUtils.Companion.BitmapPool.recycleBitmap(retryBitmap)
                    }
                    return@renderPage
                }

                if (success && retryPageNo == currentBoundPage && !hasLiveBitmap()) {
                    if (applyBitmapToView(rendered ?: retryBitmap, width)) {
                        bitmapConsumed = true
                    }
                }

                if (!bitmapConsumed) {
                    CommonUtils.Companion.BitmapPool.recycleBitmap(retryBitmap)
                }
            }
        }

        private fun startPersistentFallbackRender(
            page: Int,
            retries: Int = 10,
            delayMs: Long = 200L
        ) {
            var attempt = 0

            lateinit var task: Runnable
            task = object : Runnable {
                override fun run() {
                    if (currentBoundPage != page || hasLiveBitmap()) return

                    scope.launch {
                        val cached = withContext(Dispatchers.IO) {
                            renderer.getBitmapFromCache(page)
                        }

                        if (cached != null && currentBoundPage == page && applyCachedBitmap(
                                cached,
                                itemBinding.pageView.width.takeIf { it > 0 }
                                    ?: itemView.width.takeIf { it > 0 }
                                    ?: context.resources.displayMetrics.widthPixels
                            )
                        ) {
                        } else {
                            if (!hasTriggeredFallbackRender && currentBoundPage == page && !hasLiveBitmap()) {
                                hasTriggeredFallbackRender = true
                                triggerFallbackRender(page)
                            }
                            attempt++
                            if (attempt < retries) {
                                fallbackHandler.postDelayed(task, delayMs)
                            }
                        }
                    }
                }
            }

            fallbackHandler.postDelayed(task, delayMs)
        }

        private fun triggerFallbackRender(page: Int) {
            val displayWidth = itemBinding.pageView.width.takeIf { it > 0 }
                ?: itemView.width.takeIf { it > 0 }
                ?: context.resources.displayMetrics.widthPixels

            renderer.getPageDimensionsAsync(page) { size ->
                if (currentBoundPage != page || hasLiveBitmap()) return@getPageDimensionsAsync

                val aspectRatio = size.width.toFloat() / size.height.toFloat()
                val height = (displayWidth / aspectRatio).toInt()
                itemBinding.updateLayoutParams(height)
                renderAndApplyBitmap(page, displayWidth, height)
            }
        }

        private fun applyCachedBitmap(bitmap: android.graphics.Bitmap, displayWidth: Int): Boolean {
            return applyBitmapToView(bitmap, displayWidth)
        }

        private fun applyBitmapToView(bitmap: android.graphics.Bitmap, displayWidth: Int): Boolean {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
            val aspectRatio = bitmap.width.toFloat() / bitmap.height.toFloat()
            val height = (displayWidth / aspectRatio).toInt()
            itemBinding.updateLayoutParams(height)
            itemBinding.pageView.setImageBitmap(bitmap)
            displayedBitmap = bitmap
            itemBinding.pageLoadingLayout.pdfViewPageLoadingProgress.visibility = View.GONE
            return true
        }

        private fun ListItemPdfPageBinding.updateLayoutParams(height: Int) {
            val params = root.layoutParams ?: return
            val marginsMatch = (params as? ViewGroup.MarginLayoutParams)?.let {
                it.leftMargin == pageSpacing.left && it.topMargin == pageSpacing.top &&
                    it.rightMargin == pageSpacing.right && it.bottomMargin == pageSpacing.bottom
            } ?: true
            if (params.height == height && marginsMatch) return

            params.height = height
            (params as? ViewGroup.MarginLayoutParams)?.setMargins(
                pageSpacing.left, pageSpacing.top, pageSpacing.right, pageSpacing.bottom
            )
            root.layoutParams = params
        }

        fun forceRenderAtCurrentScale() {
            val page = currentBoundPage
            if (page == RecyclerView.NO_POSITION) return
            val displayWidth = itemBinding.pageView.width.takeIf { it > 0 }
                ?: itemView.width.takeIf { it > 0 }
                ?: context.resources.displayMetrics.widthPixels
            val targetWidth = renderWidthFor(displayWidth)
            val currentBitmap = displayedBitmap
            if (currentBitmap != null && currentBitmap.width >= targetWidth) {
                return
            }
            renderer.getPageDimensionsAsync(page) { size ->
                if (currentBoundPage != page) return@getPageDimensionsAsync
                val aspectRatio = size.width.toFloat() / size.height.toFloat()
                val height = (displayWidth / aspectRatio).toInt()
                renderAndApplyBitmap(page, displayWidth, height)
            }
        }

        fun cancelJobs() {
            cancelPendingRenderIfNeeded()
            scope.cancel()
            fallbackHandler.removeCallbacksAndMessages(null)
        }

        fun renderIfMissing() {
            val page = currentBoundPage
            if (page == RecyclerView.NO_POSITION) {
                return
            }
            hasRetried = false
            hasTriggeredFallbackRender = false
            scope.cancel()
            scope = MainScope()

            // Always ensure text data is loaded for text selection
            itemBinding.selectionView.listener = selectionListener
            updateAnnotations()
            if (parentView.isPdfDocument && itemBinding.selectionView.pageTextData == null) {
                scope.launch {
                    val textData = withContext(Dispatchers.IO) {
                        parentView.pdfFile?.let { PdfTextExtractor.getPageTextData(it, page) }
                    }
                    if (currentBoundPage == page) {
                        itemBinding.selectionView.pageTextData = textData
                    }
                }
            }

            val displayWidth = itemBinding.pageView.width.takeIf { it > 0 }
                ?: itemView.width.takeIf { it > 0 }
                ?: context.resources.displayMetrics.widthPixels

            renderer.getPageDimensionsAsync(page) { size ->
                if (currentBoundPage != page) return@getPageDimensionsAsync

                val aspectRatio = size.width.toFloat() / size.height.toFloat()
                val height = (displayWidth / aspectRatio).toInt()
                val hasBitmap = hasLiveBitmap()
                val layoutHeight = itemBinding.root.layoutParams?.height ?: 0
                val measuredHeight = itemBinding.root.height
                val hasUsableHeight = measuredHeight > 0
                val heightMismatch = abs(layoutHeight - height) > 1 || (hasUsableHeight && abs(measuredHeight - height) > 1)

                if (!hasBitmap || !hasUsableHeight || heightMismatch) {
                    itemBinding.updateLayoutParams(height)
                }

                if (!hasBitmap) {
                    renderAndApplyBitmap(page, displayWidth, height)
                    startPersistentFallbackRender(page, retries = 3, delayMs = 150L)
                } else {
                    itemBinding.pageLoadingLayout.pdfViewPageLoadingProgress.visibility = View.GONE
                }
            }
        }

        fun handleDetach() {
            cancelPendingRenderIfNeeded()
            scope.cancel()
            fallbackHandler.removeCallbacksAndMessages(null)
            // Clear text data so a recycled view doesn't carry stale page data
            itemBinding.selectionView.clearSelection()
            itemBinding.selectionView.pageTextData = null
        }

        private fun cancelPendingRenderIfNeeded() {
            val page = currentBoundPage
            if (page == RecyclerView.NO_POSITION || page < 0 || hasLiveBitmap()) {
                return
            }
            renderer.cancelRender(page)
        }

        private fun clearDisplayedBitmapReference() {
            displayedBitmap = null
        }

        private fun hasLiveBitmap(): Boolean {
            val bitmap = displayedBitmap ?: return false
            return !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0
        }

        private fun renderWidthFor(displayWidth: Int): Int =
            (displayWidth.toFloat() * CommonUtils.RENDER_SCALE * parentView.getZoomScale()).toInt().coerceAtLeast(displayWidth).coerceAtMost((displayWidth * 3.0f).toInt())

        private fun renderHeightFor(renderWidth: Int, displayWidth: Int, displayHeight: Int): Int =
            (renderWidth.toFloat() * displayHeight / displayWidth).toInt().coerceAtLeast(1)

    }
}
