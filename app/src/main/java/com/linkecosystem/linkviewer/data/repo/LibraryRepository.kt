package com.linkecosystem.linkviewer.data.repo

import android.content.Context
import android.net.Uri
import com.linkecosystem.linkviewer.data.AppDatabase
import com.linkecosystem.linkviewer.data.dao.BookmarkDao
import com.linkecosystem.linkviewer.data.dao.FileSettingsDao
import com.linkecosystem.linkviewer.data.dao.PdfDocumentDao
import com.linkecosystem.linkviewer.data.model.Bookmark
import com.linkecosystem.linkviewer.data.model.BookmarkWithDocument
import com.linkecosystem.linkviewer.data.model.FileSettings
import com.linkecosystem.linkviewer.data.model.PdfDocument
import com.linkecosystem.linkviewer.utils.PdfScanner

import kotlinx.coroutines.flow.Flow

/**
 * Single repository over the Room database, MediaStore scanning and the
 * thumbnail cache. The ViewModels talk to nothing else.
 */
class LibraryRepository(context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val appContext = context.applicationContext

    val context: Context get() = appContext

    private val documentDao: PdfDocumentDao = db.pdfDocumentDao()
    private val fileSettingsDao: FileSettingsDao = db.fileSettingsDao()
    private val bookmarkDao: BookmarkDao = db.bookmarkDao()
    private val pdfAnnotationDao = db.pdfAnnotationDao()

    // ------------------------------------------------------------------ annotations

    fun observeAnnotationsForPage(documentId: Long, page: Int): Flow<List<com.linkecosystem.linkviewer.data.model.PdfAnnotation>> =
        pdfAnnotationDao.observeForPage(documentId, page)

    fun observeAnnotationsForDocument(documentId: Long): Flow<List<com.linkecosystem.linkviewer.data.model.PdfAnnotation>> =
        pdfAnnotationDao.observeForDocument(documentId)

    suspend fun addAnnotation(annotation: com.linkecosystem.linkviewer.data.model.PdfAnnotation): Long {
        return pdfAnnotationDao.insert(annotation)
    }

    suspend fun updateAnnotation(annotation: com.linkecosystem.linkviewer.data.model.PdfAnnotation) {
        pdfAnnotationDao.update(annotation)
    }

    suspend fun removeAnnotation(id: Long) {
        pdfAnnotationDao.delete(id)
    }

    // ------------------------------------------------------------------ documents

    fun observeAllDocuments(): Flow<List<PdfDocument>> = documentDao.observeAll()

    fun observeRecent(): Flow<List<PdfDocument>> = documentDao.observeRecent()

    suspend fun getDocument(id: Long): PdfDocument? = documentDao.getById(id)

    suspend fun getDocumentByUri(uri: String): PdfDocument? = documentDao.getByUri(uri)

    /**
     * Full re-scan of MediaStore. Upserts every discovered PDF (preserving
     * metadata already tracked for existing URIs) and lazily renders
     * thumbnails. Runs on the caller's dispatcher (IO).
     */
    suspend fun refreshLibrary() {
        val scanned = try {
            PdfScanner.scanPdfs(appContext.contentResolver)
        } catch (t: Throwable) {
            // Most likely a missing storage permission (SecurityException).
            // Swallow it so the app opens; the scan retries after grant.
            com.linkecosystem.linkviewer.utils.AppLogger.e("Library scan failed (storage permission missing?)", t)
            return
        }

        for (pdf in scanned) {
            try {
                val existing = documentDao.getByUri(pdf.uri.toString())
                if (existing != null) {
                    documentDao.setFileSize(existing.id, pdf.fileSize)
                    documentDao.setDateModified(existing.id, pdf.dateModified)
                } else {
                    val now = System.currentTimeMillis()
                    val id = documentDao.upsert(
                        PdfDocument(
                            uri = pdf.uri.toString(),
                            filename = pdf.filename,
                            fileSize = pdf.fileSize,
                            pageCount = 0,
                            dateAdded = pdf.dateAdded.takeIf { it > 0 } ?: now,
                            dateModified = pdf.dateModified.takeIf { it > 0 } ?: now,
                            lastOpened = 0L
                        )
                    )
                    // Create the default per-file settings row up front.
                    fileSettingsDao.upsert(FileSettings(documentId = id))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                com.linkecosystem.linkviewer.utils.AppLogger.e("Failed to process pdf ${pdf.uri}", t)
            }
        }

        // Drop indexes for PDFs that no longer exist on the device.
        pruneMissing(scanned.map { it.uri.toString() }.toSet())
    }

    /**
     * Removes library rows whose MediaStore file is no longer present.
     *
     * Only `content://media/...` rows are pruned. Documents imported from
     * third-party providers (SAF, Downloads, Drive, …) are never part of a
     * MediaStore scan and must survive so their library entries are not lost.
     * An empty scan is treated as "unknown" rather than "everything deleted".
     */
    private suspend fun pruneMissing(validUris: Set<String>) {
        if (validUris.isEmpty()) return
        documentDao.getAllUris()
            .filter { it.startsWith(MEDIA_URI_PREFIX) }
            .filterNot { it in validUris }
            .forEach { uri ->
                try {
                    documentDao.deleteByUri(uri)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    com.linkecosystem.linkviewer.utils.AppLogger.e("Failed to prune missing pdf $uri", t)
                }
            }
    }


    // ------------------------------------------------------------------ lifecycle

    suspend fun markOpened(documentId: Long) {
        documentDao.setLastOpened(documentId, System.currentTimeMillis())
    }

    suspend fun setPageCount(documentId: Long, pageCount: Int) {
        documentDao.setPageCount(documentId, pageCount)
    }

    /**
     * Indexes a file opened from outside (Open With / Share intent) and
     * returns its id, creating the file and settings rows if necessary.
     */
    suspend fun importExternalPdf(
        uri: Uri,
        filename: String?,
        size: Long?,
        mimeType: String? = null
    ): Long {
        val existing = documentDao.getByUri(uri.toString())
        if (existing != null) return existing.id

        val rawName = filename?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment
        val resolvedType = com.linkecosystem.linkviewer.data.model.DocumentType.fromFilenameOrUri(
            uri.toString(),
            mimeType,
            rawName
        )
        val fn = when {
            rawName.isNullOrBlank() -> "Imported.${resolvedType.extension}"
            rawName.contains('.') -> rawName
            else -> "$rawName.${resolvedType.extension}"
        }
        val sz = size ?: 0L
        if (sz > 0) {
            val similar = documentDao.getByFilenameAndSize(fn, sz)
            if (similar != null) return similar.id
        }

        val now = System.currentTimeMillis()
        val id = documentDao.upsert(
            PdfDocument(
                uri = uri.toString(),
                filename = fn,
                fileSize = sz,
                pageCount = 0,
                dateAdded = now,
                dateModified = now
            )
        )
        fileSettingsDao.upsert(FileSettings(documentId = id))
        return id
    }

    // ------------------------------------------------------------------ per-file settings

    suspend fun getFileSettings(documentId: Long): FileSettings? =
        fileSettingsDao.get(documentId)

    fun observeFileSettings(documentId: Long): Flow<FileSettings?> =
        fileSettingsDao.observe(documentId)

    suspend fun ensureFileSettings(documentId: Long): FileSettings {
        val existing = fileSettingsDao.get(documentId)
        if (existing != null) return existing
        val fresh = FileSettings(documentId = documentId)
        fileSettingsDao.upsert(fresh)
        return fresh
    }

    suspend fun saveFileSettings(settings: FileSettings) =
        fileSettingsDao.upsert(settings)

    suspend fun resetFileSettingsOverrides(documentId: Long) =
        fileSettingsDao.resetOverrides(documentId)

    // ------------------------------------------------------------------ bookmarks

    fun observeBookmarksForDocument(documentId: Long): Flow<List<Bookmark>> =
        bookmarkDao.observeForDocument(documentId)

    fun observeAllBookmarks(): Flow<List<BookmarkWithDocument>> =
        bookmarkDao.observeAllWithDocuments()

    suspend fun isBookmarked(documentId: Long, pageNumber: Int): Boolean =
        bookmarkDao.getByPage(documentId, pageNumber) != null

    suspend fun addBookmark(documentId: Long, pageNumber: Int, label: String?): Boolean {
        val exists = bookmarkDao.getByPage(documentId, pageNumber) != null
        if (exists) return false
        bookmarkDao.insert(Bookmark(documentId = documentId, pageNumber = pageNumber, label = label))
        return true
    }

    suspend fun removeBookmark(id: Long) = bookmarkDao.delete(id)

    suspend fun removeBookmarkByPage(documentId: Long, pageNumber: Int) =
        bookmarkDao.deleteByPage(documentId, pageNumber)

    // ------------------------------------------------------------------ reset / data management

    suspend fun clearRecentFiles() = documentDao.clearLastOpened()

    suspend fun clearLastOpenedForIds(ids: Set<Long>) {
        documentDao.clearLastOpenedForIds(ids.toList())
    }

    suspend fun restoreLastOpened(snapshot: List<Pair<Long, Long>>) {
        snapshot.forEach { (id, time) ->
            documentDao.setLastOpened(id, time)
        }
    }

    suspend fun resetAppData() {
        bookmarkDao.deleteAll()
        fileSettingsDao.deleteAll()
        documentDao.deleteAll()
    }

    private companion object {
        /** Rows owned by MediaStore; third-party SAF URIs must never be pruned. */
        const val MEDIA_URI_PREFIX = "content://media/"
    }
}
