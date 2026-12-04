package com.linkecosystem.linkviewer.ui.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.data.model.PdfDocument
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentFilesAdapter(
    private val onItemClick: (PdfDocument) -> Unit,
    private val onLongClick: (PdfDocument) -> Unit,
    private val onMenuClick: (PdfDocument) -> Unit
) : ListAdapter<PdfDocument, RecentFilesAdapter.RecentViewHolder>(DIFF) {

    var selectedIds = setOf<Long>()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var isSelecting = false
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecentViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_recent_file_redesigned, parent, false)
        return RecentViewHolder(view)
    }

    override fun onBindViewHolder(holder: RecentViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class RecentViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view.findViewById<View>(R.id.row_root)
        private val cb = view.findViewById<ImageView>(R.id.cb)
        private val pdfBadge = view.findViewById<TextView>(R.id.pdf_badge)
        private val docTypeIcon = view.findViewById<ImageView>(R.id.doc_type_icon)
        private val docTypeLabel = view.findViewById<TextView>(R.id.doc_type_label)
        private val filename = view.findViewById<TextView>(R.id.row_fname)
        private val fmeta = view.findViewById<TextView>(R.id.row_fmeta)
        private val kebab = view.findViewById<View>(R.id.kebab)

        fun bind(doc: PdfDocument) {
            filename.text = doc.filename

            val docType = com.linkecosystem.linkviewer.data.model.DocumentType.fromFilenameOrUri(doc.filename)
            if (docType.isPowerPoint) {
                docTypeIcon?.setImageResource(R.drawable.ic_pptx_mark)
                docTypeLabel?.text = docType.label
                docTypeLabel?.setBackgroundColor(0xFFFF6600.toInt())
                pdfBadge.setBackgroundResource(R.drawable.bg_pptx_badge)
                pdfBadge.setTextColor(0xFFFF6600.toInt())
            } else {
                docTypeIcon?.setImageResource(R.drawable.ic_pdf_mark)
                docTypeLabel?.text = "PDF"
                docTypeLabel?.setBackgroundColor(0xFFE5342B.toInt())
                pdfBadge.setBackgroundResource(R.drawable.bg_pdf_badge)
                pdfBadge.setTextColor(0xFFE5342B.toInt())
            }

            val pages = if (doc.pageCount > 0) "${doc.pageCount}" else "?"
            pdfBadge.text = pages

            val unit = if (docType.isPowerPoint) "slides" else "pg"
            val format = SimpleDateFormat("MMM d", Locale.getDefault())
            val openedStr = if (doc.lastOpened > 0) "opened ${format.format(Date(doc.lastOpened))}" else ""
            fmeta.text = "$pages $unit" + (if (openedStr.isNotEmpty()) " · $openedStr" else "")

            val isSelected = selectedIds.contains(doc.id)
            if (isSelected) {
                root.setBackgroundResource(R.drawable.bg_recent_row_selected)
                cb.setBackgroundResource(R.drawable.bg_checkbox_selected)
                cb.setImageResource(R.drawable.ic_check_small)
                cb.imageTintList = android.content.res.ColorStateList.valueOf(0xFF000000.toInt())
            } else {
                root.setBackgroundResource(R.drawable.bg_recent_row)
                cb.setBackgroundResource(R.drawable.bg_checkbox)
                cb.setImageDrawable(null)
            }

            cb.visibility = if (isSelecting) View.VISIBLE else View.GONE
            kebab.visibility = if (isSelecting) View.GONE else View.VISIBLE
            
            val paddingRight = if (isSelecting) 12 else 8
            root.setPadding(root.paddingLeft, root.paddingTop, (paddingRight * root.context.resources.displayMetrics.density).toInt(), root.paddingBottom)

            root.setOnClickListener {
                if (isSelecting) {
                    onItemClick(doc) // Toggle selection
                } else {
                    onItemClick(doc) // Open file
                }
            }
            
            root.setOnLongClickListener {
                if (!isSelecting) {
                    onLongClick(doc)
                    true
                } else false
            }

            kebab.setOnClickListener {
                onMenuClick(doc)
            }
        }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<PdfDocument>() {
            override fun areItemsTheSame(oldItem: PdfDocument, newItem: PdfDocument) =
                oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: PdfDocument, newItem: PdfDocument) =
                oldItem == newItem
        }
    }
}
