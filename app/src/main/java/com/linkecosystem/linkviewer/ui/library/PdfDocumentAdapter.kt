package com.linkecosystem.linkviewer.ui.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.R
import kotlinx.coroutines.launch
import com.linkecosystem.linkviewer.data.model.LibraryView
import com.linkecosystem.linkviewer.data.model.PdfDocument
import com.linkecosystem.linkviewer.databinding.ItemPdfGridBinding
import com.linkecosystem.linkviewer.utils.Formatters

/**
 * Adapter for the Library's main list. Switches between LIST and GRID item
 * layouts based on the current view mode.
 */
class PdfDocumentAdapter(
    private val onItemClick: (PdfDocument) -> Unit
) : ListAdapter<PdfDocument, RecyclerView.ViewHolder>(DIFF) {

    // Default matches AppSettings.Settings.libraryView = LIST (spec: "default to a clean organized list layout")
    private var viewMode: LibraryView = LibraryView.LIST
    private var showThumbnails: Boolean = true

    fun setViewMode(mode: LibraryView) {
        if (viewMode != mode) {
            viewMode = mode
            notifyDataSetChanged()
        }
    }

    fun setShowThumbnails(enabled: Boolean) {
        if (showThumbnails != enabled) {
            showThumbnails = enabled
            notifyDataSetChanged()
        }
    }

    override fun getItemViewType(position: Int): Int =
        if (viewMode == LibraryView.GRID) TYPE_GRID else TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == TYPE_GRID) {
            val binding = ItemPdfGridBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            GridViewHolder(binding)
        } else {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_document_card, parent, false)
            ListViewHolder(view)
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val doc = getItem(position)
        when (holder) {
            is GridViewHolder -> holder.bind(doc)
            is ListViewHolder -> holder.bind(doc)
        }
    }

    private fun bindThumbnail(
        imageView: android.widget.ImageView,
        doc: PdfDocument,
        targetWidth: Int
    ) {
        val docType = com.linkecosystem.linkviewer.data.model.DocumentType.fromFilenameOrUri(doc.filename)
        if (docType.isPowerPoint) {
            imageView.setImageResource(R.drawable.ic_pptx_redesigned)
            imageView.clearColorFilter()
        } else {
            imageView.setImageResource(R.drawable.ic_document)
            imageView.setColorFilter(imageView.context.getColor(R.color.accent))
        }
    }

    inner class ListViewHolder(private val view: View) :
        RecyclerView.ViewHolder(view) {
        fun bind(doc: PdfDocument) {
            DocumentCardBinder.bind(view, doc)
            // This tab has no per-row menu/selection; keep the shared card
            // layout visually identical to Recent.
            view.findViewById<View>(R.id.cb).isVisible = false
            view.findViewById<View>(R.id.kebab).isVisible = false
            view.setOnClickListener { onItemClick(doc) }
        }
    }

    inner class GridViewHolder(private val binding: ItemPdfGridBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(doc: PdfDocument) {
            bindThumbnail(binding.itemThumbnail, doc, binding.itemThumbnail.width.takeIf { it > 0 } ?: 120)
            binding.itemFilename.text = doc.filename
            binding.itemSize.text = Formatters.fileSize(doc.fileSize)
            binding.itemPagesBadge.text = if (doc.pageCount > 0) "${doc.pageCount} pg" else "—"
            binding.root.setOnClickListener { onItemClick(doc) }
        }
    }

    companion object {
        private const val TYPE_LIST = 0
        private const val TYPE_GRID = 1

        val DIFF = object : DiffUtil.ItemCallback<PdfDocument>() {
            override fun areItemsTheSame(oldItem: PdfDocument, newItem: PdfDocument) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: PdfDocument, newItem: PdfDocument) =
                oldItem == newItem
        }
    }
}
