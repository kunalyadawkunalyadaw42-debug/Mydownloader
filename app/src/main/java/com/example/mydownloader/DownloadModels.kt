package com.example.mydownloader

import android.webkit.MimeTypeMap
import java.util.Locale
import java.util.UUID

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED
}

enum class FileCategory {
    VIDEO,
    AUDIO,
    DOCS,
    APK,
    OTHER
}

enum class MediaGroup {
    MUSIC,
    VIDEO,
    FILE
}

data class DownloadCandidate(
    val url: String,
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val sizeBytes: Long = -1L,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookie: String? = null,
    val qualityLabel: String? = null,
    val mediaGroup: MediaGroup = FormatUtils.inferMediaGroup(fileName, mimeType),
    val bitrateBps: Long = -1L,
    val isHls: Boolean = false,
    val isSizeEstimated: Boolean = false,
    val isVideoOnly: Boolean = false,
    val pairedAudioUrl: String? = null,
    val extractAudioFromVideo: Boolean = false,
    val convertToMp3: Boolean = false,
    val mp3Bitrate: Int = 128
)

data class FileInfo(
    val sourceUrl: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val durationSeconds: Long = 0L,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val isMediaPage: Boolean = false,
    val candidates: List<DownloadCandidate> = emptyList()
) {
    val musicOptions: List<DownloadCandidate>
        get() = candidates.filter { it.mediaGroup == MediaGroup.MUSIC }

    val videoOptions: List<DownloadCandidate>
        get() = candidates.filter { it.mediaGroup == MediaGroup.VIDEO }

    val fileOptions: List<DownloadCandidate>
        get() = candidates.filter { it.mediaGroup == MediaGroup.FILE }
}

data class DownloadItem(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val category: FileCategory = FormatUtils.inferCategory(fileName, mimeType),
    val localTempPath: String = "",
    val savedUriString: String? = null,
    val savedDisplayPath: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long = 0L,
    val errorMessage: String? = null,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookie: String? = null,
    val isHls: Boolean = false,
    val pairedAudioUrl: String? = null,
    val extractAudioFromVideo: Boolean = false,
    val convertToMp3: Boolean = false,
    val mp3Bitrate: Int = 128,
    val statusDetail: String? = null
)

object FormatUtils {

    const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    fun sanitizeFileName(raw: String?): String {
        val cleaned = (raw ?: "")
            .trim()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim('.')
        return if (cleaned.isBlank()) "download_${System.currentTimeMillis()}" else cleaned.take(180)
    }

    fun guessMimeType(fileName: String, serverMime: String? = null): String {
        val cleanServer = serverMime?.substringBefore(";")?.trim()?.lowercase(Locale.ROOT)
        if (!cleanServer.isNullOrBlank() && cleanServer != "application/octet-stream" && cleanServer != "binary/octet-stream") {
            return cleanServer
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "pdf" -> "application/pdf"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    fun inferCategory(fileName: String, mimeType: String?): FileCategory {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = (mimeType ?: "").lowercase(Locale.ROOT)
        return when {
            ext == "apk" || mime == "application/vnd.android.package-archive" -> FileCategory.APK
            ext in setOf("mp4", "mkv", "webm", "m3u8", "mov", "avi", "3gp") ||
                mime.startsWith("video/") ||
                mime == "application/vnd.apple.mpegurl" ||
                mime == "application/x-mpegurl" -> FileCategory.VIDEO
            ext in setOf("mp3", "m4a", "wav", "ogg", "flac", "aac") || mime.startsWith("audio/") -> FileCategory.AUDIO
            ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub") ||
                mime == "application/pdf" || mime.startsWith("text/") -> FileCategory.DOCS
            else -> FileCategory.OTHER
        }
    }

    fun inferMediaGroup(fileName: String, mimeType: String?): MediaGroup {
        return when (inferCategory(fileName, mimeType)) {
            FileCategory.AUDIO -> MediaGroup.MUSIC
            FileCategory.VIDEO -> MediaGroup.VIDEO
            else -> MediaGroup.FILE
        }
    }

    fun badgeLabel(category: FileCategory, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
        return when (category) {
            FileCategory.APK -> "APK"
            FileCategory.VIDEO -> "VIDEO"
            FileCategory.AUDIO -> "AUDIO"
            FileCategory.DOCS -> if (ext == "PDF") "PDF" else "DOC"
            FileCategory.OTHER -> if (ext.isNotBlank() && ext.length <= 4) ext else "FILE"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "Unknown size"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return "0 KB/s"
        val kb = bytesPerSec / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.0f KB/s", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB/s", mb)
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return ""
        val hrs = seconds / 3600L
        val mins = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
