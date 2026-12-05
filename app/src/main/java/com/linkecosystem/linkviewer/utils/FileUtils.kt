package com.linkecosystem.linkviewer.utils

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.linkecosystem.linkviewer.data.model.DocumentType
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Helpers for materializing content:// URIs into cache files (preserving the
 * real file extension for PDF and PowerPoint renderers) and for querying names.
 */
object FileUtils {

    fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file" || uri.scheme == null) {
            return uri.path?.let { File(it).name } ?: uri.lastPathSegment
        }
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else uri.lastPathSegment
            } ?: uri.lastPathSegment
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    fun querySize(context: Context, uri: Uri): Long? {
        if (uri.scheme == "file" || uri.scheme == null) {
            return File(uri.path.orEmpty()).length().takeIf { it >= 0 }
        }
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Last-modified timestamp (ms) when the provider exposes one. Used to
     * invalidate a cached copy if the source document changed in place.
     */
    private fun queryLastModified(context: Context, uri: Uri): Long? {
        if (uri.scheme == "file" || uri.scheme == null) {
            return File(uri.path.orEmpty()).lastModified().takeIf { it > 0L }
        }
        val candidates = listOf(
            android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED
        )
        for (column in candidates) {
            try {
                context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(column)
                        if (idx >= 0 && !c.isNull(idx)) {
                            val value = c.getLong(idx)
                            return if (column == android.provider.MediaStore.MediaColumns.DATE_MODIFIED) {
                                value * 1000L
                            } else {
                                value
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Try the next provider column.
            }
        }
        return null
    }

    private fun sourceStamp(context: Context, uri: Uri): String {
        val size = querySize(context, uri) ?: -1L
        val modified = queryLastModified(context, uri) ?: -1L
        return "$size:$modified"
    }

    /**
     * Sniffs the file header magic bytes from a URI or local file to detect
     * PDF, PPTX (ZIP/OpenXML), or legacy PPT (OLE2).
     */
    fun sniffDocumentType(context: Context, uri: Uri): DocumentType? {
        return try {
            val header = ByteArray(8)
            val read = openUriStream(context, uri)?.use { it.read(header) } ?: -1
            if (read < 4) return null
            detectTypeFromHeader(header, read)
        } catch (_: Exception) {
            null
        }
    }

    fun detectTypeFromFile(file: File): DocumentType? {
        return try {
            val header = ByteArray(8)
            val read = FileInputStream(file).use { it.read(header) }
            if (read < 4) null else detectTypeFromHeader(header, read)
        } catch (_: Exception) {
            null
        }
    }

    internal fun detectTypeFromHeader(header: ByteArray, length: Int): DocumentType? {
        if (length >= 4 &&
            header[0] == 0x25.toByte() && // %
            header[1] == 0x50.toByte() && // P
            header[2] == 0x44.toByte() && // D
            header[3] == 0x46.toByte()    // F
        ) {
            return DocumentType.PDF
        }
        if (length >= 4 &&
            header[0] == 0x50.toByte() && // P
            header[1] == 0x4B.toByte() && // K
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
        ) {
            return DocumentType.PPTX
        }
        if (length >= 8 &&
            header[0] == 0xD0.toByte() &&
            header[1] == 0xCF.toByte() &&
            header[2] == 0x11.toByte() &&
            header[3] == 0xE0.toByte() &&
            header[4] == 0xA1.toByte() &&
            header[5] == 0xB1.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0xE1.toByte()
        ) {
            return DocumentType.PPT
        }
        return null
    }

    private fun openUriStream(context: Context, uri: Uri) = when {
        uri.scheme == "file" || uri.scheme == null -> {
            val path = uri.path
            if (path.isNullOrEmpty()) null else FileInputStream(File(path))
        }
        else -> context.contentResolver.openInputStream(uri)
    }

    /**
     * Copies a URI into the cache directory as a stable, readable file with its
     * true file extension (.pdf, .pptx, .ppt, etc.).
     * Handles content://, file://, and bare filesystem paths safely.
     */
    fun copyToCache(
        context: Context,
        uri: Uri,
        key: String,
        filenameHint: String? = null,
        mimeTypeHint: String? = null
    ): File? {
        if (uri.scheme == "file" || uri.scheme == null) {
            val src = File(uri.path ?: return null)
            if (src.exists() && src.canRead()) return src
        }

        val dir = File(context.cacheDir, "docs")
        if (!dir.exists()) dir.mkdirs()

        val resolvedMime = mimeTypeHint ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val resolvedName = filenameHint ?: queryDisplayName(context, uri)
        val ext = DocumentType.extensionFor(uri.toString(), resolvedMime, resolvedName)

        // Reuse an existing cache copy only while the source is unchanged.
        // A stale copy (resized/replaced document) is deleted and re-imported.
        val currentStamp = sourceStamp(context, uri)
        val stampFile = File(dir, "$key.stamp")
        val existing = dir.listFiles { file ->
            file.isFile &&
                file.name.startsWith("$key.") &&
                !file.name.endsWith(".tmp") &&
                !file.name.endsWith(".stamp") &&
                file.length() > 0
        }?.firstOrNull()
        if (existing != null &&
            stampFile.exists() &&
            runCatching { stampFile.readText() }.getOrNull() == currentStamp
        ) {
            return existing
        }
        existing?.delete()
        stampFile.delete()

        return try {
            val inputStream = openUriStream(context, uri) ?: return null
            val tempOut = File(dir, "$key.tmp")
            inputStream.use { input ->
                FileOutputStream(tempOut).use { output ->
                    input.copyTo(output)
                }
            }
            if (!tempOut.exists() || tempOut.length() == 0L) {
                tempOut.delete()
                return null
            }
            // Refine extension via magic bytes if the filename/MIME didn't identify it reliably
            val sniffed = detectTypeFromFile(tempOut)
            val finalExt = if (sniffed != null && ext == "pdf" && sniffed != DocumentType.PDF) {
                sniffed.extension
            } else {
                ext
            }
            val finalOut = File(dir, "$key.$finalExt")
            if (finalOut.exists()) finalOut.delete()
            if (!tempOut.renameTo(finalOut)) {
                tempOut.copyTo(finalOut, overwrite = true)
                tempOut.delete()
            }
            runCatching { stampFile.writeText(currentStamp) }
            finalOut
        } catch (_: Exception) {
            null
        }
    }
}
