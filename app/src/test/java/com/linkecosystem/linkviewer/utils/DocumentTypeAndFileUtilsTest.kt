package com.linkecosystem.linkviewer.utils

import com.linkecosystem.linkviewer.data.model.DocumentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTypeAndFileUtilsTest {

    @Test
    fun detectsPowerPointAndPdfFromExtensionsAndMimeTypes() {
        assertEquals(DocumentType.PPTX, DocumentType.fromFilenameOrUri("deck.pptx"))
        assertEquals(DocumentType.PPTX, DocumentType.fromFilenameOrUri("deck.PPTX"))
        assertEquals(DocumentType.PPTX, DocumentType.fromFilenameOrUri("deck.ppsx"))
        assertEquals(DocumentType.PPTX, DocumentType.fromFilenameOrUri("deck.pptm"))
        assertEquals(DocumentType.PPT, DocumentType.fromFilenameOrUri("legacy.ppt"))
        assertEquals(DocumentType.PPT, DocumentType.fromFilenameOrUri("legacy.PPS"))
        assertEquals(DocumentType.PDF, DocumentType.fromFilenameOrUri("paper.pdf"))

        assertEquals(
            DocumentType.PPTX,
            DocumentType.fromFilenameOrUri(
                "content://com.whatsapp.provider/media/1234",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            )
        )
        assertEquals(
            DocumentType.PPT,
            DocumentType.fromFilenameOrUri(
                "content://com.android.providers.downloads/document/42",
                "application/vnd.ms-powerpoint"
            )
        )
        assertEquals(
            DocumentType.PPTX,
            DocumentType.fromFilenameOrUri(
                "content://media/external/file/99",
                "application/octet-stream",
                "Quarterly Review.pptx"
            )
        )

        assertTrue(DocumentType.isSupportedDocument("slides.pptx"))
        assertTrue(DocumentType.isSupportedDocument("slides.ppt"))
        assertTrue(DocumentType.isSupportedDocument("slides.pdf"))
        assertFalse(DocumentType.isSupportedDocument("photo.png", "image/png"))
    }

    @Test
    fun detectsTypeFromMagicHeaders() {
        val pdf = "%PDF-1.7".toByteArray()
        assertEquals(DocumentType.PDF, FileUtils.detectTypeFromHeader(pdf, pdf.size))

        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertEquals(DocumentType.PPTX, FileUtils.detectTypeFromHeader(zip, zip.size))

        val ole2 = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        assertEquals(DocumentType.PPT, FileUtils.detectTypeFromHeader(ole2, ole2.size))

        val unknown = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        assertNull(FileUtils.detectTypeFromHeader(unknown, unknown.size))
    }

    @Test
    fun extractsTrueExtensionWithQueryParameters() {
        assertEquals("pptx", DocumentType.extensionFor("https://example.com/talk.pptx?token=abc"))
        assertEquals("ppt", DocumentType.extensionFor("content://media/1", "application/vnd.ms-powerpoint"))
        assertEquals("pdf", DocumentType.extensionFor("doc.pdf"))
    }
}
