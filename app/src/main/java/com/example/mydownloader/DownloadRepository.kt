package com.example.mydownloader

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

object DownloadRepository {

    private const val PREFS_NAME = "my_downloader_repo"
    private const val KEY_QUEUE = "queue_items_json"
    private const val KEY_HISTORY = "history_items_json"

    private val gson = Gson()
    private val lock = Any()
    private lateinit var appContext: Context
    private var initialized = false
    private var lastProgressPersistAt = 0L

    private val _queueFlow = MutableStateFlow<List<DownloadItem>>(emptyList())
    val queueFlow: StateFlow<List<DownloadItem>> = _queueFlow.asStateFlow()

    private val _historyFlow = MutableStateFlow<List<DownloadItem>>(emptyList())
    val historyFlow: StateFlow<List<DownloadItem>> = _historyFlow.asStateFlow()

    private val _activeCountFlow = MutableStateFlow(0)
    val activeCountFlow: StateFlow<Int> = _activeCountFlow.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val listType = object : TypeToken<List<DownloadItem>>() {}.type

            val savedQueue: List<DownloadItem> = runCatching {
                val json = prefs.getString(KEY_QUEUE, null)
                if (json.isNullOrBlank()) emptyList() else gson.fromJson<List<DownloadItem>>(json, listType) ?: emptyList()
            }.getOrDefault(emptyList())

            // Any item left in DOWNLOADING across a process death becomes PAUSED so user can resume cleanly
            val normalizedQueue = savedQueue.map { item ->
                if (item.status == DownloadStatus.DOWNLOADING) {
                    item.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                } else {
                    item
                }
            }

            val savedHistory: List<DownloadItem> = runCatching {
                val json = prefs.getString(KEY_HISTORY, null)
                if (json.isNullOrBlank()) emptyList() else gson.fromJson<List<DownloadItem>>(json, listType) ?: emptyList()
            }.getOrDefault(emptyList())

