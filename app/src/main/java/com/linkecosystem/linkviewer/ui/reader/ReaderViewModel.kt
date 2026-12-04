package com.linkecosystem.linkviewer.ui.reader

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.linkecosystem.linkviewer.LinkViewerApp
import com.linkecosystem.linkviewer.data.datastore.AppSettings
import com.linkecosystem.linkviewer.data.model.Bookmark
import com.linkecosystem.linkviewer.data.model.ColorMode
import com.linkecosystem.linkviewer.data.model.FileSettings
import com.linkecosystem.linkviewer.data.model.PdfDocument
import com.linkecosystem.linkviewer.data.model.ReadingMode
import com.linkecosystem.linkviewer.data.repo.LibraryRepository
import com.linkecosystem.linkviewer.utils.FileUtils
import com.linkecosystem.linkviewer.utils.PdfTextIndex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

sealed class LoadRequest {
    data class ById(val id: Long, val initialPage: Int? = null) : LoadRequest()
    data class ByUri(
        val uri: String,
        val initialPage: Int? = null,
        val displayName: String? = null,
        val mimeType: String? = null
    ) : LoadRequest()
}

data class EffectiveSettings(
    val readingMode: ReadingMode = ReadingMode.CONTINUOUS,
    val colorMode: ColorMode = ColorMode.DARK,
    val zoom: Float = 1.0f,
    val lastReadPage: Int = 0,
    val colorOverride: ColorMode? = null,
    val readingOverride: ReadingMode? = null,
    val keepScreenOn: Boolean = false,
    val toolbarDelaySeconds: Int = 5
)

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModel(
    private val repository: LibraryRepository,
    private val appSettings: AppSettings,
    private val request: LoadRequest
) : ViewModel() {

    private val _document = MutableStateFlow<PdfDocument?>(null)
    val document: StateFlow<PdfDocument?> = _document.asStateFlow()

    private val documentFlow: Flow<PdfDocument> = _document.filterNotNull()

    private val _fileCache = MutableStateFlow<File?>(null)
    val fileCache: StateFlow<File?> = _fileCache.asStateFlow()

    private val _powerPointRenderer = MutableStateFlow<PptxDocumentRenderer?>(null)
    val powerPointRenderer: StateFlow<PptxDocumentRenderer?> = _powerPointRenderer.asStateFlow()

    private val _documentType = MutableStateFlow(com.linkecosystem.linkviewer.data.model.DocumentType.PDF)
    val documentType: StateFlow<com.linkecosystem.linkviewer.data.model.DocumentType> = _documentType.asStateFlow()

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private var latestSettings = FileSettings(documentId = 0)
    private var saveJob: Job? = null

    private val fileSettingsFlow: Flow<FileSettings> = documentFlow.flatMapLatest { doc ->
        repository.observeFileSettings(doc.id).map { it ?: FileSettings(doc.id) }
    }

    val bookmarks: StateFlow<List<Bookmark>> = documentFlow.flatMapLatest { doc ->
        repository.observeBookmarksForDocument(doc.id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val annotations: StateFlow<List<com.linkecosystem.linkviewer.data.model.PdfAnnotation>> = documentFlow.flatMapLatest { doc ->
        repository.observeAnnotationsForDocument(doc.id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val effectiveSettings: StateFlow<EffectiveSettings> = combine(
        appSettings.settings,
        fileSettingsFlow
    ) { global, file ->
        latestSettings = file
        EffectiveSettings(
            readingMode = file.readingModeOverride?.let { ReadingMode.from(it) } ?: global.scrollMode,
            colorMode = file.colorModeOverride?.let { ColorMode.from(it) } ?: global.theme,
            zoom = file.zoomLevel ?: global.defaultZoom,
            lastReadPage = file.lastReadPage,
            colorOverride = file.colorModeOverride?.let { ColorMode.from(it) },
            readingOverride = file.readingModeOverride?.let { ReadingMode.from(it) },
            keepScreenOn = global.keepScreenOn,
            toolbarDelaySeconds = global.toolbarDelaySeconds
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), EffectiveSettings())

    private var textIndex: PdfTextIndex? = null

    private val _outline = MutableStateFlow<List<com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry>>(emptyList())
    val outline: StateFlow<List<com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry>> = _outline.asStateFlow()


    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        try {
            val requestMime = (request as? LoadRequest.ByUri)?.mimeType
            val (doc, initialPage) = when (request) {
                is LoadRequest.ById -> repository.getDocument(request.id) to request.initialPage
                is LoadRequest.ByUri -> {
                    val uri = Uri.parse(request.uri)
                    val resolvedMime = request.mimeType
                        ?: runCatching { repository.context.contentResolver.getType(uri) }.getOrNull()
                    val resolvedName = request.displayName?.takeIf { it.isNotBlank() }
                        ?: FileUtils.queryDisplayName(repository.context, uri)
                    val id = repository.importExternalPdf(
                        uri = uri,
                        filename = resolvedName,
                        size = FileUtils.querySize(repository.context, uri),
                        mimeType = resolvedMime
                    )
                    repository.getDocument(id) to request.initialPage
                }
            }
            if (doc == null) {
                _loadError.value = repository.context.getString(com.linkecosystem.linkviewer.R.string.reader_open_failed)
                return
            }

            repository.markOpened(doc.id)
            repository.ensureFileSettings(doc.id)

            val cache = FileUtils.copyToCache(
                repository.context,
                Uri.parse(doc.uri),
                doc.id.toString(),
                doc.filename,
                requestMime
            )
            _document.value = doc           // set document first so the guard in updateFileSettings works
            if (cache == null) {
                _loadError.value = repository.context.getString(com.linkecosystem.linkviewer.R.string.reader_open_failed)
                return
            }

            val detectedType = FileUtils.detectTypeFromFile(cache)
                ?: com.linkecosystem.linkviewer.data.model.DocumentType.fromFilenameOrUri(doc.filename, requestMime)
            _documentType.value = detectedType

            if (detectedType.isPowerPoint) {
                val pptRenderer = PptxDocumentRenderer(repository.context, cache)
                pptRenderer.initialize()
                if (pptRenderer.isEncrypted) {
                    pptRenderer.close()
                    _loadError.value = repository.context.getString(com.linkecosystem.linkviewer.R.string.ppt_encrypted_error)
                    return
                }
                if (pptRenderer.pageCount <= 0) {
                    pptRenderer.close()
                    _loadError.value = repository.context.getString(com.linkecosystem.linkviewer.R.string.cant_open_presentation)
                    return
                }
                repository.setPageCount(doc.id, pptRenderer.pageCount)
                _outline.value = (0 until pptRenderer.pageCount).map { idx ->
                    com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry(
                        title = pptRenderer.getPageTitle(idx),
                        page = idx,
                        level = 0
                    )
                }
                _fileCache.value = cache
                _powerPointRenderer.value = pptRenderer
            } else {
                _fileCache.value = cache
                textIndex = PdfTextIndex(cache)
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val settings = repository.getFileSettings(doc.id)
                        val outlineStr = settings?.outlineCache
                        if (!outlineStr.isNullOrEmpty()) {
                            _outline.value = com.linkecosystem.linkviewer.utils.PdfContentsExtractor.deserialize(outlineStr)
                        } else {
                            val extracted = com.linkecosystem.linkviewer.utils.PdfContentsExtractor.extract(cache)
                            _outline.value = extracted
                            if (extracted.isNotEmpty()) {
                                val serialized = com.linkecosystem.linkviewer.utils.PdfContentsExtractor.serialize(extracted)
                                updateFileSettings { it.copy(outlineCache = serialized) }
                            }
                        }
                    } catch (t: Throwable) {
                        com.linkecosystem.linkviewer.utils.AppLogger.e("Outline extraction failed", t)
                    }
                }
            }
        } catch (t: Throwable) {
            com.linkecosystem.linkviewer.utils.AppLogger.e("ReaderViewModel.load() failed", t)
            _loadError.value = repository.context.getString(com.linkecosystem.linkviewer.R.string.reader_open_failed)
        }
    }

    // ------------------------------------------------------------------ settings

    fun updateFileSettings(transform: (FileSettings) -> FileSettings) {
        // Guard: if the document hasn't loaded yet (id is 0) or no document is set,
        // don't attempt a database write — it will violate the foreign key constraint.
        if (_document.value == null || latestSettings.documentId <= 0L) return
        val updated = transform(latestSettings)
        latestSettings = updated
        viewModelScope.launch { repository.saveFileSettings(updated) }
    }

    fun setLastReadPage(page: Int) {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(400)
            updateFileSettings { it.copy(lastReadPage = page) }
        }
    }

    fun setPageCount(pageCount: Int) {
        _document.value?.let { doc ->
            if (doc.pageCount != pageCount) {
                viewModelScope.launch { repository.setPageCount(doc.id, pageCount) }
            }
        }
    }

    fun setReadingMode(mode: ReadingMode?) =
        updateFileSettings { it.copy(readingModeOverride = mode?.value) }

    fun setColorMode(mode: ColorMode?) =
        updateFileSettings { it.copy(colorModeOverride = mode?.value) }

    fun setZoom(zoom: Float) =
        updateFileSettings { it.copy(zoomLevel = zoom) }

    fun resetToGlobalDefaults() {
        val id = _document.value?.id ?: return
        viewModelScope.launch {
            repository.resetFileSettingsOverrides(id)
        }
    }

    // ------------------------------------------------------------------ bookmarks

    suspend fun isBookmarked(page: Int): Boolean {
        val id = _document.value?.id ?: return false
        return repository.isBookmarked(id, page)
    }

    suspend fun addBookmark(page: Int, label: String? = null): Boolean {
        val id = _document.value?.id ?: return false
        return repository.addBookmark(id, page, label)
    }

    fun removeBookmarkByPage(page: Int) {
        val id = _document.value?.id ?: return
        viewModelScope.launch { repository.removeBookmarkByPage(id, page) }
    }

    // ------------------------------------------------------------------ search

    suspend fun search(query: String): List<PdfTextIndex.Match> {
        val ppt = _powerPointRenderer.value
        if (ppt != null) {
            return ppt.search(query).map { m ->
                val text = if (m.title.isNotBlank() && m.snippet != m.title) "${m.title}: ${m.snippet}" else m.snippet
                PdfTextIndex.Match(page = m.pageIndex, snippet = text, matchCount = 1)
            }
        }
        return textIndex?.search(query) ?: emptyList()
    }

    fun getSpeakerNotes(page: Int): String =
        _powerPointRenderer.value?.getSpeakerNotes(page).orEmpty()

    fun addAnnotation(page: Int, type: String, color: Int, rectsJson: String) {
        val id = _document.value?.id ?: return
        viewModelScope.launch {
            val anno = com.linkecosystem.linkviewer.data.model.PdfAnnotation(
                documentId = id,
                pageNumber = page,
                type = type,
                color = color,
                rectsJson = rectsJson
            )
            repository.addAnnotation(anno)
        }
    }

    fun removeAnnotation(id: Long) {
        viewModelScope.launch {
            repository.removeAnnotation(id)
        }
    }

    fun updateAnnotation(anno: com.linkecosystem.linkviewer.data.model.PdfAnnotation) {
        viewModelScope.launch {
            repository.updateAnnotation(anno)
        }
    }
        
    fun getContents(): List<com.linkecosystem.linkviewer.utils.PdfContentsExtractor.OutlineEntry> {
        return _outline.value
    }

    fun repository(): LibraryRepository = repository

    override fun onCleared() {
        runCatching { _powerPointRenderer.value?.close() }
        super.onCleared()
    }

    companion object {
        fun factory(request: LoadRequest): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app =
                    this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as LinkViewerApp
                ReaderViewModel(app.repository, app.appSettings, request)
            }
        }
    }
}
