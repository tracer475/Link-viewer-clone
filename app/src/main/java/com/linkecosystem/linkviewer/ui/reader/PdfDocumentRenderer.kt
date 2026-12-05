package com.linkecosystem.linkviewer.ui.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.linkecosystem.linkviewer.data.model.DocumentRenderer
import com.linkecosystem.linkviewer.data.model.DocumentSearchMatch
import com.linkecosystem.linkviewer.data.model.DocumentType
import com.linkecosystem.linkviewer.utils.PdfTextIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * PDF implementation of [DocumentRenderer] backed by Android's [PdfRenderer] and [PdfTextIndex].
 */
class PdfDocumentRenderer(
    private val context: Context,
    private val file: File
) : DocumentRenderer {

    override val documentType: DocumentType = DocumentType.PDF
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var textIndex: PdfTextIndex? = null
    private val renderMutex = Mutex()

    init {
        runCatching {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd = fd
            renderer = PdfRenderer(fd)
        }
        textIndex = PdfTextIndex(file)
    }

    override val pageCount: Int
        get() = renderer?.pageCount ?: 0

    override val aspectRatio: Float
        get() = 0.707f

    override val aspectRatioString: String
        get() = "A4"

    override val documentWidth: Long
        get() = 595L

    override val documentHeight: Long
        get() = 842L

    override fun getPageTitle(pageIndex: Int): String = "Page ${pageIndex + 1}"

    override fun getSpeakerNotes(pageIndex: Int): String = ""

    override suspend fun renderPage(pageIndex: Int, targetWidth: Int, targetHeight: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            renderMutex.withLock {
                val r = renderer ?: return@withLock null
                if (pageIndex !in 0 until r.pageCount || targetWidth <= 0 || targetHeight <= 0) {
                    return@withLock null
                }
                try {
                    r.openPage(pageIndex).use { page ->
                        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }

    override suspend fun search(query: String): List<DocumentSearchMatch> = withContext(Dispatchers.IO) {
        val idx = textIndex ?: return@withContext emptyList()
        idx.search(query).map { m ->
            DocumentSearchMatch(
                pageIndex = m.page,
                title = "Page ${m.page + 1}",
                snippet = m.snippet,
                isTitleMatch = false
            )
        }
    }

    override suspend fun exportToPdf(targetPdfPath: String): Boolean = withContext(Dispatchers.IO) {
        try {
            file.copyTo(File(targetPdfPath), overwrite = true)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
        textIndex = null
    }
}
