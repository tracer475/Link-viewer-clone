package com.linkecosystem.linkviewer.ui.reader

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.linkecosystem.linkviewer.data.model.DocumentRenderer
import com.linkecosystem.linkviewer.data.model.DocumentSearchMatch
import com.linkecosystem.linkviewer.data.model.DocumentType
import com.linkecosystem.linkviewer.utils.FileUtils
import com.linkecosystem.linkviewer.utils.ppt.LegacyPptParser
import com.linkecosystem.linkviewer.utils.ppt.ParsedPresentation
import com.linkecosystem.linkviewer.utils.ppt.PowerPointCanvasRenderer
import com.linkecosystem.linkviewer.utils.ppt.PptxParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Pure-Android PowerPoint (.pptx, .pptm, .ppsx, .ppt, .pps) implementation of [DocumentRenderer].
 * Parses OpenXML or legacy OLE2 binary presentations and renders slides natively to [Bitmap] via [PowerPointCanvasRenderer].
 */
class PptxDocumentRenderer(
    private val context: Context,
    private val file: File
) : DocumentRenderer {

    override val documentType: DocumentType = run {
        val sniffed = FileUtils.detectTypeFromFile(file)
        when {
            sniffed != null && sniffed.isPowerPoint -> sniffed
            else -> DocumentType.fromFilenameOrUri(file.name)
        }
    }

    private var presentation: ParsedPresentation? = null
    private var canvasRenderer: PowerPointCanvasRenderer? = null
    private val renderMutex = Mutex()

    var isEncrypted: Boolean = false
        private set

    companion object {
        private const val TAG = "PptxDocumentRenderer"
    }

    suspend fun initialize(@Suppress("UNUSED_PARAMETER") activity: Activity? = null) = withContext(Dispatchers.IO) {
        renderMutex.withLock {
            if (presentation != null) return@withLock
            try {
                val sniffed = FileUtils.detectTypeFromFile(file)
                val parsed = when {
                    sniffed == DocumentType.PPT -> LegacyPptParser.parse(file)
                    sniffed == DocumentType.PPTX -> PptxParser.parse(file)
                    file.name.lowercase().endsWith(".ppt") || file.name.lowercase().endsWith(".pps") ->
                        LegacyPptParser.parse(file)
                    else -> PptxParser.parse(file)
                }
                isEncrypted = parsed.isEncrypted
                presentation = parsed
                canvasRenderer = PowerPointCanvasRenderer(parsed)
                Log.i(TAG, "Loaded PowerPoint (${parsed.slides.size} slides, encrypted=$isEncrypted): ${file.name}")
            } catch (e: Throwable) {
                Log.e(TAG, "Error loading PowerPoint: ${file.name}", e)
            }
        }
    }

    override val pageCount: Int
        get() = presentation?.slides?.size ?: 0

    override val aspectRatio: Float
        get() {
            val p = presentation ?: return 16f / 9f
            val h = p.slideHeightPt
            return if (h > 0f) p.slideWidthPt / h else 16f / 9f
        }

    override val aspectRatioString: String
        get() {
            val ratio = aspectRatio
            return when {
                ratio in 1.70f..1.85f -> "16:9"
                ratio in 1.55f..1.68f -> "16:10"
                ratio in 1.28f..1.40f -> "4:3"
                ratio in 0.95f..1.05f -> "1:1"
                else -> String.format("%.2f:1", ratio)
            }
        }

    override val documentWidth: Long
        get() = presentation?.slideWidthPt?.toLong()?.coerceAtLeast(1L) ?: 960L

    override val documentHeight: Long
        get() = presentation?.slideHeightPt?.toLong()?.coerceAtLeast(1L) ?: 540L

    override fun getPageTitle(pageIndex: Int): String {
        val slide = presentation?.slides?.getOrNull(pageIndex)
        return slide?.title ?: "Slide ${pageIndex + 1}"
    }

    override fun getSpeakerNotes(pageIndex: Int): String {
        return presentation?.slides?.getOrNull(pageIndex)?.speakerNotes.orEmpty()
    }

    override suspend fun renderPage(pageIndex: Int, targetWidth: Int, targetHeight: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            if (pageIndex < 0 || pageIndex >= pageCount) return@withContext null
            if (targetWidth <= 0 || targetHeight <= 0) return@withContext null
            renderMutex.withLock {
                val renderer = canvasRenderer ?: return@withLock null
                try {
                    renderer.renderSlideToBitmap(pageIndex, targetWidth, targetHeight)
                } catch (e: Throwable) {
                    Log.e(TAG, "Error rendering slide $pageIndex", e)
                    null
                }
            }
        }

    override suspend fun search(query: String): List<DocumentSearchMatch> = withContext(Dispatchers.IO) {
        val q = query.trim()
        val slides = presentation?.slides ?: return@withContext emptyList()
        if (q.isEmpty()) return@withContext emptyList()

        val titleMatches = mutableListOf<DocumentSearchMatch>()
        val bodyMatches = mutableListOf<DocumentSearchMatch>()

        for (slide in slides) {
            val titleHasMatch = slide.title.contains(q, ignoreCase = true)
            val combinedBody = buildString {
                if (slide.bodyText.isNotBlank()) append(slide.bodyText)
                if (slide.speakerNotes.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(slide.speakerNotes)
                }
            }
            val bodyHasMatch = combinedBody.contains(q, ignoreCase = true)

            if (titleHasMatch) {
                val snippet = if (bodyHasMatch) createSnippet(combinedBody, q) else slide.title
                titleMatches.add(
                    DocumentSearchMatch(
                        pageIndex = slide.index,
                        title = slide.title,
                        snippet = snippet,
                        isTitleMatch = true
                    )
                )
            } else if (bodyHasMatch) {
                bodyMatches.add(
                    DocumentSearchMatch(
                        pageIndex = slide.index,
                        title = slide.title,
                        snippet = createSnippet(combinedBody, q),
                        isTitleMatch = false
                    )
                )
            }
        }

        titleMatches + bodyMatches
    }

    private fun createSnippet(text: String, query: String): String {
        val idx = text.indexOf(query, ignoreCase = true)
        if (idx == -1) return text.take(60)
        val start = (idx - 25).coerceAtLeast(0)
        val end = (idx + query.length + 35).coerceAtMost(text.length)
        var snip = text.substring(start, end).replace('\n', ' ').trim()
        if (start > 0) snip = "...$snip"
        if (end < text.length) snip = "$snip..."
        return snip
    }

    override suspend fun exportToPdf(targetPdfPath: String): Boolean = withContext(Dispatchers.IO) {
        renderMutex.withLock {
            canvasRenderer?.exportToPdf(targetPdfPath) ?: false
        }
    }

    override fun close() {
        runCatching { canvasRenderer?.close() }
        runCatching { presentation?.imageResolver?.close() }
        canvasRenderer = null
        presentation = null
    }
}
