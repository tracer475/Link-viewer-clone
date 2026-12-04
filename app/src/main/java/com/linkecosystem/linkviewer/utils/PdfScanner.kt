package com.linkecosystem.linkviewer.utils

import android.content.ContentResolver
import android.net.Uri
import android.provider.MediaStore

/**
 * Scans the device's MediaStore for PDF files. Behaves like a gallery app
 * for PDFs: no folder browsing required.
 *
 * On Android 13+ (API 33+) there is no READ_MEDIA_* granular type for PDFs,
 * so this query returns what the OS exposes to the app. For broader coverage
 * the app offers an opt-in "All files access" toggle (MANAGE_EXTERNAL_STORAGE)
 * in Global Settings; if that is granted, the same query returns more results.
 */
object PdfScanner {

    data class ScannedPdf(
        val uri: Uri,
        val filename: String,
        val fileSize: Long,
        val dateAdded: Long,
        val dateModified: Long
    )

    private const val MIME_PDF = "application/pdf"
    private const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    private const val MIME_PPSX = "application/vnd.openxmlformats-officedocument.presentationml.slideshow"
    private const val MIME_PPTM = "application/vnd.ms-powerpoint.presentation.macroEnabled.12"
    private const val MIME_PPT = "application/vnd.ms-powerpoint"

    private val projection = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_ADDED,
        MediaStore.Files.FileColumns.DATE_MODIFIED
    )

    private val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    /**
     * Queries every external volume for PDF and PowerPoint (.pptx, .ppt, .ppsx, .pptm) files.
     */
    fun scanPdfs(resolver: ContentResolver): List<ScannedPdf> {
        val result = mutableListOf<ScannedPdf>()
        val selection = "${MediaStore.Files.FileColumns.MIME_TYPE} IN (?, ?, ?, ?, ?) " +
            "OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.pdf' " +
            "OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.pptx' " +
            "OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.ppt' " +
            "OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.ppsx' " +
            "OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.pptm'"
        val args = arrayOf(MIME_PDF, MIME_PPTX, MIME_PPT, MIME_PPSX, MIME_PPTM)

        resolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = Uri.withAppendedPath(collection, id.toString())
                result.add(
                    ScannedPdf(
                        uri = uri,
                        filename = cursor.getString(nameCol) ?: "PDF_$id",
                        fileSize = cursor.getLong(sizeCol),
                        // DATE_ADDED / DATE_MODIFIED are stored in seconds.
                        dateAdded = cursor.getLong(addedCol) * 1000L,
                        dateModified = cursor.getLong(modifiedCol) * 1000L
                    )
                )
            }
        }
        return result
    }
}
