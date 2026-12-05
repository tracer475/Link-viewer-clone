package com.linkecosystem.linkviewer.ui.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.data.model.PdfDocument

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
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_document_card, parent, false)
        return RecentViewHolder(view)
    }

    override fun onBindViewHolder(holder: RecentViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class RecentViewHolder(private val view: View) : RecyclerView.ViewHolder(view) {
        private val root = view.findViewById<View>(R.id.row_root)
        private val cb = view.findViewById<ImageView>(R.id.cb)
        private val kebab = view.findViewById<View>(R.id.kebab)
        private val originalRightPadding = view.paddingRight

        fun bind(doc: PdfDocument) {
            DocumentCardBinder.bind(view, doc)

            val isSelected = selectedIds.contains(doc.id)
            if (isSelected) {
                root.setBackgroundResource(R.drawable.bg_recent_row_selected)
                cb.setBackgroundResource(R.drawable.bg_checkbox_selected)
                cb.setImageResource(R.drawable.ic_check_small)
                cb.imageTintList = android.content.res.ColorStateList.valueOf(0xFF000000.toInt())
            } else {
                root.setBackgroundResource(R.drawable.bg_elevated_md)
                cb.setBackgroundResource(R.drawable.bg_checkbox)
                cb.setImageDrawable(null)
            }

            cb.visibility = if (isSelecting) View.VISIBLE else View.GONE
            kebab.visibility = if (isSelecting) View.GONE else View.VISIBLE

            val density = root.context.resources.displayMetrics.density
            root.setPadding(
                root.paddingLeft,
                root.paddingTop,
                if (isSelecting) (12 * density).toInt() else originalRightPadding,
                root.paddingBottom
            )

            root.setOnClickListener {
                onItemClick(doc)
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
