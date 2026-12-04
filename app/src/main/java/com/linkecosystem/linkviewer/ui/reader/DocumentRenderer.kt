package com.linkecosystem.linkviewer.data.model

import android.graphics.Bitmap

/**
 * Common document type abstraction across PDF, PowerPoint, etc.
 */
enum class DocumentType(val mimeType: String, val extension: String, val label: String) {
    PDF("application/pdf", "pdf", "PDF"),
    PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx", "PPTX"),
    PPT("application/vnd.ms-powerpoint", "ppt", "PPT");

    val isPowerPoint: Boolean
        get() = this == PPTX || this == PPT

    companion object {
        private val PPTX_EXTENSIONS = setOf(".pptx", ".pptm", ".ppsx", ".potx")
        private val PPT_EXTENSIONS = setOf(".ppt", ".pps", ".pot")

        private val PPTX_MIMES = setOf(
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
            "application/vnd.openxmlformats-officedocument.presentationml.template",
            "application/vnd.ms-powerpoint.presentation.macroenabled.12",
            "application/vnd.ms-powerpoint.slideshow.macroenabled.12"
        )

        private val PPT_MIMES = setOf(
            "application/vnd.ms-powerpoint",
            "application/mspowerpoint",
            "application/powerpoint",
            "application/x-mspowerpoint"
        )

        fun fromFilenameOrUri(
            filenameOrUri: String,
            mimeType: String? = null,
            displayName: String? = null
        ): DocumentType {
            val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            if (mime != null) {
                if (mime == "application/pdf") return PDF
                if (mime in PPTX_MIMES || mime.contains("presentationml")) return PPTX
                if (mime in PPT_MIMES || mime.contains("ms-powerpoint")) return PPT
            }

            for (candidate in listOfNotNull(displayName, filenameOrUri)) {
                val lower = candidate.substringBefore('?').substringBefore('#').lowercase()
                if (PPTX_EXTENSIONS.any { lower.endsWith(it) }) return PPTX
                if (PPT_EXTENSIONS.any { lower.endsWith(it) }) return PPT
                if (lower.endsWith(".pdf")) return PDF
            }
            return PDF
        }

        fun isSupportedDocument(
            filenameOrUri: String,
            mimeType: String? = null,
            displayName: String? = null
        ): Boolean {
            val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            if (mime != null) {
                if (mime == "application/pdf" || mime in PPTX_MIMES || mime in PPT_MIMES ||
                    mime.contains("presentationml") || mime.contains("ms-powerpoint")
                ) {
                    return true
                }
            }
            for (candidate in listOfNotNull(displayName, filenameOrUri)) {
                val lower = candidate.substringBefore('?').substringBefore('#').lowercase()
                if (lower.endsWith(".pdf") ||
                    PPTX_EXTENSIONS.any { lower.endsWith(it) } ||
                    PPT_EXTENSIONS.any { lower.endsWith(it) }
                ) {
                    return true
                }
            }
            return false
        }

        fun extensionFor(
            filenameOrUri: String,
            mimeType: String? = null,
            displayName: String? = null
        ): String {
            for (candidate in listOfNotNull(displayName, filenameOrUri)) {
                val clean = candidate.substringBefore('?').substringBefore('#').lowercase()
                val match = (PPTX_EXTENSIONS + PPT_EXTENSIONS + ".pdf").firstOrNull { clean.endsWith(it) }
                if (match != null) return match.removePrefix(".")
            }
            return fromFilenameOrUri(filenameOrUri, mimeType, displayName).extension
        }
    }
}

/**
 * Unified text search result item across document types.
 */
data class DocumentSearchMatch(
    val pageIndex: Int, // 0-based
    val title: String,
    val snippet: String,
    val isTitleMatch: Boolean = false
)

/**
 * Common abstraction for rendering documents (PDF, PowerPoint, etc.)
 * as specified in Link Viewer architecture.
 */
interface DocumentRenderer : AutoCloseable {
    val documentType: DocumentType
    val pageCount: Int
    
    /** Natural aspect ratio of the document/slide (e.g. 1.777f for 16:9, 1.333f for 4:3) */
    val aspectRatio: Float
    
    /** Aspect ratio string representation (e.g. "16:9", "4:3", or "A4") */
    val aspectRatioString: String

    /** Native document width in logical units/points/twips */
    val documentWidth: Long

    /** Native document height in logical units/points/twips */
    val documentHeight: Long

    /** Title for a given 0-based page/slide index */
    fun getPageTitle(pageIndex: Int): String

    /** Speaker notes text for a given 0-based page/slide index, or empty string */
    fun getSpeakerNotes(pageIndex: Int): String

    /** Check if a page has non-empty speaker notes */
    fun hasSpeakerNotes(pageIndex: Int): Boolean {
        return getSpeakerNotes(pageIndex).trim().isNotEmpty()
    }

    /**
     * Renders a given page index at target pixel width and height into a Bitmap.
     * Guaranteed to run on a background worker thread.
     */
    suspend fun renderPage(pageIndex: Int, targetWidth: Int, targetHeight: Int): Bitmap?

    /**
     * Performs a text search across all pages/slides.
     * Order: title matches first, then body matches, in page/slide order.
     */
    suspend fun search(query: String): List<DocumentSearchMatch>

    /**
     * Export the entire document to a PDF file at targetPdfPath (e.g. for printing).
     */
    suspend fun exportToPdf(targetPdfPath: String): Boolean
}
