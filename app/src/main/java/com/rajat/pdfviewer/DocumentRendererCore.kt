package com.rajat.pdfviewer

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import com.linkecosystem.linkviewer.data.model.DocumentRenderer
import com.rajat.pdfviewer.util.CacheManager
import com.rajat.pdfviewer.util.CacheStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * [PageRendererCore] implementation backed by a [DocumentRenderer] (such as
 * [com.linkecosystem.linkviewer.ui.reader.PptxDocumentRenderer]) so PowerPoint
 * slides share the same RecyclerView zoom/scroll/cache pipeline as PDFs.
 */
class DocumentRendererCore private constructor(
    private val documentRenderer: DocumentRenderer,
    private val cacheManager: CacheManager
) : PageRendererCore {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val closeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val renderStateLock = Any()
    private val renderMutex = Mutex()
    private val renderJobs = ConcurrentHashMap<Int, Job>()
    private val renderCallbacks = ConcurrentHashMap<Int, CopyOnWriteArrayList<(Boolean, Int, Bitmap?) -> Unit>>()
    private var prefetchJob: Job? = null
    @Volatile
    private var isOpen = true

    override fun getPageCount(): Int = if (isOpen) documentRenderer.pageCount else 0

    override suspend fun getBitmapFromCache(pageNo: Int): Bitmap? =
        cacheManager.getBitmapFromCache(pageNo)

    override fun renderPage(
        pageNo: Int,
        bitmap: Bitmap,
        onBitmapReady: ((success: Boolean, pageNo: Int, bitmap: Bitmap?) -> Unit)?
    ) {
        renderPageInternal(pageNo, bitmap.width.coerceAtLeast(1), bitmap.height.coerceAtLeast(1), replaceActive = true, onBitmapReady)
    }

    private fun renderPageInternal(
        pageNo: Int,
        targetWidth: Int,
        targetHeight: Int,
        replaceActive: Boolean,
        onBitmapReady: ((success: Boolean, pageNo: Int, bitmap: Bitmap?) -> Unit)?
    ) {
        if (!isOpen || pageNo < 0 || pageNo >= getPageCount()) {
            onBitmapReady?.invoke(false, pageNo, null)
            return
        }

        scope.launch {
            val cached = cacheManager.getBitmapFromCache(pageNo)
            if (cached != null && !cached.isRecycled && cached.width >= targetWidth) {
                withContext(Dispatchers.Main) {
                    onBitmapReady?.invoke(true, pageNo, cached)
                }
                return@launch
            }

            val decision = synchronized(renderStateLock) {
                val active = renderJobs[pageNo]?.isActive == true
                when {
                    !replaceActive && active -> Decision.Skip
                    replaceActive && active -> {
                        enqueueCallbackLocked(pageNo, onBitmapReady)
                        Decision.Join
                    }
                    else -> {
                        enqueueCallbackLocked(pageNo, onBitmapReady)
                        val job = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                            var success = false
                            var rendered: Bitmap? = null
                            try {
                                if (isOpen) {
                                    rendered = renderMutex.withLock {
                                        documentRenderer.renderPage(pageNo, targetWidth, targetHeight)
                                    }
                                    if (rendered != null) {
                                        cacheManager.addBitmapToCache(pageNo, rendered)
                                        success = true
                                    }
                                }
                            } catch (e: Throwable) {
                                Log.e(TAG, "Error rendering page $pageNo", e)
                            } finally {
                                synchronized(renderStateLock) {
                                    if (renderJobs[pageNo] === coroutineContext[Job]) {
                                        renderJobs.remove(pageNo)
                                    }
                                }
                                val cbs = synchronized(renderStateLock) { renderCallbacks.remove(pageNo) }
                                if (cbs != null) {
                                    withContext(NonCancellable + Dispatchers.Main) {
                                        cbs.forEach { it(success, pageNo, rendered) }
                                    }
                                }
                            }
                        }
                        renderJobs[pageNo] = job
                        Decision.Start(job)
                    }
                }
            }

            when (decision) {
                Decision.Skip -> withContext(Dispatchers.Main) { onBitmapReady?.invoke(false, pageNo, null) }
                Decision.Join -> Unit
                is Decision.Start -> decision.job.start()
            }
        }
    }

    private fun enqueueCallbackLocked(
        pageNo: Int,
        cb: ((Boolean, Int, Bitmap?) -> Unit)?
    ) {
        if (cb == null) return
        val list = renderCallbacks[pageNo] ?: CopyOnWriteArrayList<(Boolean, Int, Bitmap?) -> Unit>().also {
            renderCallbacks[pageNo] = it
        }
        list.add(cb)
    }

    override fun schedulePrefetch(currentPage: Int, width: Int, height: Int, direction: Int) {
        if (!isOpen || !cacheManager.shouldPrefetch() || width <= 0) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            delay(100)
            val range = when (direction) {
                1 -> (currentPage + 1)..(currentPage + 2)
                -1 -> (currentPage - 2)..<currentPage
                else -> (currentPage - 2)..(currentPage + 2)
            }
            val ratio = documentRenderer.aspectRatio.takeIf { it > 0f } ?: (16f / 9f)
            val targetH = (width / ratio).toInt().coerceAtLeast(1)
            range.filter { it in 0 until getPageCount() }
                .filter { !cacheManager.pageExistsInCache(it) }
                .sortedBy { abs(it - currentPage) }
                .forEach { p ->
                    if (renderJobs[p]?.isActive != true) {
                        renderPageInternal(p, width, targetH, replaceActive = false, onBitmapReady = null)
                    }
                }
        }
    }

    override fun getPageDimensionsAsync(pageNo: Int, callback: (Size) -> Unit) {
        val w = documentRenderer.documentWidth.toInt().coerceAtLeast(1)
        val h = documentRenderer.documentHeight.toInt().coerceAtLeast(1)
        callback(Size(w, h))
    }

    override fun cancelRender(pageNo: Int) {
        renderJobs.remove(pageNo)?.cancel()
        renderCallbacks.remove(pageNo)
    }

    override fun cancelPrefetch() {
        prefetchJob?.cancel()
    }

    override fun closePdfRender() {
        if (!isOpen) return
        isOpen = false
        scope.coroutineContext.cancelChildren()
        // Closing the document renderer can be expensive; never block the
        // caller's thread (usually the main thread in onDestroy).
        closeScope.launch {
            renderMutex.withLock {
                runCatching { documentRenderer.close() }
            }
        }
    }

    private sealed interface Decision {
        data object Skip : Decision
        data object Join : Decision
        data class Start(val job: Job) : Decision
    }

    companion object {
        private const val TAG = "DocumentRendererCore"

        suspend fun create(
            context: Context,
            documentRenderer: DocumentRenderer,
            cacheIdentifier: String,
            cacheStrategy: CacheStrategy
        ): DocumentRendererCore = withContext(Dispatchers.IO) {
            val manager = CacheManager(context, cacheIdentifier, cacheStrategy).apply { initialize() }
            DocumentRendererCore(documentRenderer, manager)
        }
    }
}