            _queueFlow.value = normalizedQueue
            _historyFlow.value = savedHistory.sortedByDescending { it.completedAt }
            updateActiveCountLocked(normalizedQueue)
            initialized = true
        }
    }

    fun enqueue(
        url: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long = -1L,
        referer: String? = null,
        userAgent: String? = null,
        cookie: String? = null,
        isHls: Boolean = false,
        pairedAudioUrl: String? = null,
        extractAudioFromVideo: Boolean = false,
        convertToMp3: Boolean = false,
        mp3Bitrate: Int = 128
    ): DownloadItem {
        synchronized(lock) {
            val id = UUID.randomUUID().toString()
            val cleanName = FormatUtils.sanitizeFileName(fileName)
            val resolvedMime = FormatUtils.guessMimeType(cleanName, mimeType)
            val tempFile = StorageHelper.getTempFile(appContext, id)

            val item = DownloadItem(
                id = id,
                url = url,
                fileName = cleanName,
                mimeType = resolvedMime,
                totalBytes = totalBytes,
                downloadedBytes = 0L,
                speedBytesPerSec = 0L,
                status = DownloadStatus.QUEUED,
                category = FormatUtils.inferCategory(cleanName, resolvedMime),
                localTempPath = tempFile.absolutePath,
                savedDisplayPath = StorageHelper.getSaveLocationLabel(appContext),
                referer = referer,
                userAgent = userAgent ?: FormatUtils.MOBILE_USER_AGENT,
                cookie = cookie,
                isHls = isHls,
                pairedAudioUrl = pairedAudioUrl,
                extractAudioFromVideo = extractAudioFromVideo,
                convertToMp3 = convertToMp3,
                mp3Bitrate = mp3Bitrate
            )

            val updated = _queueFlow.value + item
            _queueFlow.value = updated
            updateActiveCountLocked(updated)
            persistQueueLocked(updated)
            return item
        }
    }

    fun getQueueItem(id: String): DownloadItem? {
        return _queueFlow.value.firstOrNull { it.id == id }
    }

    fun getQueueSnapshot(): List<DownloadItem> = _queueFlow.value

    fun updateStatus(
        id: String,
        status: DownloadStatus,
        errorMessage: String? = null,
        speedBytesPerSec: Long = 0L
    ) {
        synchronized(lock) {
            val updated = _queueFlow.value.map { item ->
                if (item.id == id) {
                    item.copy(
                        status = status,
                        errorMessage = errorMessage,
                        speedBytesPerSec = speedBytesPerSec,
                        statusDetail = if (status == DownloadStatus.DOWNLOADING) item.statusDetail else null
                    )
                } else {
                    item
                }
            }
            _queueFlow.value = updated
            updateActiveCountLocked(updated)
            persistQueueLocked(updated)
        }
    }

    fun updateMetadataAndProgress(
        id: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speedBytesPerSec: Long,
        fileName: String? = null,
        mimeType: String? = null,
        statusDetail: String? = null
    ) {
        synchronized(lock) {
            val updated = _queueFlow.value.map { item ->
                if (item.id == id) {
                    val newName = if (!fileName.isNullOrBlank()) FormatUtils.sanitizeFileName(fileName) else item.fileName
                    val newMime = if (!mimeType.isNullOrBlank()) FormatUtils.guessMimeType(newName, mimeType) else item.mimeType
                    item.copy(
                        fileName = newName,
                        mimeType = newMime,
                        category = FormatUtils.inferCategory(newName, newMime),
                        downloadedBytes = downloadedBytes,
                        totalBytes = if (totalBytes > 0) totalBytes else item.totalBytes,
                        speedBytesPerSec = speedBytesPerSec,
                        status = DownloadStatus.DOWNLOADING,
                        errorMessage = null,
                        statusDetail = statusDetail
                    )
                } else {
                    item
                }
            }
            _queueFlow.value = updated
            val now = System.currentTimeMillis()
            if (now - lastProgressPersistAt >= 2000L) {
                lastProgressPersistAt = now
                persistQueueLocked(updated)
            }
        }
    }

    fun markCompleted(
        id: String,
        finalFileName: String,
        finalSizeBytes: Long,
        savedUriString: String,
        savedDisplayPath: String
    ) {
        synchronized(lock) {
            val existing = _queueFlow.value.firstOrNull { it.id == id } ?: return
            val completedItem = existing.copy(
                fileName = finalFileName,
                totalBytes = finalSizeBytes,
                downloadedBytes = finalSizeBytes,
                speedBytesPerSec = 0L,
                status = DownloadStatus.COMPLETED,
                category = FormatUtils.inferCategory(finalFileName, existing.mimeType),
                savedUriString = savedUriString,
                savedDisplayPath = savedDisplayPath,
                completedAt = System.currentTimeMillis(),
                errorMessage = null,
                statusDetail = null
            )

            val updatedQueue = _queueFlow.value.filterNot { it.id == id }
            val updatedHistory = listOf(completedItem) + _historyFlow.value

            _queueFlow.value = updatedQueue
            _historyFlow.value = updatedHistory
            updateActiveCountLocked(updatedQueue)
            persistQueueLocked(updatedQueue)
            persistHistoryLocked(updatedHistory)
        }
    }

    fun removeFromQueue(id: String) {
        synchronized(lock) {
            val item = _queueFlow.value.firstOrNull { it.id == id }
            if (item != null) {
                StorageHelper.deleteTempFile(item.localTempPath)
            }
            val updated = _queueFlow.value.filterNot { it.id == id }
            _queueFlow.value = updated
            updateActiveCountLocked(updated)
            persistQueueLocked(updated)
        }
    }

    fun removeFromHistory(id: String, deleteUnderlyingFile: Boolean = true) {
        synchronized(lock) {
            val item = _historyFlow.value.firstOrNull { it.id == id }
            if (item != null && deleteUnderlyingFile) {
                StorageHelper.deleteSavedFile(appContext, item.savedUriString)
            }
            val updated = _historyFlow.value.filterNot { it.id == id }
            _historyFlow.value = updated
            persistHistoryLocked(updated)
        }
    }

    private fun updateActiveCountLocked(queue: List<DownloadItem>) {
        val count = queue.count {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.PAUSED
        }
        _activeCountFlow.value = count
    }

    private fun persistQueueLocked(queue: List<DownloadItem>) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_QUEUE, gson.toJson(queue)).apply()
    }

    private fun persistHistoryLocked(history: List<DownloadItem>) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_HISTORY, gson.toJson(history)).apply()
    }
}
