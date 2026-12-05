package com.linkecosystem.linkviewer.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.linkecosystem.linkviewer.data.model.DocumentRenderer
import com.linkecosystem.linkviewer.databinding.BottomSheetThumbnailsBinding
import com.linkecosystem.linkviewer.utils.ThumbnailUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/** Page-overview thumbnail grid for the current file. */
class ThumbnailsBottomSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onPageClick(page: Int)
    }

    private var _binding: BottomSheetThumbnailsBinding? = null
    private val binding get() = _binding!!
    private var listener: Listener? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var adapter: ThumbnailGridAdapter

    private var file: File? = null
    private var pageCount = 0
    private var documentRenderer: DocumentRenderer? = null

    // Thumbnails are rendered lazily as the grid scrolls into view. Bound the
    // number of simultaneous renders so a long document cannot flood the thread
    // pool/Bitmap memory, and serialise access to a shared DocumentRenderer.
    private val renderLimiter = Semaphore(2)
    private val rendererMutex = Mutex()
    private val inFlight: MutableSet<Int> = Collections.synchronizedSet(mutableSetOf())

    fun setListener(listener: Listener) {
        this.listener = listener
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetThumbnailsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = ThumbnailGridAdapter(
            pageCount = pageCount,
            onPageClick = { page ->
                listener?.onPageClick(page)
                dismiss()
            },
            onNeedBitmap = { page -> ensureThumbnail(page) }
        )
        binding.thumbnailGrid.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.thumbnailGrid.adapter = adapter
    }

    fun configure(file: File?, pageCount: Int, renderer: DocumentRenderer? = null) {
        this.file = file
        this.pageCount = pageCount
        this.documentRenderer = renderer
    }

    /** Renders a single page thumbnail if it is not already cached/shown. */
    private fun ensureThumbnail(page: Int) {
        if (page < 0 || page >= pageCount) return
        if (!::adapter.isInitialized) return
        if (adapter.hasBitmap(page)) return
        if (!inFlight.add(page)) return

        val f = file
        val renderer = documentRenderer
        if (f == null && renderer == null) {
            inFlight.remove(page)
            return
        }

        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                renderLimiter.withPermit {
                    try {
                        if (renderer != null) {
                            // A shared renderer may also be used by the reader; never
                            // call it concurrently with another thumbnail render.
                            rendererMutex.withLock {
                                val h = 260
                                val w = (h * renderer.aspectRatio).toInt().coerceAtLeast(1)
                                renderer.renderPage(page, w, h)
                            }
                        } else if (f != null) {
                            ThumbnailUtils.renderPageBitmap(f, page, 260)
                        } else {
                            null
                        }
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            inFlight.remove(page)
            if (bitmap == null) return@launch
            if (_binding == null || !isAdded || !::adapter.isInitialized) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return@launch
            }
            adapter.putPageBitmap(page, bitmap)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // Release every thumbnail bitmap while the grid is going away; the
        // adapter otherwise keeps them alive until the fragment is collected.
        if (::adapter.isInitialized) adapter.clear()
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        const val TAG = "ThumbnailsBottomSheet"
    }
}
