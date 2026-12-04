package com.paperlight.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.paperlight.reader.data.BookEntity
import com.paperlight.reader.data.BookRepository
import com.paperlight.reader.data.DiscoverySourceEntity
import com.paperlight.reader.data.BackupProgress
import com.paperlight.reader.data.BackupProgressStage
import com.paperlight.reader.data.pdf.PdfConversionRecoveryWorker
import com.paperlight.reader.data.pdf.PdfPositionedOptions
import com.paperlight.reader.data.pdf.PdfPositionedOverride
import com.paperlight.reader.data.pdf.PdfPositionedPreview
import com.paperlight.reader.data.pdf.PdfThumbnailSession
import com.paperlight.reader.data.pdf.PdfReflowEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import com.paperlight.reader.data.PdfEpubMode
import com.paperlight.reader.data.PdfConversionJobEntity
import com.paperlight.reader.data.WebNovelJobEntity
import com.paperlight.reader.data.WebNovelJobState
import java.io.File
import com.paperlight.reader.webnovel.WebNovelScrapeOptions
import com.paperlight.reader.webnovel.WebNovelExportService
import com.paperlight.reader.webnovel.WebNovelChapterManifestCodec
import com.paperlight.reader.webnovel.WebNovelRecoveryWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class LibraryViewModel(private val repository: BookRepository, private val context: Context) : ViewModel() {
    val books = repository.books.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList()
    )
    val libraries = repository.libraries.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList()
    )
    val webNovelJobs = repository.webNovelJobs.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList()
    )
    val pdfConversionJobs = repository.pdfConversionJobs.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList()
    )
    val discoverySources = repository.discoverySources.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList()
    )

    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()

    private val _libraryBusy = MutableStateFlow(true)
    val libraryBusy = _libraryBusy.asStateFlow()
    private val _backupRecoveryBlocked = MutableStateFlow(true)
    val backupRecoveryBlocked = _backupRecoveryBlocked.asStateFlow()
    private val _backupProgress = MutableStateFlow<BackupProgress?>(null)
    val backupProgress = _backupProgress.asStateFlow()
    private var backupJob: Job? = null

    init {
        viewModelScope.launch {
            WebNovelExportService.downloadResult.collect { message ->
                if (message != null && WebNovelExportService.consumeResult(message)) {
                    _message.value = message
                }
            }
        }
        viewModelScope.launch {
            try {
                repository.recoverInterruptedBackupRestore()
                repository.ensureDefaultLibrary()
                repository.reconcileWebNovelJobs(WebNovelExportService.isServiceActive())
                WebNovelRecoveryWorker.scheduleAutomaticJobs(context, repository)
                repository.reconcilePdfConversionJobs()
                PdfConversionRecoveryWorker.scheduleAutomaticJobs(context.applicationContext, repository)
                repository.refreshMetadata()
                _backupRecoveryBlocked.value = false
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _backupRecoveryBlocked.value = true
                _message.value = failure.message ?: "Could not initialize the library."
            } finally {
                _libraryBusy.value = false
            }
        }
    }

    fun clearMessage(shown: String) {
        _message.compareAndSet(shown, null)
    }

    fun saveDiscoverySource(source: DiscoverySourceEntity, onComplete: (Boolean) -> Unit = {}) {
        if (!recoveryAllowsLibraryAction()) { onComplete(false); return }
        viewModelScope.launch {
            try {
                repository.saveDiscoverySource(source)
                _message.value = "Saved ${source.name}."
                onComplete(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not save this source."
                onComplete(false)
            }
        }
    }

    fun saveDiscoveryScrapeOptions(
        id: String,
        expectedBaseUrl: String,
        pageUrl: String,
        options: WebNovelScrapeOptions,
        onComplete: (Boolean) -> Unit = {},
    ) {
        if (!recoveryAllowsLibraryAction()) { onComplete(false); return }
        viewModelScope.launch {
            try {
                repository.updateDiscoveryScrapeOptions(id, expectedBaseUrl, pageUrl, options)
                _message.value = "Saved scraper settings for this website."
                onComplete(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not save scraper settings for this website."
                onComplete(false)
            }
        }
    }

    fun setDiscoverySourceEnabled(id: String, enabled: Boolean, onComplete: (Boolean) -> Unit = {}) {
        if (!recoveryAllowsLibraryAction()) { onComplete(false); return }
        viewModelScope.launch {
            try {
                onComplete(repository.setDiscoverySourceEnabled(id, enabled))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not update this source."
                onComplete(false)
            }
        }
    }

    fun deleteDiscoverySource(id: String, onComplete: (Boolean) -> Unit = {}) {
        if (!recoveryAllowsLibraryAction()) { onComplete(false); return }
        viewModelScope.launch {
            try {
                val deleted = repository.deleteDiscoverySource(id)
                if (!deleted) _message.value = "This source was already removed."
                onComplete(deleted)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not remove this source."
                onComplete(false)
            }
        }
    }

    fun cacheDiscoverySourceResults(source: DiscoverySourceEntity, key: String, json: String,
        onComplete: (Boolean) -> Unit = {}) {
        if (!recoveryAllowsLibraryAction()) { onComplete(false); return }
        viewModelScope.launch {
            try {
                onComplete(repository.cacheDiscoverySourceResults(source, key, json))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not cache search results."
                onComplete(false)
            }
        }
    }

    private fun recoveryAllowsLibraryAction(): Boolean {
        if (_backupRecoveryBlocked.value) {
            _message.value = "Finish backup recovery before using the library."
            return false
        }
        return true
    }

    fun retryBackupRecovery() {
        if (!_backupRecoveryBlocked.value || _libraryBusy.value) return
        _libraryBusy.value = true
        viewModelScope.launch {
            try {
                repository.recoverInterruptedBackupRestore()
                repository.ensureDefaultLibrary()
                _backupRecoveryBlocked.value = false
                _message.value = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Backup recovery could not finish."
            } finally {
                _libraryBusy.value = false
            }
        }
    }

    fun importBooks(uris: List<Uri>, libraryId: String) {
        if (uris.isEmpty() || !recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            var imported = 0
            var lastFileName = ""
            var firstError: String? = null
            for (uri in uris) {
                repository.import(uri, libraryId).fold(
                    onSuccess = { imported++; lastFileName = it.fileName },
                    onFailure = {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        if (firstError == null) firstError = it.message ?: "Import failed"
                    },
                )
            }
            val failed = uris.size - imported
            _message.value = when {
                imported == 0 -> firstError ?: "Import failed"
                failed > 0 -> "Imported $imported of ${uris.size} books. $firstError"
                imported == 1 -> "Imported $lastFileName"
                else -> "Imported $imported books"
            }
        }
    }

    fun importDownloadedEpub(file: File, title: String, author: String, libraryId: String) {
        if (!recoveryAllowsLibraryAction()) {
            file.delete()
            return
        }
        viewModelScope.launch {
            try {
                repository.importGeneratedEpub(file, title, author, libraryId).fold(
                    onSuccess = { _message.value = "Imported ${it.fileName}" },
                    onFailure = { _message.value = it.message ?: "Could not import the downloaded EPUB." },
                )
            } finally {
                file.delete()
            }
        }
    }

    fun updateProgress(bookId: String, progress: Float) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch { repository.updateProgress(bookId, progress) }
    }

    fun exportBook(bookId: String, destination: Uri) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            try {
                _message.value = "Exported ${repository.exportBook(bookId, destination)}."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not export this book."
            }
        }
    }

    fun remove(book: BookEntity) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch { repository.remove(book) }
    }

    fun removeBooks(ids: List<String>) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            runCatching { repository.removeBooks(ids) }
                .onFailure { _message.value = it.message ?: "Could not remove the selected books." }
        }
    }

    fun moveBooks(ids: List<String>, libraryId: String, onComplete: (Boolean) -> Unit) {
        if (!recoveryAllowsLibraryAction()) {
            onComplete(false)
            return
        }
        if (_libraryBusy.value) return
        _libraryBusy.value = true
        viewModelScope.launch {
            try {
                repository.moveBooks(ids, libraryId)
                _message.value = "Moved ${ids.size} book${if (ids.size == 1) "" else "s"}."
                onComplete(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not move the selected books."
                onComplete(false)
            } finally { _libraryBusy.value = false }
        }
    }

    fun saveLibrary(id: String?, name: String, onComplete: (String?, String?) -> Unit) {
        if (!recoveryAllowsLibraryAction()) {
            onComplete(null, "Finish backup recovery before using the library.")
            return
        }
        if (_libraryBusy.value) return
        _libraryBusy.value = true
        viewModelScope.launch {
            try {
                repository.saveLibrary(id, name).fold(
                    onSuccess = { onComplete(it.id, null) },
                    onFailure = { onComplete(null, it.message ?: "Could not save this library.") }
                )
            } finally { _libraryBusy.value = false }
        }
    }

    fun deleteLibrary(id: String, onComplete: (Boolean) -> Unit) {
        if (!recoveryAllowsLibraryAction()) {
            onComplete(false)
            return
        }
        if (_libraryBusy.value) return
        _libraryBusy.value = true
        viewModelScope.launch {
            try {
                repository.deleteLibrary(id)
                onComplete(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not delete this library."
                onComplete(false)
            } finally { _libraryBusy.value = false }
        }
    }

    fun backup(
        uri: Uri,
        restore: Boolean,
        includeApiKey: Boolean = false,
        password: String? = null,
        replaceExistingSettings: Boolean = false,
        replaceExistingGroqKey: Boolean = false,
    ) {
        if (!recoveryAllowsLibraryAction()) return
        if (_libraryBusy.value) return
        _libraryBusy.value = true
        _backupProgress.value = BackupProgress(if (restore) BackupProgressStage.Decrypting else BackupProgressStage.Preparing)
        backupJob = viewModelScope.launch {
            try {
                if (restore) {
                    val count = repository.restoreBackup(uri, password, replaceExistingSettings, replaceExistingGroqKey) {
                        _backupProgress.value = it
                    }
                    _message.value = "Backup restore complete; added $count book${if (count == 1) "" else "s"}."
                } else {
                    repository.exportBackup(uri, includeApiKey, password) { _backupProgress.value = it }
                    _message.value = "Backup saved."
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                val recoveryPending = restore && repository.backupRestorePending()
                if (recoveryPending) _backupRecoveryBlocked.value = true
                _message.value = if (recoveryPending) "Restore canceled; library recovery is required before further changes." else "Backup operation canceled."
                throw cancelled
            } catch (failure: Exception) {
                if (restore && repository.backupRestorePending()) _backupRecoveryBlocked.value = true
                _message.value = failure.message ?: "Backup operation failed."
            } finally {
                _backupProgress.value = null
                _libraryBusy.value = false
                backupJob = null
            }
        }
    }

    fun cancelBackup() {
        backupJob?.cancel()
    }

    val downloadProgress = WebNovelExportService.downloadProgress

    fun cancelDownload() {
        try {
            WebNovelExportService.cancel(context)
        } catch (failure: Exception) {
            _message.value = failure.message ?: "Could not cancel the export."
        }
    }

    fun pauseWebNovelJob(id: String) {
        viewModelScope.launch {
            try {
                val job = repository.requestPauseWebNovelJob(id)
                WebNovelRecoveryWorker.cancel(context, id)
                if (job?.status == WebNovelJobState.PAUSE_REQUESTED && job.runnerType != "WORKER") WebNovelExportService.pause(context, id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not pause this conversion."
            }
        }
    }

    fun cancelWebNovelJob(id: String) {
        viewModelScope.launch {
            try {
                val job = repository.requestCancelWebNovelJob(id)
                WebNovelRecoveryWorker.cancel(context, id)
                if (job?.status == WebNovelJobState.CANCEL_REQUESTED && job.runnerType != "WORKER") WebNovelExportService.cancel(context, id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not cancel this conversion."
            }
        }
    }

    fun resumeWebNovelJob(id: String) {
        viewModelScope.launch {
            try {
                val current = repository.webNovelJobById(id)
                if (current?.status == WebNovelJobState.WAITING_RATE_LIMIT) {
                    val until = current.waitUntil ?: 0L
                    _message.value = when {
                        current.runnerToken != null -> "This conversion is still waiting in the foreground service."
                        until > System.currentTimeMillis() -> "Retry after ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(until))}."
                        else -> null
                    }
                    if (current.runnerToken != null || until > System.currentTimeMillis()) return@launch
                }
                val job = repository.resumeWebNovelJob(id)
                if (job == null) _message.value = "This conversion is not ready to resume yet."
                else WebNovelExportService.start(context, job.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not resume this conversion."
            }
        }
    }

    fun resetInvalidWebNovelChapterManifest(id: String) {
        viewModelScope.launch {
            try {
                val job = repository.resetInvalidWebNovelChapterManifest(id)
                if (job == null) _message.value = "This conversion no longer exists."
                else WebNovelExportService.start(context, job.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not reset the saved chapter list."
            }
        }
    }

    fun hasInvalidSavedChapterManifest(job: WebNovelJobEntity): Boolean =
        job.status == WebNovelJobState.FAILED &&
            job.error?.startsWith(WebNovelChapterManifestCodec.INVALID_MANIFEST_ERROR_PREFIX) == true

    fun canResumeWebNovelJob(job: WebNovelJobEntity): Boolean =
        job.status in setOf(WebNovelJobState.QUEUED, WebNovelJobState.PAUSED, WebNovelJobState.INTERRUPTED, WebNovelJobState.FAILED) ||
            job.status == WebNovelJobState.WAITING_RATE_LIMIT

    private val pdfPreviewMutex = Mutex()
    private val pdfPreviewGuard = Any()
    private var pdfPreviewDirectory: File? = null
    private var pdfPreviewSource: String? = null
    private val pdfPreviewImages = mutableSetOf<File>()
    private var pdfPreviewGeneration = 0
    private var pdfThumbnailSession: PdfThumbnailSession? = null
    private var pdfThumbnailSessionKey: Triple<String, String, Int>? = null
    private val pdfThumbnails = object : LruCache<Pair<Int, String>, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Pair<Int, String>, value: Bitmap): Int = value.byteCount
    }

    // Called with pdfPreviewMutex held so snapshot creation and cleanup cannot overlap.
    private suspend fun positionedPdfSnapshot(source: Uri?, bookId: String?, generation: Int): File {
        val key = bookId?.let { "book:$it" } ?: "uri:$source"
        val dir = synchronized(pdfPreviewGuard) {
            if (generation != pdfPreviewGeneration) throw kotlinx.coroutines.CancellationException("Preview closed")
            if (pdfPreviewSource != key) {
                pdfThumbnailSession?.close()
                pdfThumbnailSession = null
                pdfThumbnailSessionKey = null
                pdfPreviewDirectory?.deleteRecursively()
                pdfThumbnails.evictAll()
                pdfPreviewDirectory = File(context.cacheDir, "pdf-preview-${UUID.randomUUID()}").apply { mkdirs() }
                pdfPreviewSource = key
            }
            requireNotNull(pdfPreviewDirectory)
        }
        return File(dir, "source.pdf").also { snapshot ->
            if (!snapshot.isFile) repository.copyPdfPreviewSnapshot(source, bookId, snapshot)
        }
    }

    suspend fun loadPositionedPdfThumbnail(source: Uri?, bookId: String?, pageNumber: Int, password: String): Bitmap = withContext(Dispatchers.IO) {
        val generation = synchronized(pdfPreviewGuard) { pdfPreviewGeneration }
        pdfPreviewMutex.withLock {
            val snapshot = positionedPdfSnapshot(source, bookId, generation)
            val cacheKey = pageNumber to password
            synchronized(pdfPreviewGuard) {
                if (generation != pdfPreviewGeneration) throw kotlinx.coroutines.CancellationException("Preview closed")
                pdfThumbnails.get(cacheKey)
            }?.let { return@withLock it }
            val sessionKey = Triple(snapshot.absolutePath, password, generation)
            if (pdfThumbnailSessionKey != sessionKey) {
                pdfThumbnailSession?.close()
                pdfThumbnailSession = PdfThumbnailSession(context.applicationContext, snapshot, password)
                pdfThumbnailSessionKey = sessionKey
            }
            val bitmap = requireNotNull(pdfThumbnailSession).render(pageNumber)
            try { currentCoroutineContext().ensureActive() } catch (failure: Throwable) { bitmap.recycle(); throw failure }
            synchronized(pdfPreviewGuard) {
                if (generation != pdfPreviewGeneration) {
                    bitmap.recycle()
                    throw kotlinx.coroutines.CancellationException("Preview closed")
                }
                pdfThumbnails.put(cacheKey, bitmap)
            }
            bitmap
        }
    }

    suspend fun previewPositionedPdf(source: Uri?, bookId: String?, pageNumber: Int, password: String, override: PdfPositionedOverride): PdfPositionedPreview {
        val generation = synchronized(pdfPreviewGuard) { pdfPreviewGeneration }
        return pdfPreviewMutex.withLock {
            val snapshot = positionedPdfSnapshot(source, bookId, generation)
            val preview = PdfReflowEngine(context.applicationContext).preview(snapshot, pageNumber, password, override)
            synchronized(pdfPreviewGuard) {
                if (generation != pdfPreviewGeneration) {
                    preview.imageFile.delete()
                    throw kotlinx.coroutines.CancellationException("Preview closed")
                }
                pdfPreviewImages.forEach(File::delete)
                pdfPreviewImages.clear()
                pdfPreviewImages.add(preview.imageFile)
            }
            preview
        }
    }

    fun clearPositionedPdfPreview() {
        val old = synchronized(pdfPreviewGuard) {
            pdfPreviewGeneration++
            val directory = pdfPreviewDirectory
            pdfPreviewDirectory = null
            pdfPreviewSource = null
            pdfThumbnails.evictAll()
            pdfPreviewImages.forEach(File::delete)
            pdfPreviewImages.clear()
            directory
        }
        CoroutineScope(Dispatchers.IO).launch {
            pdfPreviewMutex.withLock {
                if (pdfThumbnailSessionKey?.third != synchronized(pdfPreviewGuard) { pdfPreviewGeneration }) {
                    pdfThumbnailSession?.close()
                    pdfThumbnailSession = null
                    pdfThumbnailSessionKey = null
                }
                old?.deleteRecursively()
            }
        }
    }

    override fun onCleared() {
        clearPositionedPdfPreview()
        super.onCleared()
    }

    fun enqueuePdfConversion(source: Uri, displayName: String, mode: PdfEpubMode, libraryId: String, password: String = "", options: PdfPositionedOptions = PdfPositionedOptions()) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            try {
                val job = repository.enqueuePdfConversion(
                    sourceUri = source,
                    displayName = displayName,
                    libraryId = libraryId,
                    mode = mode,
                    password = password,
                    options = options,
                )
                _message.value = "Queued ${job.sourceName} for PDF conversion."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not queue this PDF conversion."
            }
        }
    }

    fun enqueueLibraryPdfConversion(bookId: String, mode: PdfEpubMode, password: String = "", options: PdfPositionedOptions = PdfPositionedOptions()) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            try {
                val job = repository.enqueueLibraryPdfConversion(bookId, mode, password, options)
                _message.value = "Queued ${job.sourceName} for PDF conversion."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not queue this PDF conversion."
            }
        }
    }

    fun resumePdfConversionJob(id: String) = runPdfConversionJobAction("Could not resume this PDF conversion.") {
        repository.resumePdfConversionJob(id)
    }

    fun retryPdfConversionJob(id: String, password: String? = null) = runPdfConversionJobAction("Could not retry this PDF conversion.") {
        repository.retryPdfConversionJob(id, password)
    }

    fun pausePdfConversionJob(id: String) = runPdfConversionJobAction("Could not pause this PDF conversion.") {
        repository.pausePdfConversionJob(id)
    }

    fun cancelPdfConversionJob(id: String) = runPdfConversionJobAction("Could not cancel this PDF conversion.") {
        repository.cancelPdfConversionJob(id)
    }

    fun removePdfConversionJob(id: String) {
        viewModelScope.launch {
            try {
                if (!repository.removePdfConversionJob(id)) _message.value = "This PDF conversion was already removed."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not remove this PDF conversion."
            }
        }
    }

    private fun runPdfConversionJobAction(errorMessage: String, action: suspend () -> PdfConversionJobEntity?) {
        viewModelScope.launch {
            try {
                if (action() == null) _message.value = "This PDF conversion no longer exists."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: errorMessage
            }
        }
    }

    fun createEpubFromUrl(
        url: String,
        options: WebNovelScrapeOptions = WebNovelScrapeOptions(),
        libraryId: String = "default"
    ) {
        if (!recoveryAllowsLibraryAction()) return
        viewModelScope.launch {
            try {
                val job = repository.enqueueWebNovelConversion(url, options, libraryId)
                when {
                    job.status == WebNovelJobState.QUEUED || job.status == WebNovelJobState.RUNNING ->
                        WebNovelExportService.start(context, job.id)
                    job.status == WebNovelJobState.COMPLETED -> _message.value = "This website conversion is already in your library."
                    else -> _message.value = "This conversion is ${job.status.lowercase().replace('_', ' ')}. Open Website conversions to resume or cancel it."
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _message.value = failure.message ?: "Could not queue the background export."
            }
        }
    }

    companion object {
        fun factory(repository: BookRepository, context: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return LibraryViewModel(repository, context.applicationContext) as T
                }
            }
    }
}
