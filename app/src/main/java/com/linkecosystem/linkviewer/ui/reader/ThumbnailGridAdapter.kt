package com.linkecosystem.linkviewer.ui.reader

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.databinding.ItemThumbnailBinding

/** Page grid for the reader's page-overview sheet. */
class ThumbnailGridAdapter(
    private val pageCount: Int,
    private val onPageClick: (Int) -> Unit,
    private val onNeedBitmap: (Int) -> Unit
) : ListAdapter<Int, ThumbnailGridAdapter.VH>(DIFF) {

    /**
     * Bounded, access-ordered cache. We deliberately drop references instead of
     * recycling on eviction so an ImageView that still shows an evicted frame is
     * never handed a recycled bitmap; memory is bounded by [MAX_CACHED_BITMAPS].
     */
    private val pageBitmaps = object : LinkedHashMap<Int, Bitmap>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bitmap>?): Boolean =
            size > MAX_CACHED_BITMAPS
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemThumbnailBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = pageCount

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(position)
    }

    override fun onViewRecycled(holder: VH) {
        holder.clearImage()
        super.onViewRecycled(holder)
    }

    fun hasBitmap(page: Int): Boolean = pageBitmaps.containsKey(page)

    fun putPageBitmap(page: Int, bitmap: Bitmap) {
        pageBitmaps[page] = bitmap
        notifyItemChanged(page)
    }

    /** Recycles all retained thumbnails. Only safe once the grid view is gone. */
    fun clear() {
        pageBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        pageBitmaps.clear()
    }

    inner class VH(private val binding: ItemThumbnailBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(page: Int) {
            binding.pageNumber.text = binding.root.context.getString(
                R.string.bookmark_page,
                page + 1
            )
            val bitmap = pageBitmaps[page]
            if (bitmap != null && !bitmap.isRecycled) {
                binding.thumbnail.setImageBitmap(bitmap)
                binding.thumbnail.scaleType = ImageView.ScaleType.FIT_CENTER
                binding.thumbnail.alpha = 1f
            } else {
                clearImage()
                onNeedBitmap(page)
            }
            binding.root.setOnClickListener { onPageClick(page) }
        }

        fun clearImage() {
            binding.thumbnail.setImageDrawable(null)
        }
    }

    companion object {
        /** Roughly 48 * 360x260 ARGB thumbs ≈ 18 MB worst case. */
        private const val MAX_CACHED_BITMAPS = 48

        val DIFF = object : DiffUtil.ItemCallback<Int>() {
            override fun areItemsTheSame(oldItem: Int, newItem: Int) = oldItem == newItem
            override fun areContentsTheSame(oldItem: Int, newItem: Int) = oldItem == newItem
        }
    }
}
