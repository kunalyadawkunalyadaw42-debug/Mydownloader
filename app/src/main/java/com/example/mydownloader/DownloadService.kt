package com.example.mydownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DownloadService : Service() {

    companion object {
        const val ACTION_START = "com.example.mydownloader.ACTION_START"
        const val ACTION_PAUSE = "com.example.mydownloader.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.mydownloader.ACTION_RESUME"
        const val ACTION_CANCEL = "com.example.mydownloader.ACTION_CANCEL"
        const val ACTION_SYNC = "com.example.mydownloader.ACTION_SYNC"

        const val EXTRA_ITEM_ID = "extra_item_id"

        private const val CHANNEL_PROGRESS_ID = "download_progress_channel"
        private const val CHANNEL_COMPLETE_ID = "download_complete_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 1001

        private const val MULTI_CHUNK_THRESHOLD_BYTES = 1_572_864L // 1.5 MB
        private const val MULTI_CHUNK_SIZE_BYTES = 524_288L // 512 KB
        private const val MULTI_CHUNK_WORKERS = 4
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private val client = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }
        )
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pauseRequestedIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val cancelRequestedIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val scheduleLock = Any()

    @Volatile
    private var lastNotificationUpdateAt = 0L

    override fun onCreate() {
        super.onCreate()
        DownloadRepository.init(this)
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val itemId = intent?.getStringExtra(EXTRA_ITEM_ID)

        when (action) {
            ACTION_START, ACTION_RESUME -> {
                ensureForegroundStarted()
                if (!itemId.isNullOrBlank()) {
                    pauseRequestedIds.remove(itemId)
                    cancelRequestedIds.remove(itemId)
                    val item = DownloadRepository.getQueueItem(itemId)
                    if (item != null && item.status != DownloadStatus.DOWNLOADING) {
                        DownloadRepository.updateStatus(itemId, DownloadStatus.QUEUED)
                    }
                }
                scheduleDownloads()
            }
            ACTION_PAUSE -> {
                if (!itemId.isNullOrBlank()) {
                    pauseDownload(itemId)
                }
            }
            ACTION_CANCEL -> {
                if (!itemId.isNullOrBlank()) {
                    cancelDownload(itemId)
                }
            }
            ACTION_SYNC -> {
                if (DownloadRepository.getQueueSnapshot().any {
                        it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING
                    }
                ) {
                    ensureForegroundStarted()
                }
                scheduleDownloads()
            }
        }

        return START_NOT_STICKY
    }

    private fun ensureForegroundStarted() {
        val notification = buildProgressNotification(
            title = "Preparing download...",
            contentText = "My Downloader is active",
            progress = 0,
            indeterminate = true,
            primaryItemId = null
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun scheduleDownloads() {
        synchronized(scheduleLock) {
            val maxConcurrent = AppPreferences.getMaxConcurrentDownloads(this)
            val snapshot = DownloadRepository.getQueueSnapshot()

            val queuedItems = snapshot.filter { it.status == DownloadStatus.QUEUED }
            for (item in queuedItems) {
                if (activeJobs.size >= maxConcurrent) break
                if (!activeJobs.containsKey(item.id)) {
                    launchDownloadJob(item.id)
                }
            }

            if (activeJobs.isEmpty() && snapshot.none { it.status == DownloadStatus.QUEUED }) {
                stopForegroundAndSelf()
            } else {
                refreshProgressNotification(force = true)
            }
        }
    }

    private fun launchDownloadJob(itemId: String) {
        val initialItem = DownloadRepository.getQueueItem(itemId) ?: return
        DownloadRepository.updateStatus(itemId, DownloadStatus.DOWNLOADING)

        val job = serviceScope.launch {
            try {
                executeDownload(initialItem)
            } catch (_: CancellationException) {
                when {
                    cancelRequestedIds.remove(itemId) -> {
                        DownloadRepository.removeFromQueue(itemId)
                    }
                    pauseRequestedIds.remove(itemId) -> {
                        DownloadRepository.updateStatus(itemId, DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                    }
                    else -> {
                        DownloadRepository.updateStatus(itemId, DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                    }
                }
            } catch (e: Exception) {
                DownloadRepository.updateStatus(
                    id = itemId,
                    status = DownloadStatus.FAILED,
                    errorMessage = e.message ?: "Download failed",
                    speedBytesPerSec = 0L
                )
            } finally {
                activeJobs.remove(itemId)
                scheduleDownloads()
            }
        }
        activeJobs[itemId] = job
    }

    private suspend fun executeDownload(startItem: DownloadItem) {
        val tempFile = File(startItem.localTempPath.ifBlank {
            StorageHelper.getTempFile(this, startItem.id).absolutePath
        })
        tempFile.parentFile?.mkdirs()

        val isHlsMime = startItem.mimeType.equals("application/vnd.apple.mpegurl", ignoreCase = true) ||
            startItem.mimeType.equals("application/x-mpegurl", ignoreCase = true)
        val isHlsSource = startItem.isHls || isHlsMime || startItem.url.contains(".m3u8", ignoreCase = true)

        if (startItem.convertToMp3) {
            executeMp3ConvertDownload(startItem, tempFile, isHlsSource)
            return
        }

        if (startItem.extractAudioFromVideo) {
            executeExtractAudioDownload(startItem, tempFile, isHlsSource)
            return
        }

        if (!startItem.pairedAudioUrl.isNullOrBlank()) {
            executeMuxedVideoAudioDownload(startItem, tempFile, isHlsSource)
            return
        }

        if (isHlsSource) {
            downloadHlsToFile(startItem.url, startItem, tempFile) { dl, total, speed ->
                DownloadRepository.updateMetadataAndProgress(
                    id = startItem.id,
                    downloadedBytes = dl,
                    totalBytes = total,
                    speedBytesPerSec = speed
                )
                refreshProgressNotification(force = false)
            }
            finalizeAndComplete(startItem, tempFile)
            return
        }

        downloadDirectHttpToFile(
            targetUrl = startItem.url,
            item = startItem,
            destFile = tempFile,
            allowResume = true
        ) { dl, total, speed, resolvedName, resolvedMime ->
            DownloadRepository.updateMetadataAndProgress(
                id = startItem.id,
                downloadedBytes = dl,
                totalBytes = total,
                speedBytesPerSec = speed,
                fileName = resolvedName,
                mimeType = resolvedMime
            )
            refreshProgressNotification(force = false)
        }
        finalizeAndComplete(startItem, tempFile)
    }

    private suspend fun executeMp3ConvertDownload(
        item: DownloadItem,
        outputMp3TempFile: File,
        isHlsSource: Boolean
    ) {
        val sourceCacheFile = File(cacheDir, "${item.id}_mp3_src.tmp")
        var progressDenominator = item.totalBytes.takeIf { it > 0L } ?: 1_000_000L
        try {
            val updateDownloadStage: (Long, Long, Long) -> Unit = { dl, total, speed ->
                val sourceTotal = if (total > 0L) total else dl.coerceAtLeast(progressDenominator)
                if (sourceTotal > progressDenominator) {
                    progressDenominator = sourceTotal
                }
                val fraction = (dl.toDouble() / sourceTotal.toDouble()).coerceIn(0.0, 1.0)
                val scaledDownloaded = (fraction * 0.90 * progressDenominator).toLong()
                DownloadRepository.updateMetadataAndProgress(
                    id = item.id,
                    downloadedBytes = scaledDownloaded,
                    totalBytes = progressDenominator,
                    speedBytesPerSec = speed,
                    statusDetail = null
                )
                refreshProgressNotification(force = false)
            }

            if (isHlsSource) {
                downloadHlsToFile(item.url, item, sourceCacheFile, updateDownloadStage)
            } else {
                downloadDirectHttpToFile(
                    targetUrl = item.url,
                    item = item,
                    destFile = sourceCacheFile,
                    allowResume = false
                ) { dl, total, speed, _, _ ->
                    updateDownloadStage(dl, total, speed)
                }
            }

            if (!currentCoroutineContext().isActive) {
                throw CancellationException("MP3 conversion interrupted")
            }

            DownloadRepository.updateMetadataAndProgress(
                id = item.id,
                downloadedBytes = (progressDenominator * 90L) / 100L,
                totalBytes = progressDenominator,
                speedBytesPerSec = 0L,
                statusDetail = "Converting to MP3..."
            )
            refreshProgressNotification(force = true)

            val shouldKeepConverting: () -> Boolean = {
                !pauseRequestedIds.contains(item.id) &&
                    !cancelRequestedIds.contains(item.id)
            }

            withContext(Dispatchers.Default) {
                MediaProcessor.convertAudioToMp3(
                    sourceFile = sourceCacheFile,
                    outputMp3File = outputMp3TempFile,
                    bitrateKbps = item.mp3Bitrate.takeIf { it > 0 } ?: 128,
                    shouldContinue = shouldKeepConverting
                ) { convPct ->
                    val overallPct = 90 + ((convPct.coerceIn(0, 100) * 10) / 100)
                    DownloadRepository.updateMetadataAndProgress(
                        id = item.id,
                        downloadedBytes = (progressDenominator * overallPct) / 100L,
                        totalBytes = progressDenominator,
                        speedBytesPerSec = 0L,
                        statusDetail = "Converting to MP3..."
                    )
                    refreshProgressNotification(force = false)
                }
            }

            val latestName = (DownloadRepository.getQueueItem(item.id)?.fileName ?: item.fileName)
            val targetName = LinkAnalyzer.replaceExtensionWith(latestName, "mp3")
            finalizeAndComplete(
                item = item,
                completedFile = outputMp3TempFile,
                overrideFileName = targetName,
                overrideMime = "audio/mpeg"
            )
        } finally {
            runCatching { sourceCacheFile.delete() }
        }
    }

    private suspend fun executeExtractAudioDownload(
        item: DownloadItem,
        outputAudioTempFile: File,
        isHlsSource: Boolean
    ) {
        val sourceVideoTemp = File(cacheDir, "${item.id}_extract_src.tmp")
        try {
            if (isHlsSource) {
                downloadHlsToFile(item.url, item, sourceVideoTemp) { dl, total, speed ->
                    DownloadRepository.updateMetadataAndProgress(
                        id = item.id,
                        downloadedBytes = dl,
                        totalBytes = total,
                        speedBytesPerSec = speed
                    )
                    refreshProgressNotification(force = false)
                }
            } else {
                downloadDirectHttpToFile(
                    targetUrl = item.url,
                    item = item,
                    destFile = sourceVideoTemp,
                    allowResume = false
                ) { dl, total, speed, _, _ ->
                    DownloadRepository.updateMetadataAndProgress(
                        id = item.id,
                        downloadedBytes = dl,
                        totalBytes = total,
                        speedBytesPerSec = speed
                    )
                    refreshProgressNotification(force = false)
                }
            }

            if (!currentCoroutineContext().isActive) throw CancellationException("Audio extraction interrupted")

            val outMime = MediaProcessor.extractAudioToM4a(sourceVideoTemp, outputAudioTempFile)
            val ext = if (outMime == "audio/webm") "webm" else "m4a"
            val targetName = LinkAnalyzer.replaceExtensionWith(item.fileName, ext)
            finalizeAndComplete(
                item = item,
                completedFile = outputAudioTempFile,
                overrideFileName = targetName,
                overrideMime = outMime
            )
        } finally {
            runCatching { sourceVideoTemp.delete() }
        }
    }

    private suspend fun executeMuxedVideoAudioDownload(
        item: DownloadItem,
        outputMuxedTempFile: File,
        isHlsVideo: Boolean
    ) {
        val videoTemp = File(cacheDir, "${item.id}_vid.tmp")
        val audioTemp = File(cacheDir, "${item.id}_aud.tmp")
        val audioUrl = item.pairedAudioUrl ?: return
        try {
            var progressDenominator = item.totalBytes.takeIf { it > 0L } ?: 5_000_000L
            val updateVideoStage: (Long, Long, Long) -> Unit = { dl, total, speed ->
                val vTotal = if (total > 0L) total else dl.coerceAtLeast(progressDenominator)
                val estCombined = (vTotal * 115L) / 100L
                if (estCombined > progressDenominator) {
                    progressDenominator = estCombined
                }
                val fraction = (dl.toDouble() / vTotal.toDouble()).coerceIn(0.0, 1.0)
                val scaled = (fraction * 0.84 * progressDenominator).toLong()
                DownloadRepository.updateMetadataAndProgress(
                    id = item.id,
                    downloadedBytes = scaled,
                    totalBytes = progressDenominator,
                    speedBytesPerSec = speed,
                    statusDetail = null
                )
                refreshProgressNotification(force = false)
            }

            if (isHlsVideo) {
                downloadHlsToFile(item.url, item, videoTemp, updateVideoStage)
            } else {
                downloadDirectHttpToFile(
                    targetUrl = item.url,
                    item = item,
                    destFile = videoTemp,
                    allowResume = false
                ) { dl, total, speed, _, _ ->
                    updateVideoStage(dl, total, speed)
                }
            }

            if (!currentCoroutineContext().isActive) throw CancellationException("Mux download interrupted")

            val updateAudioStage: (Long, Long, Long) -> Unit = { dl, total, speed ->
                val aTotal = if (total > 0L) total else dl.coerceAtLeast(1_000_000L)
                val fraction = (dl.toDouble() / aTotal.toDouble()).coerceIn(0.0, 1.0)
                val pct = 0.84 + (fraction * 0.12)
                DownloadRepository.updateMetadataAndProgress(
                    id = item.id,
                    downloadedBytes = (pct * progressDenominator).toLong(),
                    totalBytes = progressDenominator,
                    speedBytesPerSec = speed,
                    statusDetail = null
                )
                refreshProgressNotification(force = false)
            }

            val isHlsAudio = audioUrl.contains(".m3u8", ignoreCase = true)
            if (isHlsAudio) {
                downloadHlsToFile(audioUrl, item, audioTemp, updateAudioStage)
            } else {
                downloadDirectHttpToFile(
                    targetUrl = audioUrl,
                    item = item,
                    destFile = audioTemp,
                    allowResume = false
                ) { dl, total, speed, _, _ ->
                    updateAudioStage(dl, total, speed)
                }
            }

            if (!currentCoroutineContext().isActive) throw CancellationException("Muxing interrupted")

            DownloadRepository.updateMetadataAndProgress(
                id = item.id,
                downloadedBytes = (progressDenominator * 96L) / 100L,
                totalBytes = progressDenominator,
                speedBytesPerSec = 0L,
                statusDetail = "Merging video & audio..."
            )
            refreshProgressNotification(force = true)

            val outMime = withContext(Dispatchers.Default) {
                MediaProcessor.muxVideoAndAudio(videoTemp, audioTemp, outputMuxedTempFile)
            }
            DownloadRepository.updateMetadataAndProgress(
                id = item.id,
                downloadedBytes = progressDenominator,
                totalBytes = progressDenominator,
                speedBytesPerSec = 0L,
                statusDetail = "Merging video & audio..."
            )
            val ext = if (outMime == "video/webm") "webm" else "mp4"
            val targetName = LinkAnalyzer.replaceExtensionWith(item.fileName, ext)
            finalizeAndComplete(
                item = item,
                completedFile = outputMuxedTempFile,
                overrideFileName = targetName,
                overrideMime = outMime
            )
        } finally {
            runCatching { videoTemp.delete() }
            runCatching { audioTemp.delete() }
        }
    }

    private suspend fun downloadDirectHttpToFile(
        targetUrl: String,
        item: DownloadItem,
        destFile: File,
        allowResume: Boolean,
        onProgress: (downloaded: Long, total: Long, speed: Long, resolvedName: String?, resolvedMime: String?) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        var existingBytes = if (allowResume && destFile.exists()) destFile.length() else 0L
        if (!allowResume && destFile.exists()) {
            destFile.delete()
        }

        // Fresh HTTP downloads probe byte-range capability via a 1-byte Range request:
        // - 206 Partial Content with >1.5 MB total -> 4 parallel 512 KB range workers
        // - 200 OK (ranges unsupported) -> stream the open response body directly with zero wasted round-trips
        if (existingBytes == 0L) {
            val probeReq = buildRequest(targetUrl, item, rangeHeader = "bytes=0-0")
            var multiChunkTotal = -1L
            var probeResolvedName: String? = null
            var probeResolvedMime: String? = null

            client.newCall(probeReq).execute().use { probeRes ->
                if (probeRes.code == 200) {
                    streamResponseToFile(item, probeRes, destFile, 0L, onProgress)
                    return
                }
                if (probeRes.code == 206) {
                    val contentType = probeRes.header("Content-Type")?.substringBefore(";")?.trim()
                    val contentDisposition = probeRes.header("Content-Disposition")
                    probeResolvedName = if (item.fileName.isBlank()) {
                        LinkAnalyzer.extractFileNameFromHeaders(
                            probeRes.request.url.toString(),
                            contentDisposition,
                            contentType
                        )
                    } else {
                        null
                    }
                    probeResolvedMime = contentType
                    multiChunkTotal = parseTotalBytes(
                        contentRange = probeRes.header("Content-Range"),
                        startingOffset = 0L,
                        bodyLength = -1L,
                        knownTotal = -1L
                    )
                    // Consume the tiny 1-byte probe body before closing
                    probeRes.body?.bytes()
                } else if (probeRes.code !in setOf(400, 405, 416, 501) && !probeRes.isSuccessful) {
                    throw IllegalStateException("HTTP ${probeRes.code} ${probeRes.message}".trim())
                }
            }

            if (multiChunkTotal > MULTI_CHUNK_THRESHOLD_BYTES) {
                downloadMultiChunkToFile(
                    targetUrl = targetUrl,
                    item = item,
                    destFile = destFile,
                    totalBytes = multiChunkTotal,
                    resolvedName = probeResolvedName,
                    resolvedMime = probeResolvedMime,
                    onProgress = onProgress
                )
                return
            }
        }

        val req = buildRequest(
            targetUrl = targetUrl,
            item = item,
            rangeHeader = if (existingBytes > 0L) "bytes=$existingBytes-" else null
        )

        val response = client.newCall(req).execute()
        response.use { res ->
            if (res.code == 416 && existingBytes > 0L) {
                destFile.delete()
                existingBytes = 0L
                val retryReq = buildRequest(targetUrl, item, rangeHeader = null)
                client.newCall(retryReq).execute().use { retryRes ->
                    streamResponseToFile(item, retryRes, destFile, 0L, onProgress)
                }
                return
            }

            if (!res.isSuccessful && res.code != 206) {
                throw IllegalStateException("HTTP ${res.code} ${res.message}".trim())
            }

            val isAppend = res.code == 206 && existingBytes > 0L
            if (!isAppend && existingBytes > 0L) {
                destFile.delete()
                existingBytes = 0L
            }

            streamResponseToFile(item, res, destFile, existingBytes, onProgress)
        }
    }

    private suspend fun downloadMultiChunkToFile(
        targetUrl: String,
        item: DownloadItem,
        destFile: File,
        totalBytes: Long,
        resolvedName: String?,
        resolvedMime: String?,
        onProgress: (downloaded: Long, total: Long, speed: Long, resolvedName: String?, resolvedMime: String?) -> Unit
    ) {
        if (destFile.exists()) destFile.delete()
        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(totalBytes)
        }

        val chunks = ArrayList<Pair<Long, Long>>()
        var start = 0L
        while (start < totalBytes) {
            val end = (start + MULTI_CHUNK_SIZE_BYTES - 1L).coerceAtMost(totalBytes - 1L)
            chunks.add(start to end)
            start = end + 1L
        }

        val nextChunkIndex = AtomicInteger(0)
        val totalDownloaded = AtomicLong(0L)
        val progressLock = Any()
        var lastWindowBytes = 0L
        var lastWindowTime = System.currentTimeMillis()
        var completedCleanly = false

        onProgress(0L, totalBytes, 0L, resolvedName, resolvedMime)

        try {
            coroutineScope {
                val workers = (0 until MULTI_CHUNK_WORKERS.coerceAtMost(chunks.size)).map {
                    async(Dispatchers.IO) {
                        val buffer = ByteArray(32 * 1024)
                        RandomAccessFile(destFile, "rw").use { workerRaf ->
                            while (currentCoroutineContext().isActive &&
                                !pauseRequestedIds.contains(item.id) &&
                                !cancelRequestedIds.contains(item.id)
                            ) {
                                val idx = nextChunkIndex.getAndIncrement()
                                if (idx >= chunks.size) break
                                val (chunkStart, chunkEnd) = chunks[idx]
                                val expectedLen = (chunkEnd - chunkStart) + 1L

                                var chunkWritten = 0L
                                var lastErr: Exception? = null
                                for (attempt in 0..2) {
                                    if (!currentCoroutineContext().isActive ||
                                        pauseRequestedIds.contains(item.id) ||
                                        cancelRequestedIds.contains(item.id)
                                    ) {
                                        throw CancellationException("Multi-chunk download interrupted")
                                    }
                                    try {
                                        val attemptStart = chunkStart + chunkWritten
                                        if (attemptStart > chunkEnd) break
                                        val req = buildRequest(
                                            targetUrl = targetUrl,
                                            item = item,
                                            rangeHeader = "bytes=$attemptStart-$chunkEnd"
                                        )
                                        client.newCall(req).execute().use { res ->
                                            if (res.code != 206 && !res.isSuccessful) {
                                                throw IllegalStateException("Chunk HTTP ${res.code}")
                                            }
                                            val body = res.body ?: throw IllegalStateException("Empty chunk body")
                                            workerRaf.seek(attemptStart)
                                            body.byteStream().use { input ->
                                                while (currentCoroutineContext().isActive &&
                                                    !pauseRequestedIds.contains(item.id) &&
                                                    !cancelRequestedIds.contains(item.id)
                                                ) {
                                                    val read = input.read(buffer)
                                                    if (read == -1) break
                                                    workerRaf.write(buffer, 0, read)
                                                    chunkWritten += read
                                                    val aggDownloaded = totalDownloaded.addAndGet(read.toLong())

                                                    val now = System.currentTimeMillis()
                                                    var emitProgress = false
                                                    var computedSpeed = 0L
                                                    synchronized(progressLock) {
                                                        val elapsedMs = now - lastWindowTime
                                                        if (elapsedMs >= 250L || aggDownloaded >= totalBytes) {
                                                            val delta = (aggDownloaded - lastWindowBytes).coerceAtLeast(0L)
                                                            computedSpeed = if (elapsedMs > 0L) (delta * 1000L) / elapsedMs else 0L
                                                            lastWindowBytes = aggDownloaded
                                                            lastWindowTime = now
                                                            emitProgress = true
                                                        }
                                                    }
                                                    if (emitProgress) {
                                                        onProgress(aggDownloaded.coerceAtMost(totalBytes), totalBytes, computedSpeed, null, null)
                                                    }
                                                }
                                            }
                                        }
                                        if (chunkWritten >= expectedLen) {
                                            lastErr = null
                                            break
                                        }
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (e: Exception) {
                                        lastErr = e
                                    }
                                }
                                if (lastErr != null) throw lastErr
                                if (chunkWritten < expectedLen) {
                                    throw IllegalStateException("Incomplete chunk ($chunkWritten / $expectedLen bytes)")
                                }
                            }
                        }
                    }
                }
                workers.awaitAll()
            }

            if (!currentCoroutineContext().isActive ||
                pauseRequestedIds.contains(item.id) ||
                cancelRequestedIds.contains(item.id)
            ) {
                throw CancellationException("Multi-chunk download interrupted")
            }

            onProgress(totalBytes, totalBytes, 0L, null, null)
            completedCleanly = true
        } finally {
            // Do not leave a zero-padded pre-allocated file on Pause/Cancel/Error so Resume starts cleanly
            if (!completedCleanly) {
                runCatching { destFile.delete() }
            }
        }
    }

    private suspend fun streamResponseToFile(
        item: DownloadItem,
        res: okhttp3.Response,
        destFile: File,
        startingOffset: Long,
        onProgress: (downloaded: Long, total: Long, speed: Long, resolvedName: String?, resolvedMime: String?) -> Unit
    ) {
        val body = res.body ?: throw IllegalStateException("Empty response body")
        val contentType = res.header("Content-Type")?.substringBefore(";")?.trim()
        val contentDisposition = res.header("Content-Disposition")

        val resolvedName = if (item.fileName.isBlank()) {
            LinkAnalyzer.extractFileNameFromHeaders(res.request.url.toString(), contentDisposition, contentType)
        } else {
            null
        }

        val bodyLength = body.contentLength()
        val totalBytes = parseTotalBytes(res.header("Content-Range"), startingOffset, bodyLength, item.totalBytes)

        var downloadedBytes = startingOffset
        var lastWindowBytes = startingOffset
        var lastWindowTime = System.currentTimeMillis()

        onProgress(downloadedBytes, totalBytes, 0L, resolvedName, contentType)

        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            FileOutputStream(destFile, startingOffset > 0L).use { out ->
                while (currentCoroutineContext().isActive) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    downloadedBytes += read

                    val now = System.currentTimeMillis()
                    val elapsedMs = now - lastWindowTime
                    if (elapsedMs >= 400L) {
                        val deltaBytes = downloadedBytes - lastWindowBytes
                        val currentSpeed = (deltaBytes * 1000L) / elapsedMs.coerceAtLeast(1L)
                        lastWindowBytes = downloadedBytes
                        lastWindowTime = now
                        onProgress(downloadedBytes, totalBytes, currentSpeed, null, null)
                    }
                }
                out.flush()
            }
        }

        if (!currentCoroutineContext().isActive) throw CancellationException("Download interrupted")
    }

    private suspend fun downloadHlsToFile(
        playlistStartUrl: String,
        item: DownloadItem,
        destFile: File,
        onProgress: (downloaded: Long, estTotal: Long, speed: Long) -> Unit
    ) {
        var playlistUrl = playlistStartUrl
        var playlistBody = fetchHlsText(playlistUrl, item)

        if (playlistBody.contains("#EXT-X-STREAM-INF:")) {
            val masterLines = playlistBody.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val masterBase = java.net.URL(playlistUrl)
            var bestBw = -1L
            var bestVariantUrl: String? = null
            var idx = 0
            while (idx < masterLines.size) {
                val line = masterLines[idx]
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val bw = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    var nextIdx = idx + 1
                    while (nextIdx < masterLines.size && masterLines[nextIdx].startsWith("#")) {
                        nextIdx++
                    }
                    if (nextIdx < masterLines.size && bw >= bestBw) {
                        bestBw = bw
                        bestVariantUrl = runCatching { java.net.URL(masterBase, masterLines[nextIdx]).toString() }.getOrNull()
                    }
                    idx = nextIdx
                }
                idx++
            }
            if (!bestVariantUrl.isNullOrBlank()) {
                playlistUrl = bestVariantUrl
                playlistBody = fetchHlsText(playlistUrl, item)
            }
        }

        val lines = playlistBody.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val base = java.net.URL(playlistUrl)
        val segmentUrls = mutableListOf<String>()
        var aesKeyBytes: ByteArray? = null
        var aesIvBytes: ByteArray? = null
        var mediaSequence = 0L

        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.substringAfter(":").trim().toLongOrNull() ?: 0L
            } else if (line.startsWith("#EXT-X-KEY:")) {
                val method = Regex("""METHOD=([^,\s]+)""").find(line)?.groupValues?.get(1)
                if (method.equals("AES-128", ignoreCase = true)) {
                    val keyUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                    if (!keyUri.isNullOrBlank()) {
                        val resolvedKey = runCatching { java.net.URL(base, keyUri).toString() }.getOrNull()
                        if (resolvedKey != null) {
                            aesKeyBytes = fetchHlsBytes(resolvedKey, item)
                        }
                    }
                    val ivHex = Regex("""IV=0x([0-9a-fA-F]+)""").find(line)?.groupValues?.get(1)
                    if (!ivHex.isNullOrBlank()) {
                        aesIvBytes = hexStringToBytes(ivHex.padStart(32, '0'))
                    }
                } else if (method.equals("NONE", ignoreCase = true)) {
                    aesKeyBytes = null
                    aesIvBytes = null
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                val initUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                if (!initUri.isNullOrBlank()) {
                    runCatching { java.net.URL(base, initUri).toString() }.getOrNull()?.let { segmentUrls.add(it) }
                }
            } else if (!line.startsWith("#")) {
                runCatching { java.net.URL(base, line).toString() }.getOrNull()?.let { segmentUrls.add(it) }
            }
        }

        if (segmentUrls.isEmpty()) {
            throw IllegalStateException("No playable segments found in HLS playlist")
        }

        destFile.parentFile?.mkdirs()
        destFile.delete()
        var downloadedBytes = 0L
        var lastWindowBytes = 0L
        var lastWindowTime = System.currentTimeMillis()
        val buffer = ByteArray(16 * 1024)

        FileOutputStream(destFile, false).use { out ->
            for ((index, segUrl) in segmentUrls.withIndex()) {
                if (!currentCoroutineContext().isActive) throw CancellationException("HLS download interrupted")

                if (aesKeyBytes != null) {
                    val encrypted = fetchHlsBytes(segUrl, item)
                        ?: throw IllegalStateException("Segment ${index + 1} failed")
                    val iv = aesIvBytes ?: sequenceIv(mediaSequence + index)
                    val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(aesKeyBytes, "AES"),
                        javax.crypto.spec.IvParameterSpec(iv)
                    )
                    val decrypted = cipher.doFinal(encrypted)
                    out.write(decrypted)
                    downloadedBytes += decrypted.size
                } else {
                    val segReq = buildRequest(segUrl, item, rangeHeader = null)
                    client.newCall(segReq).execute().use { segRes ->
                        if (!segRes.isSuccessful) {
                            throw IllegalStateException("Segment ${index + 1} HTTP ${segRes.code}")
                        }
                        segRes.body?.byteStream()?.use { input ->
                            while (currentCoroutineContext().isActive) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                downloadedBytes += read
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                val elapsedMs = (now - lastWindowTime).coerceAtLeast(1L)
                val speed = ((downloadedBytes - lastWindowBytes) * 1000L) / elapsedMs
                if (elapsedMs >= 400L || index == segmentUrls.lastIndex) {
                    lastWindowBytes = downloadedBytes
                    lastWindowTime = now
                    val estTotal = if (index + 1 == segmentUrls.size) {
                        downloadedBytes
                    } else {
                        ((downloadedBytes.toDouble() / (index + 1)) * segmentUrls.size).toLong()
                    }
                    onProgress(downloadedBytes, estTotal, speed)
                }
            }
            out.flush()
        }

        if (!currentCoroutineContext().isActive) throw CancellationException("HLS download interrupted")
    }

    private fun finalizeAndComplete(
        item: DownloadItem,
        completedFile: File,
        overrideFileName: String? = null,
        overrideMime: String? = null
    ) {
        val finalSize = completedFile.length()
        val latest = DownloadRepository.getQueueItem(item.id) ?: item
        val desiredName = overrideFileName ?: latest.fileName
        val desiredMime = overrideMime ?: latest.mimeType
        val finalized = StorageHelper.finalizeDownload(
            context = this@DownloadService,
            tempFile = completedFile,
            desiredFileName = desiredName,
            mimeType = desiredMime
        )
        DownloadRepository.markCompleted(
            id = item.id,
            finalFileName = finalized.finalFileName,
            finalSizeBytes = finalSize,
            savedUriString = finalized.uriString,
            savedDisplayPath = finalized.displayPath
        )
        showCompletedNotification(finalized.finalFileName, finalSize)
    }

    private fun buildRequest(targetUrl: String, item: DownloadItem, rangeHeader: String?): Request {
        val liveCookies = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
        val effectiveCookie = liveCookies?.takeIf { it.isNotBlank() } ?: item.cookie?.takeIf { it.isNotBlank() }
        val builder = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", item.userAgent ?: FormatUtils.MOBILE_USER_AGENT)
            .header("Accept", "*/*")

        if (!item.referer.isNullOrBlank()) {
            builder.header("Referer", item.referer)
        }
        if (!effectiveCookie.isNullOrBlank()) {
            builder.header("Cookie", effectiveCookie)
        }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        return builder.build()
    }

    private fun fetchHlsText(targetUrl: String, item: DownloadItem): String {
        val req = buildRequest(targetUrl, item, rangeHeader = null)
        return client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("HLS HTTP ${res.code}")
            res.body?.string().orEmpty()
        }
    }

    private fun fetchHlsBytes(targetUrl: String, item: DownloadItem): ByteArray? {
        val req = buildRequest(targetUrl, item, rangeHeader = null)
        return client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@use null
            res.body?.bytes()
        }
    }

    private fun hexStringToBytes(hex: String): ByteArray {
        val clean = hex.takeLast(32).padStart(32, '0')
        return ByteArray(16) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun sequenceIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until 8) {
            iv[15 - i] = ((seq shr (i * 8)) and 0xFF).toByte()
        }
        return iv
    }

    private fun parseTotalBytes(
        contentRange: String?,
        startingOffset: Long,
        bodyLength: Long,
        knownTotal: Long
    ): Long {
        if (!contentRange.isNullOrBlank()) {
            val slashIdx = contentRange.lastIndexOf('/')
            if (slashIdx != -1) {
                val totalStr = contentRange.substring(slashIdx + 1).trim()
                totalStr.toLongOrNull()?.let { if (it > 0) return it }
            }
        }
        if (bodyLength > 0L) return startingOffset + bodyLength
        return knownTotal
    }

    private fun pauseDownload(itemId: String) {
        pauseRequestedIds.add(itemId)
        val job = activeJobs[itemId]
        if (job != null) {
            job.cancel()
        } else {
            DownloadRepository.updateStatus(itemId, DownloadStatus.PAUSED, speedBytesPerSec = 0L)
            scheduleDownloads()
        }
    }

    private fun cancelDownload(itemId: String) {
        cancelRequestedIds.add(itemId)
        val job = activeJobs[itemId]
        if (job != null) {
            job.cancel()
        } else {
            DownloadRepository.removeFromQueue(itemId)
            scheduleDownloads()
        }
    }

    private fun refreshProgressNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationUpdateAt < 800L) return
        lastNotificationUpdateAt = now

        val active = DownloadRepository.getQueueSnapshot().filter {
            it.status == DownloadStatus.DOWNLOADING
        }
        if (active.isEmpty()) return

        val primary = active.first()
        val progress = if (primary.totalBytes > 0L) {
            ((primary.downloadedBytes * 100L) / primary.totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val speedText = FormatUtils.formatSpeed(primary.speedBytesPerSec)
        val title = if (active.size > 1) {
            "${primary.fileName} (+${active.size - 1} more)"
        } else {
            primary.fileName
        }
        val statusText = when {
            !primary.statusDetail.isNullOrBlank() && primary.totalBytes > 0L ->
                "$progress% • ${primary.statusDetail}"
            !primary.statusDetail.isNullOrBlank() ->
                primary.statusDetail
            primary.totalBytes > 0L ->
                "$progress% • ${FormatUtils.formatBytes(primary.downloadedBytes)} / ${FormatUtils.formatBytes(primary.totalBytes)} • $speedText"
            else ->
                "${FormatUtils.formatBytes(primary.downloadedBytes)} • $speedText"
        }

        val notification = buildProgressNotification(
            title = title,
            contentText = statusText,
            progress = progress,
            indeterminate = primary.totalBytes <= 0L,
            primaryItemId = primary.id
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(FOREGROUND_NOTIFICATION_ID, notification)
    }

    private fun buildProgressNotification(
        title: String,
        contentText: String,
        progress: Int,
        indeterminate: Boolean,
        primaryItemId: String?
    ): android.app.Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setProgress(100, progress, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)

        if (!primaryItemId.isNullOrBlank()) {
            val pauseIntent = Intent(this, DownloadService::class.java).apply {
                action = ACTION_PAUSE
                putExtra(EXTRA_ITEM_ID, primaryItemId)
            }
            val pausePending = PendingIntent.getService(
                this,
                primaryItemId.hashCode(),
                pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Pause", pausePending)

            val cancelIntent = Intent(this, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_ITEM_ID, primaryItemId)
            }
            val cancelPending = PendingIntent.getService(
                this,
                primaryItemId.hashCode() + 1,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPending)
        }

        return builder.build()
    }

    private fun showCompletedNotification(fileName: String, sizeBytes: Long) {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            fileName.hashCode(),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_COMPLETE_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Download complete")
            .setContentText("$fileName (${FormatUtils.formatBytes(sizeBytes)})")
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify((System.currentTimeMillis() and 0xFFFF).toInt() + 2000, notification)
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "Active Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for active file downloads"
            }

            val completeChannel = NotificationChannel(
                CHANNEL_COMPLETE_ID,
                "Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when a download finishes"
            }

            manager.createNotificationChannel(progressChannel)
            manager.createNotificationChannel(completeChannel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }
}
