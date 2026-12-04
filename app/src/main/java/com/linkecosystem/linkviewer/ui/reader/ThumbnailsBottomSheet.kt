package com.linkecosystem.linkviewer.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.linkecosystem.linkviewer.databinding.BottomSheetThumbnailsBinding
import com.linkecosystem.linkviewer.utils.ThumbnailUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
        adapter = ThumbnailGridAdapter(pageCount) { page ->
            listener?.onPageClick(page)
            dismiss()
        }
        binding.thumbnailGrid.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.thumbnailGrid.adapter = adapter
        renderAllPages()
    }

    fun configure(file: File?, pageCount: Int, renderer: DocumentRenderer? = null) {
        this.file = file
        this.pageCount = pageCount
        this.documentRenderer = renderer
    }

    private fun renderAllPages() {
        val f = file
        val renderer = documentRenderer
        if (f == null && renderer == null) return
        if (pageCount <= 0) return
        for (i in 0 until pageCount) {
            val page = i
            scope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    if (renderer != null) {
                        val h = 260
                        val w = (h * renderer.aspectRatio).toInt().coerceAtLeast(1)
                        renderer.renderPage(page, w, h)
                    } else if (f != null) {
                        ThumbnailUtils.renderPageBitmap(f, page, 260)
                    } else null
                }
                bitmap?.let { adapter.putPageBitmap(page, it) }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "ThumbnailsBottomSheet"
    }
}
