package com.rajat.pdfviewer

import android.graphics.Bitmap
import android.util.Size

/**
 * Common rendering core contract shared by PDF ([PdfRendererCore]) and
 * non-PDF document renderers ([DocumentRendererCore], e.g. PowerPoint slides).
 */
interface PageRendererCore {
    fun getPageCount(): Int
    suspend fun getBitmapFromCache(pageNo: Int): Bitmap?
    fun renderPage(
        pageNo: Int,
        bitmap: Bitmap,
        onBitmapReady: ((success: Boolean, pageNo: Int, bitmap: Bitmap?) -> Unit)? = null
    )
    fun schedulePrefetch(currentPage: Int, width: Int, height: Int, direction: Int)
    fun getPageDimensionsAsync(pageNo: Int, callback: (Size) -> Unit)
    fun cancelRender(pageNo: Int)
    fun cancelPrefetch()
    fun closePdfRender()
}
