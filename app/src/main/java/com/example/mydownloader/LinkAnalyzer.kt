package com.example.mydownloader

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayInputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

class LinkAnalyzer(
    private val context: Context? = null,
    private val client: OkHttpClient = defaultClient()
) {

    private data class ProbedMetadata(
        val resolvedUrl: String,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val contentDisposition: String?
    )

    private data class SnifferResult(
        val directUrls: List<String>,
        val candidateUrlsToProbe: List<String>,
        val imageUrls: List<String>,
        val title: String?,
        val thumbnailUrl: String?
    )

    private data class Stage1Outcome(
        val fileInfo: FileInfo?,
        val imageFallbackUrls: List<String> = emptyList(),
        val httpErrorCode: Int? = null
    )

    companion object {
        private val DIRECT_EXTENSIONS = setOf(
            "apk", "pdf", "zip", "rar", "7z",
            "mp4", "mkv", "webm",
            "mp3", "m4a", "aac", "wav",
            "jpg", "jpeg", "png", "webp", "gif",
            "docx", "doc", "xlsx", "pptx", "txt"
        )

        private val SNIFF_EXTENSIONS = setOf(
            "mp4", "m3u8", "webm", "mkv",
            "mp3", "m4a", "aac", "wav",
            "pdf", "apk", "zip", "rar", "7z", "docx"
        )

        private val STATIC_IGNORED_EXTENSIONS = setOf(
            "js", "mjs", "css", "map",
            "png", "jpg", "jpeg", "gif", "svg", "webp", "ico",
            "woff", "woff2", "ttf", "otf", "eot",
            "html", "htm", "xml"
        )

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        fun sanitizeRawUrl(rawInput: String): String {
            val stripped = buildString(rawInput.length) {
                for (ch in rawInput) {
                    when (ch) {
                        '\u200B', '\u200C', '\u200D', '\uFEFF', '\u200E', '\u200F', '\u2060' -> Unit
                        '\r', '\n', '\t' -> append(' ')
                        else -> append(ch)
                    }
                }
            }.trim()
            if (stripped.isBlank()) return ""

            val lastHttpsIdx = stripped.lastIndexOf("https://", ignoreCase = true)
            val lastHttpIdx = stripped.lastIndexOf("http://", ignoreCase = true)
            val urlStartIdx = maxOf(lastHttpsIdx, lastHttpIdx)
            if (urlStartIdx >= 0) {
                val tail = stripped.substring(urlStartIdx)
                val endIdx = tail.indexOfFirst { it.isWhitespace() }
                return (if (endIdx >= 0) tail.substring(0, endIdx) else tail).trim()
            }
            return stripped
        }

        private fun substringAfterIgnoreCase(source: String, delimiter: String): String {
            val idx = source.indexOf(delimiter, ignoreCase = true)
            return if (idx >= 0) source.substring(idx + delimiter.length) else ""
        }

        private fun isValidYouTubeId(candidate: String): Boolean {
            return candidate.length == 11 &&
                candidate.all { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '-' }
        }

        fun unwrapUrl(rawUrl: String): String {
            var current = sanitizeRawUrl(rawUrl)
            if (current.isBlank()) return ""
            if (isDisallowedScheme(current)) return ""
            if (current.startsWith("/")) return current
            if (!current.startsWith("http://", ignoreCase = true) &&
                !current.startsWith("https://", ignoreCase = true)
            ) {
                current = "https://$current"
            }

            repeat(4) {
                val imgUrl = extractImgUrlParam(current)
                if (imgUrl != null) {
                    current = imgUrl
                    return@repeat
                }

                val parsed = runCatching { URL(current) }.getOrNull() ?: return current
                val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
                val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
                if (host.contains("google.") && path.startsWith("/url")) {
                    val targetParam = getQueryParam(parsed, "url") ?: getQueryParam(parsed, "q") ?: return current
                    val decoded = runCatching { URLDecoder.decode(targetParam, "UTF-8") }
                        .getOrDefault(targetParam)
                        .trim()
                    if (decoded.startsWith("http://", ignoreCase = true) ||
                        decoded.startsWith("https://", ignoreCase = true)
                    ) {
                        current = decoded
                    } else {
                        return current
                    }
                } else {
                    return current
                }
            }
            return current
        }

        fun extractImgUrlParam(rawUrl: String): String? {
            val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: return null
            val rawImg = getQueryParam(parsed, "imgurl") ?: return null
            val decoded = runCatching { URLDecoder.decode(rawImg, "UTF-8") }.getOrDefault(rawImg).trim()
            return decoded.takeIf {
                (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) &&
                    !isDisallowedScheme(it)
            }
        }

        private fun getQueryParam(parsed: URL, keyName: String): String? {
            val pairs = parsed.query.orEmpty().split("&")
            for (pair in pairs) {
                val key = pair.substringBefore("=")
                if (key.equals(keyName, ignoreCase = true)) {
                    val value = pair.substringAfter("=", "")
                    if (value.isNotBlank()) return value
                }
            }
            return null
        }

        fun extractYouTubeVideoId(rawInput: String): String? {
            val url = sanitizeRawUrl(rawInput)
            if (url.isBlank() || url.startsWith("/")) return null

            val candidate = when {
                url.contains("youtu.be/", ignoreCase = true) -> {
                    substringAfterIgnoreCase(url, "youtu.be/")
                        .substringBefore("?")
                        .substringBefore("&")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                url.contains("youtube.com/shorts/", ignoreCase = true) -> {
                    substringAfterIgnoreCase(url, "/shorts/")
                        .substringBefore("?")
                        .substringBefore("&")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                url.contains("youtube.com/live/", ignoreCase = true) -> {
                    substringAfterIgnoreCase(url, "/live/")
                        .substringBefore("?")
                        .substringBefore("&")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                url.contains("youtube.com/embed/", ignoreCase = true) ||
                    url.contains("youtube-nocookie.com/embed/", ignoreCase = true) -> {
                    substringAfterIgnoreCase(url, "/embed/")
                        .substringBefore("?")
                        .substringBefore("&")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                url.contains("youtube.com/v/", ignoreCase = true) -> {
                    substringAfterIgnoreCase(url, "/v/")
                        .substringBefore("?")
                        .substringBefore("&")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                url.contains("youtube.com", ignoreCase = true) &&
                    (url.contains("?v=", ignoreCase = true) || url.contains("&v=", ignoreCase = true)) -> {
                    val afterV = if (url.contains("?v=", ignoreCase = true)) {
                        substringAfterIgnoreCase(url, "?v=")
                    } else {
                        substringAfterIgnoreCase(url, "&v=")
                    }
                    afterV
                        .substringBefore("&")
                        .substringBefore("?")
                        .substringBefore("#")
                        .substringBefore("/")
                        .trim()
                }
                else -> ""
            }

            return candidate.takeIf { isValidYouTubeId(it) }
        }

        fun isIncompleteYouTubeFragment(rawUrl: String): Boolean {
            val clean = sanitizeRawUrl(rawUrl)
            if (clean.isBlank()) return false
            if (extractYouTubeVideoId(clean) != null) return false

            if (clean.startsWith("/")) return true
            val lower = clean.lowercase(Locale.ROOT)
            if (isYouTubeUrl(clean) || lower.contains("youtu.be") || lower.contains("youtube.com")) {
                return true
            }
            val host = runCatching { URL(clean).host }.getOrNull()
            return host.isNullOrBlank() && lower.contains("si=")
        }

        fun isYouTubeUrl(rawUrl: String): Boolean {
            val clean = sanitizeRawUrl(rawUrl)
            if (clean.isBlank() || clean.startsWith("/")) return false
            val parseable = if (clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true)
            ) clean else "https://$clean"
            val host = runCatching { URL(parseable).host?.lowercase(Locale.ROOT).orEmpty() }
                .getOrDefault("")
            return host == "youtu.be" ||
                host.endsWith(".youtu.be") ||
                host == "youtube.com" ||
                host.endsWith(".youtube.com") ||
                host.endsWith(".youtube-nocookie.com")
        }

        fun stripYouTubeTrackingParams(rawUrl: String): String {
            val ytId = extractYouTubeVideoId(rawUrl) ?: return rawUrl
            return "https://www.youtube.com/watch?v=$ytId"
        }

        fun isYouTubeThumbnailUrl(url: String): Boolean {
            val lower = url.lowercase(Locale.ROOT)
            return lower.contains("ytimg.com") || lower.contains("maxresdefault.jpg")
        }

        fun extractVimeoVideoId(rawUrl: String): String? {
            val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: return null
            val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
            val path = parsed.path.orEmpty()
            if (!host.contains("vimeo.com")) return null

            val match = Regex("""/(?:video/)?(\d{5,15})(?:$|[/?#])""").find(path)
            return match?.groupValues?.get(1)
        }

        fun isDisallowedScheme(url: String): Boolean {
            val lower = url.trim().lowercase(Locale.ROOT)
            return lower.startsWith("blob:") || lower.startsWith("data:") || lower.startsWith("javascript:")
        }

        fun isDownloadableContentType(contentType: String?): Boolean {
            val lower = contentType?.substringBefore(";")?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (lower.isBlank()) return false
            return lower.startsWith("video/") ||
                lower.startsWith("audio/") ||
                lower == "application/vnd.apple.mpegurl" ||
                lower == "application/x-mpegurl" ||
                lower == "application/pdf" ||
                lower == "application/vnd.android.package-archive" ||
                lower == "application/zip" ||
                lower == "application/x-rar-compressed" ||
                lower == "application/vnd.rar" ||
                lower == "application/x-7z-compressed" ||
                lower == "application/octet-stream" ||
                lower == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
                lower == "application/msword"
        }

        fun formatBitrateKbpsLabel(bitrateBps: Long): String {
            if (bitrateBps <= 0L) return "Audio"
            val kbps = (bitrateBps / 1000L).toInt()
            return when {
                kbps >= 220 -> "256K"
                kbps >= 160 -> "192K"
                kbps >= 110 -> "128K"
                kbps >= 72 -> "96K"
                else -> "48K"
            }
        }

        fun extractFileNameFromHeaders(
            url: String,
            contentDisposition: String?,
            mimeType: String?
        ): String {
            if (!contentDisposition.isNullOrBlank()) {
                val utf8Matcher = Pattern.compile(
                    "filename\\*=UTF-8''([^;\\r\\n]+)",
                    Pattern.CASE_INSENSITIVE
                ).matcher(contentDisposition)
                if (utf8Matcher.find()) {
                    val decoded = runCatching {
                        URLDecoder.decode(utf8Matcher.group(1), "UTF-8")
                    }.getOrNull()
                    if (!decoded.isNullOrBlank()) {
                        return FormatUtils.sanitizeFileName(decoded)
                    }
                }

                val matcher = Pattern.compile(
                    "filename=\"?([^\";\\r\\n]+)\"?",
                    Pattern.CASE_INSENSITIVE
                ).matcher(contentDisposition)
                if (matcher.find()) {
                    val raw = matcher.group(1)
                    if (!raw.isNullOrBlank()) {
                        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                        return FormatUtils.sanitizeFileName(decoded)
                    }
                }
            }

            val pathName = runCatching {
                val parsed = URL(url)
                val seg = parsed.path.substringAfterLast('/')
                if (seg.isNotBlank()) URLDecoder.decode(seg, "UTF-8") else ""
            }.getOrDefault("")

            if (pathName.isNotBlank() && pathName.contains('.')) {
                return FormatUtils.sanitizeFileName(pathName)
            }

            val ext = extensionFromMime(mimeType)
            val host = runCatching { URL(url).host.replace("www.", "") }.getOrDefault("download")
            val base = if (pathName.isNotBlank()) pathName else host
            return FormatUtils.sanitizeFileName(
                if (ext.isNotBlank() && !base.endsWith(".$ext", ignoreCase = true)) "$base.$ext" else base
            )
        }

        fun ensureDualAudioOption(
            candidates: List<DownloadCandidate>,
            durationSeconds: Long = 0L
        ): List<DownloadCandidate> {
            if (candidates.isEmpty()) return candidates
            val hasVideo = candidates.any { it.mediaGroup == MediaGroup.VIDEO }
            val hasMusic = candidates.any { it.mediaGroup == MediaGroup.MUSIC }

            var working = candidates
            if (hasVideo && !hasMusic) {
                val bestVideo = candidates
                    .filter { it.mediaGroup == MediaGroup.VIDEO }
                    .sortedWith(
                        compareBy<DownloadCandidate> { it.isHls }
                            .thenByDescending { it.sizeBytes }
                    )
                    .firstOrNull()
                if (bestVideo != null) {
                    val audioName = replaceExtensionWith(bestVideo.fileName, "m4a")
                    val estAudioSize = if (bestVideo.sizeBytes > 0L) {
                        ((bestVideo.sizeBytes * 15L) / 100L).coerceAtLeast(1024L)
                    } else if (durationSeconds > 0L) {
                        (128_000L * durationSeconds) / 8L
                    } else {
                        -1L
                    }
                    val syntheticAudio = DownloadCandidate(
                        url = bestVideo.url,
                        fileName = audioName,
                        mimeType = "audio/mp4",
                        sizeBytes = estAudioSize,
                        referer = bestVideo.referer,
                        userAgent = bestVideo.userAgent,
                        cookie = bestVideo.cookie,
                        qualityLabel = "Audio Only",
                        mediaGroup = MediaGroup.MUSIC,
                        bitrateBps = 128_000L,
                        isHls = bestVideo.isHls,
                        isSizeEstimated = estAudioSize > 0L,
                        extractAudioFromVideo = true
                    )
                    working = candidates + syntheticAudio
                }
            }

            if (working.any { it.convertToMp3 }) return working

            val musicItems = working.filter { it.mediaGroup == MediaGroup.MUSIC }
            val bestM4a = musicItems
                .filter {
                    it.mimeType.equals("audio/mp4", ignoreCase = true) ||
                        it.mimeType.equals("audio/mp4a-latm", ignoreCase = true) ||
                        it.mimeType.equals("audio/aac", ignoreCase = true) ||
                        it.fileName.endsWith(".m4a", ignoreCase = true) ||
                        it.fileName.endsWith(".aac", ignoreCase = true)
                }
                .sortedWith(
                    compareBy<DownloadCandidate> { it.extractAudioFromVideo }
                        .thenByDescending { it.bitrateBps }
                        .thenByDescending { it.sizeBytes }
                )
                .firstOrNull()

            val bestWebmOrOgg = musicItems
                .filter {
                    it.mimeType.contains("webm", ignoreCase = true) ||
                        it.mimeType.contains("opus", ignoreCase = true) ||
                        it.mimeType.contains("ogg", ignoreCase = true) ||
                        it.fileName.endsWith(".webm", ignoreCase = true) ||
                        it.fileName.endsWith(".ogg", ignoreCase = true)
                }
                .sortedWith(
                    compareByDescending<DownloadCandidate> { it.bitrateBps }
                        .thenByDescending { it.sizeBytes }
                )
                .firstOrNull()

            val mp3SourceAudio = bestM4a ?: bestWebmOrOgg ?: return working

            val mp3_128 = buildMp3Candidate(mp3SourceAudio, bitrateKbps = 128, durationSeconds = durationSeconds)
            val mp3_256 = buildMp3Candidate(mp3SourceAudio, bitrateKbps = 256, durationSeconds = durationSeconds)
            val nonMusic = working.filter { it.mediaGroup != MediaGroup.MUSIC }
            return nonMusic + listOf(mp3_128, mp3_256) + musicItems
        }

        private fun buildMp3Candidate(
            sourceAudio: DownloadCandidate,
            bitrateKbps: Int,
            durationSeconds: Long
        ): DownloadCandidate {
            val dotIdx = sourceAudio.fileName.lastIndexOf('.')
            val rawBase = if (dotIdx > 0) sourceAudio.fileName.substring(0, dotIdx) else sourceAudio.fileName
            val cleanBase = rawBase.replace(Regex("_(48|96|128|192|256)K$", RegexOption.IGNORE_CASE), "")
            val mp3Name = FormatUtils.sanitizeFileName("${cleanBase}_${bitrateKbps}K.mp3")

            val estSize = when {
                durationSeconds > 0L -> (bitrateKbps.toLong() * 1000L * durationSeconds) / 8L
                sourceAudio.sizeBytes > 0L -> {
                    val srcKbps = (sourceAudio.bitrateBps / 1000L).takeIf { it > 0L } ?: 128L
                    ((sourceAudio.sizeBytes * bitrateKbps.toLong()) / srcKbps).coerceAtLeast(1024L)
                }
                else -> -1L
            }

            return sourceAudio.copy(
                fileName = mp3Name,
                mimeType = "audio/mpeg",
                sizeBytes = estSize,
                qualityLabel = "MP3 ${bitrateKbps}K",
                mediaGroup = MediaGroup.MUSIC,
                bitrateBps = bitrateKbps.toLong() * 1000L,
                isSizeEstimated = estSize > 0L,
                convertToMp3 = true,
                mp3Bitrate = bitrateKbps
            )
        }

        fun replaceExtensionWith(fileName: String, newExt: String): String {
            val cleanExt = newExt.trimStart('.')
            val dotIdx = fileName.lastIndexOf('.')
            val base = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
            return FormatUtils.sanitizeFileName("$base.$cleanExt")
        }

        fun qualityLabelFromResolution(width: Int, height: Int, fps: Double? = null): String {
            val highFps = (fps ?: 0.0) >= 50.0
            return when {
                height >= 2160 || width >= 3840 -> if (highFps) "4K60 HD" else "4K HD"
                height >= 1440 || width >= 2560 -> if (highFps) "2K60 HD" else "2K HD"
                height >= 1080 || width >= 1920 -> "1080P HD"
                height >= 720 || width >= 1280 -> "720P HD"
                height >= 480 -> "480P"
                height >= 360 -> "360P"
                height >= 240 -> "240P"
                height > 0 -> "144P"
                else -> "Stream"
            }
        }

        private fun extensionFromMime(mimeType: String?): String {
            val clean = mimeType?.substringBefore(";")?.trim()?.lowercase(Locale.ROOT) ?: return ""
            return when (clean) {
                "application/vnd.android.package-archive" -> "apk"
                "application/pdf" -> "pdf"
                "application/zip" -> "zip"
                "application/vnd.rar", "application/x-rar-compressed" -> "rar"
                "application/x-7z-compressed" -> "7z"
                "video/mp4" -> "mp4"
                "video/webm" -> "webm"
                "video/x-matroska" -> "mkv"
                "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "mp4"
                "audio/mpeg" -> "mp3"
                "audio/mp4" -> "m4a"
                "audio/aac" -> "aac"
                "audio/webm" -> "webm"
                "audio/wav", "audio/x-wav" -> "wav"
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
                else -> ""
            }
        }
    }

    suspend fun analyze(
        rawUrl: String,
        onStageChanged: ((String) -> Unit)? = null
    ): Result<FileInfo> = withContext(Dispatchers.IO) {
        try {
            val sanitizedInput = sanitizeRawUrl(rawUrl)
            val unwrapped = unwrapUrl(sanitizedInput)
            if (unwrapped.isBlank() || isDisallowedScheme(unwrapped)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Please enter a valid HTTP or HTTPS URL")
                )
            }

            withContext(Dispatchers.Main) { onStageChanged?.invoke("Analyzing link...") }

            // 1. Route valid YouTube video URLs directly to StreamInfo.getInfo(canonicalUrl)
            NewPipeDownloaderImpl.ensureInitialized()
            val youTubeVideoId = extractYouTubeVideoId(unwrapped)
            if (youTubeVideoId != null) {
                val canonicalUrl = "https://www.youtube.com/watch?v=$youTubeVideoId"
                val npAttempt = runCatching { extractViaNewPipe(canonicalUrl) }
                val npInfo = npAttempt.getOrNull()
                if (npInfo != null && npInfo.candidates.isNotEmpty()) {
                    return@withContext Result.success(npInfo)
                }
                val npErr = npAttempt.exceptionOrNull()?.message
                return@withContext Result.failure(
                    IllegalStateException(
                        if (!npErr.isNullOrBlank()) "YouTube: $npErr"
                        else "YouTube: No downloadable streams returned for this video"
                    )
                )
            }

            if (isIncompleteYouTubeFragment(unwrapped)) {
                return@withContext Result.failure(
                    IllegalStateException("Incomplete YouTube link — please clear the box and paste the full video URL")
                )
            }

            val cleanTargetUrl = unwrapped

            // 2. Route other supported streaming services (SoundCloud, Bandcamp, PeerTube, etc.) via NewPipeExtractor
            val newPipeService = runCatching { NewPipe.getServiceByUrl(cleanTargetUrl) }.getOrNull()
            if (newPipeService != null) {
                val npAttempt = runCatching { extractViaNewPipe(cleanTargetUrl) }
                val npInfo = npAttempt.getOrNull()
                if (npInfo != null && npInfo.candidates.isNotEmpty()) {
                    return@withContext Result.success(npInfo)
                }
            }

            // 2. Dedicated Vimeo Extractor (does not fall through to generic HTML failure)
            val vimeoId = extractVimeoVideoId(cleanTargetUrl)
            if (vimeoId != null) {
                val vimeoInfo = extractVimeoOrThrow(cleanTargetUrl, vimeoId)
                return@withContext Result.success(vimeoInfo)
            }

            // 3. Stage 1: Fast OkHttp3 HEAD + Range/GET inspection
            val stage1Outcome = runStage1(cleanTargetUrl)
            val stage1Result = stage1Outcome.fileInfo
            if (stage1Result != null && stage1Result.candidates.isNotEmpty()) {
                return@withContext Result.success(stage1Result)
            }

            // 4. Stage 2: Headless Off-Screen WebView Network Sniffer Fallback
            val stage2ImageFallback = LinkedHashSet<String>()
            val appCtx = context?.applicationContext
            if (appCtx != null) {
                withContext(Dispatchers.Main) {
                    onStageChanged?.invoke("Scanning page streams...")
                }
                val targetUrl = stage1Result?.sourceUrl ?: unwrapped
                val stage2Result = runStage2WebViewSniffer(
                    appCtx = appCtx,
                    url = targetUrl,
                    fallbackTitle = stage1Result?.title,
                    fallbackThumb = stage1Result?.thumbnailUrl,
                    outImageFallbacks = stage2ImageFallback
                )
                if (stage2Result != null && stage2Result.candidates.isNotEmpty()) {
                    return@withContext Result.success(stage2Result)
                }
            }

            // 5. Image Fallback (when webpage has no video/audio/APK/PDF, e.g., share.google/images)
            val allImageUrls = LinkedHashSet<String>().apply {
                addAll(stage1Outcome.imageFallbackUrls)
                addAll(stage2ImageFallback)
            }.toList()
            if (allImageUrls.isNotEmpty()) {
                val imageInfo = buildImageFallbackResult(
                    sourceUrl = stage1Result?.sourceUrl ?: unwrapped,
                    pageTitle = stage1Result?.title,
                    imageUrls = allImageUrls
                )
                if (imageInfo != null && imageInfo.candidates.isNotEmpty()) {
                    return@withContext Result.success(imageInfo)
                }
            }

            val host = runCatching { URL(cleanTargetUrl).host }.getOrDefault("server")
            val specificMsg = when (val errCode = stage1Outcome.httpErrorCode) {
                401, 403 -> "HTTP $errCode ($host): Access denied — try Cookie Manager login"
                404 -> "HTTP 404 ($host): File or page not found"
                429 -> "HTTP 429 ($host): Rate limited, please try again shortly"
                in 500..599 -> "HTTP $errCode ($host): Server error"
                else -> "No downloadable video, audio, image, or file streams detected on $host"
            }
            Result.failure(IllegalStateException(specificMsg))
        } catch (e: SocketTimeoutException) {
            Result.failure(IllegalStateException("Network timeout while analyzing URL", e))
        } catch (e: InterruptedIOException) {
            Result.failure(IllegalStateException("Network timeout while analyzing URL", e))
        } catch (e: UnknownHostException) {
            Result.failure(IllegalStateException("Cannot reach host: check your internet connection", e))
        } catch (e: ConnectException) {
            Result.failure(IllegalStateException("Connection failed: server refused or offline", e))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // region NewPipeExtractor StreamInfo Extraction

    private suspend fun extractViaNewPipe(url: String): FileInfo? {
        val info = withContext(Dispatchers.IO) { StreamInfo.getInfo(url) }
        val title = info.name?.takeIf { it.isNotBlank() } ?: "Media"
        val cleanTitle = FormatUtils.sanitizeFileName(title)
        val durationSec = info.duration.coerceAtLeast(0L)
        val thumbUrl = info.thumbnails
            .maxByOrNull { it.width.coerceAtLeast(0) * it.height.coerceAtLeast(0) }
            ?.url
            ?: info.thumbnails.lastOrNull()?.url

        val rawAudio = info.audioStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() && !isDisallowedScheme(it.content) }
        val rawMuxedVideo = info.videoStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() && !isDisallowedScheme(it.content) }
        val rawAdaptiveVideo = info.videoOnlyStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() && !isDisallowedScheme(it.content) }

        val resolvedPairs = coroutineScope {
            val audioJobs = rawAudio.map { stream ->
                async(Dispatchers.IO) { mapNewPipeAudio(stream, cleanTitle, durationSec, url) }
            }
            val muxedJobs = rawMuxedVideo.map { stream ->
                async(Dispatchers.IO) {
                    mapNewPipeVideo(stream, cleanTitle, durationSec, url, isVideoOnly = false)
                        ?.let { it to videoCodecPreference(stream) }
                }
            }
            val adaptiveJobs = rawAdaptiveVideo.map { stream ->
                async(Dispatchers.IO) {
                    mapNewPipeVideo(stream, cleanTitle, durationSec, url, isVideoOnly = true)
                        ?.let { it to videoCodecPreference(stream) }
                }
            }
            val allVideo = (muxedJobs.awaitAll() + adaptiveJobs.awaitAll()).filterNotNull()
            val allAudio = audioJobs.awaitAll().filterNotNull()
            allVideo to allAudio
        }

        // Deduplicate video streams: prioritize H.264 MP4 (instant MediaMuxer w/ M4A) over WebM/AV1 per resolution
        val dedupedVideo = resolvedPairs.first
            .sortedWith(
                compareByDescending<Pair<DownloadCandidate, Int>> { !it.first.isVideoOnly }
                    .thenByDescending { it.second }
                    .thenByDescending { it.first.mimeType.equals("video/mp4", ignoreCase = true) }
                    .thenByDescending { it.first.bitrateBps }
            )
            .distinctBy { "${parseQualityRank(it.first.qualityLabel)}_${it.first.isVideoOnly}" }
            .sortedWith(
                compareByDescending<Pair<DownloadCandidate, Int>> { parseQualityRank(it.first.qualityLabel) }
                    .thenByDescending { it.second }
                    .thenByDescending { !it.first.isVideoOnly }
            )
            .map { it.first }

        val dedupedAudio = resolvedPairs.second
            .sortedWith(
                compareByDescending<DownloadCandidate> {
                    it.mimeType.equals("audio/mp4", ignoreCase = true) ||
                        it.fileName.endsWith(".m4a", ignoreCase = true)
                }.thenByDescending { it.bitrateBps }
            )
            .distinctBy { it.qualityLabel }

        val bestM4aAudio = dedupedAudio.firstOrNull {
            it.mimeType.equals("audio/mp4", ignoreCase = true) ||
                it.fileName.endsWith(".m4a", ignoreCase = true)
        }
        val bestWebmAudio = dedupedAudio.firstOrNull {
            it.mimeType.contains("webm", ignoreCase = true) ||
                it.mimeType.contains("opus", ignoreCase = true) ||
                it.fileName.endsWith(".webm", ignoreCase = true)
        }
        val fallbackAudio = dedupedAudio.firstOrNull()

        val pairedVideo = dedupedVideo.map { vid ->
            if (vid.isVideoOnly) {
                val matchingAudio = if (vid.fileName.endsWith(".webm", ignoreCase = true)) {
                    bestWebmAudio ?: fallbackAudio
                } else {
                    bestM4aAudio ?: fallbackAudio
                }
                if (matchingAudio != null) {
                    vid.copy(
                        pairedAudioUrl = matchingAudio.url,
                        isVideoOnly = false
                    )
                } else {
                    vid
                }
            } else {
                vid
            }
        }

        val combined = ensureDualAudioOption(
            candidates = mutableListOf<DownloadCandidate>().apply {
                addAll(pairedVideo)
                addAll(dedupedAudio)
            },
            durationSeconds = durationSec
        )

        if (combined.isEmpty() && !info.hlsUrl.isNullOrBlank() && !isDisallowedScheme(info.hlsUrl)) {
            val hlsInfo = parseHlsPlaylist(
                url = info.hlsUrl,
                referer = url,
                pageTitle = title,
                thumbnailUrl = thumbUrl,
                knownDurationSeconds = durationSec.toDouble().takeIf { it > 0.0 }
            )
            if (hlsInfo != null && hlsInfo.candidates.isNotEmpty()) {
                return hlsInfo.copy(
                    sourceUrl = url,
                    title = title,
                    thumbnailUrl = thumbUrl,
                    durationSeconds = durationSec
                )
            }
        }

        if (combined.isEmpty()) return null
        val primary = combined.first()
        return FileInfo(
            sourceUrl = url,
            title = title,
            thumbnailUrl = thumbUrl,
            durationSeconds = durationSec,
            fileName = primary.fileName,
            sizeBytes = primary.sizeBytes,
            mimeType = primary.mimeType,
            isMediaPage = true,
            candidates = combined
        )
    }

    private fun mapNewPipeAudio(
        stream: AudioStream,
        cleanTitle: String,
        durationSec: Long,
        sourceUrl: String
    ): DownloadCandidate? {
        val streamUrl = stream.content
        if (isYouTubeThumbnailUrl(streamUrl)) return null
        val rawFmt = stream.format?.name?.lowercase(Locale.ROOT).orEmpty()
        val ext = when {
            rawFmt.contains("m4a") || rawFmt.contains("mpeg_4") -> "m4a"
            rawFmt.contains("mp3") -> "mp3"
            rawFmt.contains("opus") || rawFmt.contains("webm") -> "webm"
            else -> stream.format?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"
        }
        val mime = stream.format?.mimeType?.takeIf { it.isNotBlank() }
            ?: FormatUtils.guessMimeType("audio.$ext")
        val kbps = stream.averageBitrate.takeIf { it > 0 }
            ?: (stream.bitrate / 1000).takeIf { it > 0 }
            ?: 128
        val bitrateBps = kbps.toLong() * 1000L
        val kbpsLabel = formatBitrateKbpsLabel(bitrateBps)
        val fmtBadge = if (ext == "m4a") "M4A" else ext.uppercase(Locale.ROOT)
        val itagLen = stream.itagItem?.contentLength ?: -1L
        val clenParam = extractClenParam(streamUrl)
        val headLen = when {
            itagLen > 0L -> itagLen
            clenParam > 0L -> clenParam
            else -> probeUrlMetadata(streamUrl, referer = sourceUrl)?.sizeBytes ?: -1L
        }
        val finalLen = if (headLen > 0L) {
            headLen
        } else if (bitrateBps > 0L && durationSec > 0L) {
            (bitrateBps * durationSec) / 8L
        } else {
            -1L
        }
        val isEst = headLen <= 0L && finalLen > 0L

        return DownloadCandidate(
            url = streamUrl,
            fileName = "${cleanTitle}_$kbpsLabel.$ext",
            mimeType = mime,
            sizeBytes = finalLen,
            referer = sourceUrl,
            qualityLabel = "$fmtBadge $kbpsLabel",
            mediaGroup = MediaGroup.MUSIC,
            bitrateBps = bitrateBps,
            isHls = stream.deliveryMethod == DeliveryMethod.HLS,
            isSizeEstimated = isEst
        )
    }

    private fun mapNewPipeVideo(
        stream: VideoStream,
        cleanTitle: String,
        durationSec: Long,
        sourceUrl: String,
        isVideoOnly: Boolean
    ): DownloadCandidate? {
        val streamUrl = stream.content
        if (isYouTubeThumbnailUrl(streamUrl)) return null
        val ext = stream.format?.suffix?.takeIf { it.isNotBlank() } ?: "mp4"
        val mime = stream.format?.mimeType?.takeIf { it.isNotBlank() }
            ?: FormatUtils.guessMimeType("video.$ext")
        val normalizedRes = normalizeNewPipeResolution(stream)
        val qTag = normalizedRes.replace(" ", "_")
        val bitrateBps = stream.bitrate.toLong()
        val itagLen = stream.itagItem?.contentLength ?: -1L
        val clenParam = extractClenParam(streamUrl)
        val headLen = when {
            itagLen > 0L -> itagLen
            clenParam > 0L -> clenParam
            else -> probeUrlMetadata(streamUrl, referer = sourceUrl)?.sizeBytes ?: -1L
        }
        val finalLen = if (headLen > 0L) {
            headLen
        } else if (bitrateBps > 0L && durationSec > 0L) {
            (bitrateBps * durationSec) / 8L
        } else {
            -1L
        }
        val isEst = headLen <= 0L && finalLen > 0L

        return DownloadCandidate(
            url = streamUrl,
            fileName = "${cleanTitle}_$qTag.$ext",
            mimeType = mime,
            sizeBytes = finalLen,
            referer = sourceUrl,
            qualityLabel = normalizedRes,
            mediaGroup = MediaGroup.VIDEO,
            bitrateBps = bitrateBps,
            isHls = stream.deliveryMethod == DeliveryMethod.HLS,
            isSizeEstimated = isEst,
            isVideoOnly = isVideoOnly
        )
    }

    private fun videoCodecPreference(stream: VideoStream): Int {
        val ext = stream.format?.suffix?.lowercase(Locale.ROOT).orEmpty()
        val codec = stream.codec.orEmpty().lowercase(Locale.ROOT)
        return when {
            ext == "mp4" && (codec.startsWith("avc") || codec.isBlank()) -> 4
            ext == "webm" && (codec.startsWith("vp9") || codec.startsWith("vp09") || codec.startsWith("vp8")) -> 3
            ext == "mp4" -> 2
            else -> 1
        }
    }

    private fun extractClenParam(url: String): Long {
        return Regex("""[?&]clen=(\d+)""").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }

    private fun normalizeNewPipeResolution(stream: VideoStream): String {
        val h = stream.height
        val w = stream.width
        val fps = stream.fps.toDouble().takeIf { it > 0.0 }
        return if (h > 0 || w > 0) {
            qualityLabelFromResolution(w, h, fps)
        } else {
            "Stream"
        }
    }

    // endregion

    private fun parseQualityRank(label: String?): Int {
        val digits = Regex("""(\d+)""").find(label.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return when {
            label?.contains("4K", ignoreCase = true) == true -> 2160
            label?.contains("2K", ignoreCase = true) == true -> 1440
            else -> digits
        }
    }

    // endregion

    // region Vimeo Progressive + HLS Extractor

    private suspend fun extractVimeoOrThrow(sourceUrl: String, videoId: String): FileInfo {
        val directConfigUrl = "https://player.vimeo.com/video/$videoId/config"
        val (directBody, directCode) = fetchVimeoConfigJson(directConfigUrl, referer = "https://vimeo.com/")

        val configBody = if (directBody != null) {
            directBody
        } else {
            // Fallback: fetch vimeo.com/<id> HTML and extract tokenized config_url
            val pageReq = Request.Builder()
                .url(sourceUrl)
                .header("User-Agent", FormatUtils.MOBILE_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            var pageCode: Int? = null
            val html = runCatching {
                client.newCall(pageReq).execute().use { res ->
                    pageCode = res.code
                    if (!res.isSuccessful) return@use null
                    readBodyBounded(res, 2 * 1024 * 1024)
                }
            }.getOrNull()

            val tokenizedConfigUrl = html?.let { extractVimeoConfigUrlFromHtml(it) }
            if (tokenizedConfigUrl != null) {
                val (tokenBody, tokenCode) = fetchVimeoConfigJson(tokenizedConfigUrl, referer = sourceUrl)
                tokenBody ?: throw IllegalStateException(vimeoErrorMessage(tokenCode ?: pageCode))
            } else {
                throw IllegalStateException(vimeoErrorMessage(directCode ?: pageCode))
            }
        }

        val root = runCatching { JsonParser.parseString(configBody).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("Vimeo: Invalid config JSON response")

        val videoObj = root.getAsJsonObject("video")
        val title = videoObj?.get("title")?.asString?.takeIf { it.isNotBlank() } ?: "Vimeo_$videoId"
        val cleanTitle = FormatUtils.sanitizeFileName(title)
        val durationSec = videoObj?.get("duration")?.asLong ?: 0L

        val thumbsObj = videoObj?.getAsJsonObject("thumbs")
        val thumbUrl = thumbsObj?.let { t ->
            t.get("1280")?.asString
                ?: t.get("960")?.asString
                ?: t.get("640")?.asString
                ?: t.get("base")?.asString
                ?: t.entrySet().firstOrNull()?.value?.asString
        }

        val filesObj = root.getAsJsonObject("request")?.getAsJsonObject("files")
            ?: throw IllegalStateException("Vimeo: No downloadable files exposed for this video")

        val candidatesByLabel = LinkedHashMap<String, DownloadCandidate>()

        // 1. Parse progressive MP4 streams
        val progressiveArr = filesObj.getAsJsonArray("progressive")
        if (progressiveArr != null && progressiveArr.size() > 0) {
            val rawItems = progressiveArr.mapNotNull { el ->
                if (!el.isJsonObject) return@mapNotNull null
                val obj = el.asJsonObject
                val mp4Url = obj.get("url")?.asString?.trim().orEmpty()
                if (mp4Url.isBlank() || isDisallowedScheme(mp4Url)) return@mapNotNull null
                val quality = obj.get("quality")?.asString?.uppercase(Locale.ROOT)?.trim().orEmpty()
                    .ifBlank {
                        val h = obj.get("height")?.asInt ?: 0
                        val w = obj.get("width")?.asInt ?: 0
                        qualityLabelFromResolution(w, h)
                    }
                val height = obj.get("height")?.asInt ?: parseQualityRank(quality)
                Triple(mp4Url, quality, height)
            }

            val probedList = coroutineScope {
                rawItems.map { (mp4Url, quality, height) ->
                    async(Dispatchers.IO) {
                        val size = probeUrlMetadata(mp4Url, referer = "https://vimeo.com/")?.sizeBytes ?: -1L
                        DownloadCandidate(
                            url = mp4Url,
                            fileName = "${cleanTitle}_$quality.mp4",
                            mimeType = "video/mp4",
                            sizeBytes = size,
                            referer = "https://vimeo.com/",
                            qualityLabel = quality,
                            mediaGroup = MediaGroup.VIDEO,
                            bitrateBps = height.toLong(),
                            isHls = false
                        )
                    }
                }.awaitAll()
            }
            for (cand in probedList) {
                val rankKey = parseQualityRank(cand.qualityLabel).toString()
                candidatesByLabel[rankKey] = cand
            }
        }

        // 2. Also parse HLS (.m3u8) manifest for additional resolutions (or when progressive is empty)
        val hlsObj = filesObj.getAsJsonObject("hls")
        val defaultCdn = hlsObj?.get("default_cdn")?.asString
        val cdnsObj = hlsObj?.getAsJsonObject("cdns")
        val hlsUrl = if (!defaultCdn.isNullOrBlank()) {
            cdnsObj?.getAsJsonObject(defaultCdn)?.get("url")?.asString
        } else {
            cdnsObj?.entrySet()?.firstOrNull()?.value?.asJsonObject?.get("url")?.asString
        }
        if (!hlsUrl.isNullOrBlank() && !isDisallowedScheme(hlsUrl)) {
            val hlsInfo = parseHlsPlaylist(
                url = hlsUrl,
                referer = "https://vimeo.com/",
                pageTitle = title,
                thumbnailUrl = thumbUrl,
                knownDurationSeconds = durationSec.toDouble().takeIf { it > 0.0 }
            )
            if (hlsInfo != null) {
                for (hlsCand in hlsInfo.candidates) {
                    if (hlsCand.mediaGroup == MediaGroup.MUSIC) {
                        candidatesByLabel["audio_${hlsCand.url}"] = hlsCand
                    } else {
                        val rankKey = parseQualityRank(hlsCand.qualityLabel).toString()
                        // Prefer direct progressive MP4 if same resolution already exists
                        if (!candidatesByLabel.containsKey(rankKey)) {
                            candidatesByLabel[rankKey] = hlsCand
                        }
                    }
                }
            }
        }

        val finalCandidates = ensureDualAudioOption(
            candidatesByLabel.values
                .distinctBy { it.url }
                .sortedWith(
                    compareBy<DownloadCandidate> {
                        if (it.mediaGroup == MediaGroup.VIDEO) 0 else 1
                    }.thenByDescending { parseQualityRank(it.qualityLabel) }
                        .thenByDescending { it.bitrateBps }
                )
        )

        if (finalCandidates.isEmpty()) {
            throw IllegalStateException("Vimeo: No progressive MP4 or HLS streams available")
        }

        val primary = finalCandidates.first()
        return FileInfo(
            sourceUrl = sourceUrl,
            title = title,
            thumbnailUrl = thumbUrl,
            durationSeconds = durationSec,
            fileName = primary.fileName,
            sizeBytes = primary.sizeBytes,
            mimeType = primary.mimeType,
            isMediaPage = true,
            candidates = finalCandidates
        )
    }

    private fun fetchVimeoConfigJson(configUrl: String, referer: String): Pair<String?, Int?> {
        val req = Request.Builder()
            .url(configUrl)
            .header("Referer", referer)
            .header("User-Agent", FormatUtils.MOBILE_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        var code: Int? = null
        val body = runCatching {
            client.newCall(req).execute().use { res ->
                code = res.code
                if (!res.isSuccessful) return@use null
                res.body?.string()
            }
        }.getOrNull()
        return body to code
    }

    private fun extractVimeoConfigUrlFromHtml(html: String): String? {
        val match = Regex(""""config_url"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1) ?: return null
        val unescaped = match
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .trim()
        return unescaped.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun vimeoErrorMessage(httpCode: Int?): String {
        return when (httpCode) {
            404 -> "Vimeo HTTP 404: Video is private or removed"
            403 -> "Vimeo HTTP 403: Video is embed-restricted or private"
            401 -> "Vimeo HTTP 401: Password or login required"
            null -> "Vimeo: Network error while loading video config"
            else -> "Vimeo HTTP $httpCode: Unable to extract video streams"
        }
    }

    // endregion

    // region Stage 1: OkHttp3 Direct / HLS / HTML Analyzer

    private suspend fun runStage1(url: String, depth: Int = 0): Stage1Outcome {
        val probed = probeUrlMetadata(url)

        if (probed != null) {
            val unwrappedResolved = extractImgUrlParam(probed.resolvedUrl)
            if (unwrappedResolved != null && depth < 2) {
                return runStage1(unwrappedResolved, depth + 1)
            }

            val isHls = isHlsUrlOrMime(probed.resolvedUrl, probed.mimeType)
            if (isHls) {
                val hlsInfo = parseHlsPlaylist(probed.resolvedUrl, referer = null, pageTitle = null, thumbnailUrl = null)
                return Stage1Outcome(fileInfo = hlsInfo)
            }

            if (isDirectDownload(probed.fileName, probed.mimeType, probed.contentDisposition)) {
                val mime = FormatUtils.guessMimeType(probed.fileName, probed.mimeType)
                val group = FormatUtils.inferMediaGroup(probed.fileName, mime)
                val extLabel = probed.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
                val quality = when {
                    mime.startsWith("image/") -> extLabel.ifBlank { "Image" }
                    group == MediaGroup.VIDEO -> extLabel.ifBlank { "Video" }
                    group == MediaGroup.MUSIC -> extLabel.ifBlank { "Audio" }
                    else -> extLabel.ifBlank { "File" }
                }
                val candidate = DownloadCandidate(
                    url = probed.resolvedUrl,
                    fileName = probed.fileName,
                    mimeType = mime,
                    sizeBytes = probed.sizeBytes,
                    qualityLabel = quality,
                    mediaGroup = group
                )
                return Stage1Outcome(
                    fileInfo = FileInfo(
                        sourceUrl = probed.resolvedUrl,
                        title = probed.fileName,
                        thumbnailUrl = if (mime.startsWith("image/")) probed.resolvedUrl else null,
                        fileName = probed.fileName,
                        sizeBytes = probed.sizeBytes,
                        mimeType = mime,
                        isMediaPage = false,
                        candidates = ensureDualAudioOption(listOf(candidate))
                    )
                )
            }
        }

        val getResponse = executeRequest(url, method = "GET", rangeHeader = null)

        return getResponse.use { res ->
            if (!res.isSuccessful) {
                return@use Stage1Outcome(fileInfo = null, httpErrorCode = res.code)
            }
            val resolvedUrl = res.request.url.toString()

            val imgParamFromResolved = extractImgUrlParam(resolvedUrl)
            if (imgParamFromResolved != null && depth < 2) {
                return@use runStage1(imgParamFromResolved, depth + 1)
            }

            val contentType = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
            val contentDisposition = res.header("Content-Disposition")
            val contentLength = res.header("Content-Length")?.toLongOrNull() ?: -1L
            val fileName = extractFileNameFromHeaders(resolvedUrl, contentDisposition, contentType)

            if (isHlsUrlOrMime(resolvedUrl, contentType)) {
                val bodyText = readBodyBounded(res, 1024 * 1024)
                val hlsInfo = parseHlsText(resolvedUrl, bodyText, referer = null, pageTitle = null, thumbnailUrl = null)
                return@use Stage1Outcome(fileInfo = hlsInfo)
            }

            if (isDirectDownload(fileName, contentType, contentDisposition) ||
                (!contentType.startsWith("text/html", ignoreCase = true) &&
                    !contentType.startsWith("text/plain", ignoreCase = true))
            ) {
                val mime = FormatUtils.guessMimeType(fileName, contentType)
                val group = FormatUtils.inferMediaGroup(fileName, mime)
                val extLabel = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
                val candidate = DownloadCandidate(
                    url = resolvedUrl,
                    fileName = fileName,
                    mimeType = mime,
                    sizeBytes = contentLength,
                    qualityLabel = extLabel.ifBlank { if (mime.startsWith("image/")) "Image" else "File" },
                    mediaGroup = group
                )
                return@use Stage1Outcome(
                    fileInfo = FileInfo(
                        sourceUrl = resolvedUrl,
                        title = fileName,
                        thumbnailUrl = if (mime.startsWith("image/")) resolvedUrl else null,
                        fileName = fileName,
                        sizeBytes = contentLength,
                        mimeType = mime,
                        isMediaPage = false,
                        candidates = ensureDualAudioOption(listOf(candidate))
                    )
                )
            }

            val html = readBodyBounded(res, 2 * 1024 * 1024)
            if (html.trimStart().startsWith("#EXTM3U")) {
                val hlsInfo = parseHlsText(resolvedUrl, html, referer = null, pageTitle = null, thumbnailUrl = null)
                return@use Stage1Outcome(fileInfo = hlsInfo)
            }

            // Follow meta-refresh redirects (e.g. Google / share.google wrappers)
            val metaRefresh = extractMetaRefreshUrl(resolvedUrl, html)
            if (metaRefresh != null && depth < 2) {
                val unwrappedRefresh = unwrapUrl(metaRefresh)
                if (unwrappedRefresh.isNotBlank() && unwrappedRefresh != resolvedUrl) {
                    return@use runStage1(unwrappedRefresh, depth + 1)
                }
            }

            val pageTitle = extractHtmlTitle(html) ?: fileName
            val thumbUrl = extractOgImage(resolvedUrl, html)
            val rawLinks = extractLinksFromHtml(resolvedUrl, html)
            val imageFallbacks = extractImageCandidatesFromHtml(resolvedUrl, html)

            if (rawLinks.isEmpty()) {
                return@use Stage1Outcome(
                    fileInfo = FileInfo(
                        sourceUrl = resolvedUrl,
                        title = pageTitle,
                        thumbnailUrl = thumbUrl,
                        fileName = pageTitle,
                        sizeBytes = -1L,
                        mimeType = contentType,
                        isMediaPage = true,
                        candidates = emptyList()
                    ),
                    imageFallbackUrls = imageFallbacks
                )
            }

            val candidates = resolveAndExpandCandidates(rawLinks, resolvedUrl, pageTitle)
            val primary = candidates.firstOrNull()
            Stage1Outcome(
                fileInfo = FileInfo(
                    sourceUrl = resolvedUrl,
                    title = pageTitle,
                    thumbnailUrl = thumbUrl,
                    fileName = primary?.fileName ?: pageTitle,
                    sizeBytes = primary?.sizeBytes ?: -1L,
                    mimeType = primary?.mimeType ?: contentType,
                    isMediaPage = true,
                    candidates = candidates
                ),
                imageFallbackUrls = imageFallbacks
            )
        }
    }

    // endregion

    // region Stage 2: Headless Off-Screen WebView Network Sniffer

    private suspend fun runStage2WebViewSniffer(
        appCtx: Context,
        url: String,
        fallbackTitle: String?,
        fallbackThumb: String?,
        outImageFallbacks: MutableSet<String>
    ): FileInfo? {
        val snifferResult = captureViaOffScreenWebView(appCtx, url)
        outImageFallbacks.addAll(snifferResult.imageUrls)

        val combinedUrls = LinkedHashSet<String>()
        combinedUrls.addAll(snifferResult.directUrls)

        if (snifferResult.candidateUrlsToProbe.isNotEmpty()) {
            val contentTypeMatched = coroutineScope {
                snifferResult.candidateUrlsToProbe.take(20).map { candidateUrl ->
                    async(Dispatchers.IO) {
                        val probed = probeUrlMetadata(candidateUrl, referer = url) ?: return@async null
                        if (isDownloadableContentType(probed.mimeType) || isHlsUrlOrMime(probed.resolvedUrl, probed.mimeType)) {
                            probed.resolvedUrl
                        } else {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            combinedUrls.addAll(contentTypeMatched)
        }

        val filteredUrls = combinedUrls.filterNot { isDisallowedScheme(it) }
        if (filteredUrls.isEmpty()) return null

        val title = snifferResult.title?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: "Detected Media"
        val thumb = snifferResult.thumbnailUrl?.takeIf { it.isNotBlank() } ?: fallbackThumb
        val candidates = resolveAndExpandCandidates(filteredUrls, url, title)
        if (candidates.isEmpty()) return null

        val primary = candidates.first()
        return FileInfo(
            sourceUrl = url,
            title = title,
            thumbnailUrl = thumb,
            fileName = primary.fileName,
            sizeBytes = primary.sizeBytes,
            mimeType = primary.mimeType,
            isMediaPage = true,
            candidates = candidates
        )
    }

    private suspend fun buildImageFallbackResult(
        sourceUrl: String,
        pageTitle: String?,
        imageUrls: List<String>
    ): FileInfo? {
        val candidates = coroutineScope {
            imageUrls.filterNot { isDisallowedScheme(it) || isYouTubeThumbnailUrl(it) }.distinct().take(6).map { imgUrl ->
                async(Dispatchers.IO) {
                    val unwrappedImg = extractImgUrlParam(imgUrl) ?: imgUrl
                    val probed = probeUrlMetadata(unwrappedImg, referer = sourceUrl)
                    val finalUrl = probed?.resolvedUrl ?: unwrappedImg
                    val mime = FormatUtils.guessMimeType(
                        probed?.fileName ?: extractFileNameFromHeaders(finalUrl, null, "image/jpeg"),
                        probed?.mimeType
                    )
                    if (!mime.startsWith("image/", ignoreCase = true) &&
                        !finalUrl.matches(Regex(""".*\.(?:jpg|jpeg|png|webp|gif)(?:\?.*)?$""", RegexOption.IGNORE_CASE))
                    ) {
                        return@async null
                    }
                    val fileName = probed?.fileName ?: extractFileNameFromHeaders(finalUrl, null, mime)
                    val extLabel = fileName.substringAfterLast('.', "JPG").uppercase(Locale.ROOT)
                    DownloadCandidate(
                        url = finalUrl,
                        fileName = fileName,
                        mimeType = mime,
                        sizeBytes = probed?.sizeBytes ?: -1L,
                        referer = sourceUrl,
                        qualityLabel = extLabel,
                        mediaGroup = MediaGroup.FILE
                    )
                }
            }.awaitAll().filterNotNull()
        }.distinctBy { it.url }.sortedByDescending { it.sizeBytes }

        if (candidates.isEmpty()) return null
        val primary = candidates.first()
        return FileInfo(
            sourceUrl = sourceUrl,
            title = pageTitle?.takeIf { it.isNotBlank() } ?: primary.fileName,
            thumbnailUrl = primary.url,
            fileName = primary.fileName,
            sizeBytes = primary.sizeBytes,
            mimeType = primary.mimeType,
            isMediaPage = true,
            candidates = candidates
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun captureViaOffScreenWebView(appCtx: Context, url: String): SnifferResult {
        val directCapturedUrls = Collections.synchronizedSet(LinkedHashSet<String>())
        val candidateUrlsToProbe = Collections.synchronizedSet(LinkedHashSet<String>())
        val capturedImageUrls = Collections.synchronizedSet(LinkedHashSet<String>())
        val pageFinishedDeferred = CompletableDeferred<Unit>()
        var extractedTitle: String? = null
        var extractedThumb: String? = null
        var webView: WebView? = null

        try {
            withContext(Dispatchers.Main) {
                val wv = WebView(appCtx)
                webView = wv

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(wv, true)

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString = FormatUtils.MOBILE_USER_AGENT
                    mediaPlaybackRequiresUserGesture = false
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                }

                wv.webChromeClient = WebChromeClient()
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUri = request?.url ?: return super.shouldInterceptRequest(view, request)
                        val reqUrl = reqUri.toString()
                        if (isDisallowedScheme(reqUrl)) {
                            return super.shouldInterceptRequest(view, request)
                        }
                        if (AdBlocker.isAdHost(reqUri.host)) {
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        if (isSniffableMediaUrl(reqUri)) {
                            directCapturedUrls.add(reqUrl)
                        } else if (shouldProbeByContentType(reqUri, request.requestHeaders)) {
                            candidateUrlsToProbe.add(reqUrl)
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        super.onPageFinished(view, finishedUrl)
                        if (!pageFinishedDeferred.isCompleted) {
                            pageFinishedDeferred.complete(Unit)
                        }
                    }
                }

                wv.loadUrl(url)
            }

            withTimeoutOrNull(4000L) {
                pageFinishedDeferred.await()
            }

            withContext(Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.play();}catch(err){}});",
                    null
                )
            }

            val waitDeadline = System.currentTimeMillis() + 6000L
            while (System.currentTimeMillis() < waitDeadline) {
                delay(400L)
                val elapsed = 6000L - (waitDeadline - System.currentTimeMillis())
                if (directCapturedUrls.isNotEmpty() && elapsed >= 1600L) {
                    break
                }
            }

            withContext(Dispatchers.Main) {
                val wv = webView ?: return@withContext
                val jsDone = CompletableDeferred<Unit>()
                val script = """
                    (function() {
                        var urls = [];
                        var els = document.querySelectorAll('video, audio, source');
                        for (var i = 0; i < els.length; i++) {
                            var el = els[i];
                            if (el.currentSrc && !el.currentSrc.startsWith('blob:') && !el.currentSrc.startsWith('data:')) {
                                urls.push(el.currentSrc);
                            }
                            if (el.src && !el.src.startsWith('blob:') && !el.src.startsWith('data:')) {
                                urls.push(el.src);
                            }
                        }
                        var links = document.querySelectorAll('a[href]');
                        for (var j = 0; j < links.length; j++) {
                            var h = links[j].href;
                            if (h && !h.startsWith('blob:') && /\.(mp4|m3u8|webm|mp3|m4a|aac|pdf|apk|zip)(\?|#|$)/i.test(h)) {
                                urls.push(h);
                            }
                        }
                        var ogTitle = document.querySelector('meta[property="og:title"]');
                        var ogImg = document.querySelector('meta[property="og:image"]');
                        var twImg = document.querySelector('meta[name="twitter:image"]');
                        var imgs = Array.prototype.slice.call(document.querySelectorAll('img'));
                        imgs.sort(function(a, b) {
                            return ((b.naturalWidth || 0) * (b.naturalHeight || 0)) - ((a.naturalWidth || 0) * (a.naturalHeight || 0));
                        });
                        var topImgs = [];
                        if (ogImg && ogImg.content) topImgs.push(ogImg.content);
                        if (twImg && twImg.content) topImgs.push(twImg.content);
                        for (var k = 0; k < imgs.length && topImgs.length < 6; k++) {
                            var im = imgs[k];
                            var src = im.currentSrc || im.src || im.getAttribute('data-src') || '';
                            if (src && !src.startsWith('blob:') && !src.startsWith('data:') && !/\.svg(\?|$)/i.test(src)) {
                                if ((im.naturalWidth || 0) >= 120 || (im.width || 0) >= 120 || topImgs.length === 0) {
                                    topImgs.push(src);
                                }
                            }
                        }
                        return JSON.stringify({
                            title: (ogTitle && ogTitle.content) ? ogTitle.content : (document.title || ''),
                            thumb: (ogImg && ogImg.content) ? ogImg.content : (topImgs[0] || ''),
                            urls: urls,
                            images: topImgs
                        });
                    })();
                """.trimIndent()

                wv.evaluateJavascript(script) { rawJson ->
                    runCatching {
                        if (!rawJson.isNullOrBlank() && rawJson != "null") {
                            val unquoted = jsonTokenerUnquote(rawJson)
                            val obj = JSONObject(unquoted)
                            extractedTitle = obj.optString("title").takeIf { it.isNotBlank() }
                            extractedThumb = obj.optString("thumb").takeIf { it.isNotBlank() }
                            val arr: JSONArray? = obj.optJSONArray("urls")
                            if (arr != null) {
                                for (idx in 0 until arr.length()) {
                                    val candidate = arr.optString(idx)
                                    if (!isDisallowedScheme(candidate) &&
                                        (candidate.startsWith("http://") || candidate.startsWith("https://"))
                                    ) {
                                        directCapturedUrls.add(candidate)
                                    }
                                }
                            }
                            val imgArr: JSONArray? = obj.optJSONArray("images")
                            if (imgArr != null) {
                                for (idx in 0 until imgArr.length()) {
                                    val img = imgArr.optString(idx)
                                    if (!isDisallowedScheme(img) &&
                                        (img.startsWith("http://") || img.startsWith("https://"))
                                    ) {
                                        capturedImageUrls.add(img)
                                    }
                                }
                            }
                        }
                    }
                    if (!jsDone.isCompleted) jsDone.complete(Unit)
                }
                withTimeoutOrNull(800L) { jsDone.await() }
            }
        } finally {
            withContext(Dispatchers.Main) {
                webView?.apply {
                    stopLoading()
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    destroy()
                }
                webView = null
            }
        }

        return SnifferResult(
            directUrls = directCapturedUrls.toList().take(25),
            candidateUrlsToProbe = (candidateUrlsToProbe - directCapturedUrls).toList().take(20),
            imageUrls = capturedImageUrls.toList().take(8),
            title = extractedTitle,
            thumbnailUrl = extractedThumb
        )
    }

    private fun shouldProbeByContentType(uri: Uri, headers: Map<String, String>?): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        val ext = path.substringAfterLast('.', "")
        if (ext in STATIC_IGNORED_EXTENSIONS) return false
        val rangeHeader = headers?.entries?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
        if (!rangeHeader.isNullOrBlank()) return true
        val acceptHeader = headers?.entries?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value.orEmpty()
        if (acceptHeader.contains("video", ignoreCase = true) ||
            acceptHeader.contains("audio", ignoreCase = true)
        ) {
            return true
        }
        return ext.isBlank() || ext == "php" || ext == "aspx" ||
            path.contains("stream") || path.contains("media") ||
            path.contains("video") || path.contains("audio") || path.contains("download")
    }

    private fun jsonTokenerUnquote(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            JSONTokener(trimmed).nextValue().toString()
        } else {
            trimmed
        }
    }

    // endregion

    // region Shared Resolution, HLS, and Metadata Helpers

    private suspend fun resolveAndExpandCandidates(
        urls: List<String>,
        referer: String,
        pageTitle: String?
    ): List<DownloadCandidate> = coroutineScope {
        val expanded = Collections.synchronizedList(mutableListOf<DownloadCandidate>())

        urls.filterNot { isDisallowedScheme(it) || isYouTubeThumbnailUrl(it) }.take(20).mapIndexed { index, candidateUrl ->
            async(Dispatchers.IO) {
                if (isHlsUrlOrMime(candidateUrl, null)) {
                    val hlsInfo = parseHlsPlaylist(candidateUrl, referer, pageTitle, null)
                    if (hlsInfo != null && hlsInfo.candidates.isNotEmpty()) {
                        expanded.addAll(hlsInfo.candidates)
                        return@async
                    }
                }

                val defaultName = extractFileNameFromHeaders(candidateUrl, null, null)
                val defaultMime = FormatUtils.guessMimeType(defaultName, null)
                val defaultGroup = FormatUtils.inferMediaGroup(defaultName, defaultMime)
                val extLabel = defaultName.substringAfterLast('.', "").uppercase(Locale.ROOT)

                val probed = if (index < 10) probeUrlMetadata(candidateUrl, referer) else null
                if (probed != null) {
                    if (isHlsUrlOrMime(probed.resolvedUrl, probed.mimeType)) {
                        val hlsInfo = parseHlsPlaylist(probed.resolvedUrl, referer, pageTitle, null)
                        if (hlsInfo != null && hlsInfo.candidates.isNotEmpty()) {
                            expanded.addAll(hlsInfo.candidates)
                            return@async
                        }
                    }
                    if (!isDirectDownload(probed.fileName, probed.mimeType, probed.contentDisposition) &&
                        !isDownloadableContentType(probed.mimeType)
                    ) {
                        return@async
                    }
                    val mime = FormatUtils.guessMimeType(probed.fileName, probed.mimeType)
                    val group = FormatUtils.inferMediaGroup(probed.fileName, mime)
                    val label = probed.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
                    expanded.add(
                        DownloadCandidate(
                            url = probed.resolvedUrl,
                            fileName = probed.fileName,
                            mimeType = mime,
                            sizeBytes = probed.sizeBytes,
                            referer = referer,
                            qualityLabel = label.ifBlank { "File" },
                            mediaGroup = group
                        )
                    )
                } else if (isSniffableMediaUrl(Uri.parse(candidateUrl))) {
                    expanded.add(
                        DownloadCandidate(
                            url = candidateUrl,
                            fileName = defaultName,
                            mimeType = defaultMime,
                            sizeBytes = -1L,
                            referer = referer,
                            qualityLabel = extLabel.ifBlank { "File" },
                            mediaGroup = defaultGroup
                        )
                    )
                }
            }
        }.awaitAll()

        ensureDualAudioOption(
            expanded
                .distinctBy { it.url }
                .sortedWith(
                    compareBy<DownloadCandidate> {
                        when (it.mediaGroup) {
                            MediaGroup.VIDEO -> 0
                            MediaGroup.MUSIC -> 1
                            MediaGroup.FILE -> 2
                        }
                    }.thenByDescending { it.bitrateBps }
                        .thenByDescending { it.sizeBytes }
                )
        )
    }

    private fun probeUrlMetadata(url: String, referer: String? = null): ProbedMetadata? {
        if (isDisallowedScheme(url)) return null

        val headRes = runCatching { executeRequest(url, method = "HEAD", rangeHeader = null, referer = referer) }
            .getOrNull()
        if (headRes != null) {
            headRes.use { res ->
                if (res.isSuccessful) {
                    val ct = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
                    val cl = res.header("Content-Length")?.toLongOrNull() ?: -1L
                    val cd = res.header("Content-Disposition")
                    val resolved = res.request.url.toString()
                    val name = extractFileNameFromHeaders(resolved, cd, ct)
                    if (cl > 0L || isDownloadableContentType(ct) || !ct.startsWith("text/html", ignoreCase = true)) {
                        return ProbedMetadata(resolved, name, ct, cl, cd)
                    }
                }
            }
        }

        val rangeRes = runCatching {
            executeRequest(url, method = "GET", rangeHeader = "bytes=0-0", referer = referer)
        }.getOrNull() ?: return null

        return rangeRes.use { res ->
            if (!res.isSuccessful && res.code != 206) return@use null
            val ct = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
            val cd = res.header("Content-Disposition")
            val resolved = res.request.url.toString()
            val name = extractFileNameFromHeaders(resolved, cd, ct)

            val contentRange = res.header("Content-Range")
            val totalFromRange = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
            val contentLength = if (res.code == 206) {
                totalFromRange
            } else {
                res.header("Content-Length")?.toLongOrNull() ?: totalFromRange
            }
            ProbedMetadata(resolved, name, ct, contentLength, cd)
        }
    }

    private fun parseHlsPlaylist(
        url: String,
        referer: String?,
        pageTitle: String?,
        thumbnailUrl: String?,
        knownDurationSeconds: Double? = null
    ): FileInfo? {
        val res = runCatching { executeRequest(url, method = "GET", rangeHeader = null, referer = referer) }
            .getOrNull() ?: return null
        return res.use { response ->
            if (!response.isSuccessful) return@use null
            val bodyText = readBodyBounded(response, 1024 * 1024)
            parseHlsText(
                playlistUrl = response.request.url.toString(),
                text = bodyText,
                referer = referer,
                pageTitle = pageTitle,
                thumbnailUrl = thumbnailUrl,
                knownDurationSeconds = knownDurationSeconds
            )
        }
    }

    private fun parseHlsText(
        playlistUrl: String,
        text: String,
        referer: String?,
        pageTitle: String?,
        thumbnailUrl: String?,
        knownDurationSeconds: Double? = null
    ): FileInfo? {
        if (!text.contains("#EXTM3U")) return null

        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val baseTitle = FormatUtils.sanitizeFileName(
            pageTitle?.takeIf { it.isNotBlank() }
                ?: extractFileNameFromHeaders(playlistUrl, null, "video/mp4")
                    .removeSuffix(".m3u8")
                    .removeSuffix(".M3U8")
        )

        val candidates = mutableListOf<DownloadCandidate>()
        var durationSeconds: Double? = knownDurationSeconds

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO", ignoreCase = true)) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                val nameMatch = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1)
                if (!uriMatch.isNullOrBlank()) {
                    val resolvedAudio = resolveRelativeUrl(playlistUrl, uriMatch)
                    if (resolvedAudio != null) {
                        val trackLabel = if (!nameMatch.isNullOrBlank()) "Audio ($nameMatch)" else "Audio Track"
                        candidates.add(
                            DownloadCandidate(
                                url = resolvedAudio,
                                fileName = "${baseTitle}_audio.m4a",
                                mimeType = "audio/mp4",
                                sizeBytes = -1L,
                                referer = referer,
                                qualityLabel = trackLabel,
                                mediaGroup = MediaGroup.MUSIC,
                                isHls = true
                            )
                        )
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.substringAfter("#EXT-X-STREAM-INF:")
                val bandwidth = Regex("""BANDWIDTH=(\d+)""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""").find(attrs)
                val width = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val fps = Regex("""FRAME-RATE=([\d.]+)""").find(attrs)?.groupValues?.get(1)?.toDoubleOrNull()

                var nextUri: String? = null
                var j = i + 1
                while (j < lines.size) {
                    if (!lines[j].startsWith("#")) {
                        nextUri = lines[j]
                        break
                    }
                    j++
                }

                if (!nextUri.isNullOrBlank()) {
                    val resolvedVariant = resolveRelativeUrl(playlistUrl, nextUri)
                    if (resolvedVariant != null) {
                        if (durationSeconds == null) {
                            durationSeconds = fetchHlsDurationSeconds(resolvedVariant, referer)
                        }
                        val estBytes = if (bandwidth > 0 && (durationSeconds ?: 0.0) > 0.0) {
                            ((bandwidth / 8.0) * durationSeconds!!).toLong()
                        } else {
                            -1L
                        }
                        val qLabel = qualityLabelFromResolution(width, height, fps)
                        val cleanTag = qLabel.replace(" ", "_").lowercase(Locale.ROOT)
                        candidates.add(
                            DownloadCandidate(
                                url = resolvedVariant,
                                fileName = "${baseTitle}_$cleanTag.mp4",
                                mimeType = "video/mp4",
                                sizeBytes = estBytes,
                                referer = referer,
                                qualityLabel = qLabel,
                                mediaGroup = MediaGroup.VIDEO,
                                bitrateBps = bandwidth,
                                isHls = true,
                                isSizeEstimated = estBytes > 0L
                            )
                        )
                    }
                    i = j
                }
            }
            i++
        }

        if (candidates.isEmpty() && text.contains("#EXTINF:")) {
            val totalSec = sumExtInfDurations(lines)
            candidates.add(
                DownloadCandidate(
                    url = playlistUrl,
                    fileName = if (baseTitle.endsWith(".mp4", ignoreCase = true)) baseTitle else "$baseTitle.mp4",
                    mimeType = "video/mp4",
                    sizeBytes = -1L,
                    referer = referer,
                    qualityLabel = "HLS Video",
                    mediaGroup = MediaGroup.VIDEO,
                    isHls = true
                )
            )
            durationSeconds = totalSec
        }

        if (candidates.isEmpty()) return null

        val sorted = ensureDualAudioOption(
            candidates = candidates.distinctBy { it.url }.sortedByDescending { it.bitrateBps },
            durationSeconds = (durationSeconds ?: 0.0).toLong()
        )
        val primary = sorted.first()
        return FileInfo(
            sourceUrl = playlistUrl,
            title = baseTitle,
            thumbnailUrl = thumbnailUrl,
            durationSeconds = (durationSeconds ?: 0.0).toLong(),
            fileName = primary.fileName,
            sizeBytes = primary.sizeBytes,
            mimeType = primary.mimeType,
            isMediaPage = true,
            candidates = sorted
        )
    }

    private fun fetchHlsDurationSeconds(mediaPlaylistUrl: String, referer: String?): Double {
        val res = runCatching {
            executeRequest(mediaPlaylistUrl, method = "GET", rangeHeader = null, referer = referer)
        }.getOrNull() ?: return 0.0
        return res.use { response ->
            if (!response.isSuccessful) return@use 0.0
            val text = readBodyBounded(response, 512 * 1024)
            sumExtInfDurations(text.lines())
        }
    }

    private fun sumExtInfDurations(lines: List<String>): Double {
        var sum = 0.0
        val regex = Regex("""#EXTINF:\s*([\d.]+)""")
        for (line in lines) {
            val m = regex.find(line)
            if (m != null) {
                sum += m.groupValues[1].toDoubleOrNull() ?: 0.0
            }
        }
        return sum
    }

    private fun executeRequest(
        url: String,
        method: String,
        rangeHeader: String?,
        referer: String? = null
    ): Response {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", FormatUtils.MOBILE_USER_AGENT)
            .header("Accept", "*/*")

        if (!referer.isNullOrBlank()) {
            builder.header("Referer", referer)
        }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            builder.header("Cookie", cookie)
        }

        if (method == "HEAD") builder.head() else builder.get()
        return client.newCall(builder.build()).execute()
    }

    private fun isHlsUrlOrMime(url: String, mimeType: String?): Boolean {
        val lowerMime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        val path = runCatching { URL(url).path.lowercase(Locale.ROOT) }.getOrDefault(url.lowercase(Locale.ROOT))
        return lowerMime == "application/vnd.apple.mpegurl" ||
            lowerMime == "application/x-mpegurl" ||
            path.endsWith(".m3u8") ||
            url.contains(".m3u8?", ignoreCase = true)
    }

    private fun isSniffableMediaUrl(uri: Uri): Boolean {
        if (isDisallowedScheme(uri.toString())) return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        val full = uri.toString().lowercase(Locale.ROOT)
        return SNIFF_EXTENSIONS.any { ext ->
            path.endsWith(".$ext") || full.contains(".$ext?")
        }
    }

    private fun isDirectDownload(
        fileName: String,
        contentType: String,
        contentDisposition: String?
    ): Boolean {
        if (!contentDisposition.isNullOrBlank() &&
            contentDisposition.contains("attachment", ignoreCase = true)
        ) {
            return true
        }
        if (isDownloadableContentType(contentType)) {
            return true
        }
        if (contentType.startsWith("image/", ignoreCase = true)) {
            return true
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in DIRECT_EXTENSIONS
    }

    private fun readBodyBounded(response: Response, maxBytes: Int): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(maxBytes.toLong())
        val buffer = source.buffer
        val bytesToRead = minOf(buffer.size, maxBytes.toLong())
        return buffer.clone().readUtf8(bytesToRead)
    }

    private fun extractHtmlTitle(html: String): String? {
        val ogTitle = Regex(
            """<meta[^>]*property=["']og:title["'][^>]*content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)?.trim()
        if (!ogTitle.isNullOrBlank()) return ogTitle

        val titleTag = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim()
        return titleTag?.takeIf { it.isNotBlank() }
    }

    private fun extractMetaRefreshUrl(baseUrl: String, html: String): String? {
        val raw = Regex(
            """<meta[^>]*http-equiv=["']refresh["'][^>]*content=["'][^"']*url=([^"';>\s]+)[^"']*["']""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1) ?: return null
        return resolveRelativeUrl(baseUrl, raw)
    }

    private fun extractImageCandidatesFromHtml(baseUrl: String, html: String): List<String> {
        val images = LinkedHashSet<String>()

        fun addImg(raw: String?) {
            if (raw.isNullOrBlank()) return
            val resolved = resolveRelativeUrl(baseUrl, raw) ?: return
            val lower = resolved.lowercase(Locale.ROOT)
            if (lower.endsWith(".svg") || lower.contains(".svg?") || lower.contains("favicon")) return
            if (!AdBlocker.isAdHost(runCatching { URL(resolved).host }.getOrNull())) {
                images.add(resolved)
            }
        }

        addImg(extractOgImage(baseUrl, html))

        Regex("""<link[^>]*rel=["']image_src["'][^>]*href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { addImg(it.groupValues[1]) }

        Regex("""<img[^>]*?\b(?:data-src|src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .take(12)
            .forEach { addImg(it.groupValues[1]) }

        return images.toList().take(6)
    }

    private fun extractOgImage(baseUrl: String, html: String): String? {
        val raw = Regex(
            """<meta[^>]*property=["']og:image["'][^>]*content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)
            ?: Regex(
                """<meta[^>]*name=["']twitter:image["'][^>]*content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.get(1)
        return raw?.let { resolveRelativeUrl(baseUrl, it) }
    }

    private fun resolveRelativeUrl(baseUrl: String, raw: String): String? {
        val unescaped = raw.replace("\\/", "/").replace("&amp;", "&").trim()
        if (unescaped.isBlank() || isDisallowedScheme(unescaped)) return null
        val resolved = runCatching { URL(URL(baseUrl), unescaped).toString() }.getOrNull() ?: return null
        return if (resolved.startsWith("http://") || resolved.startsWith("https://")) resolved else null
    }

    private fun extractLinksFromHtml(baseUrl: String, html: String): List<String> {
        val found = LinkedHashSet<String>()

        fun addCandidate(raw: String) {
            val resolved = resolveRelativeUrl(baseUrl, raw) ?: return
            if (!AdBlocker.isAdHost(runCatching { URL(resolved).host }.getOrNull())) {
                found.add(resolved)
            }
        }

        val tagRegex = Regex(
            """<(?:video|audio|source)[^>]*?\bsrc\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        tagRegex.findAll(html).forEach { addCandidate(it.groupValues[1]) }

        val hrefRegex = Regex(
            """<a[^>]*?\bhref\s*=\s*["']([^"']+\.(?:mp4|m3u8|webm|mkv|mp3|m4a|aac|wav|pdf|apk|zip|rar|7z|docx)(?:\?[^"']*)?)["']""",
            RegexOption.IGNORE_CASE
        )
        hrefRegex.findAll(html).forEach { addCandidate(it.groupValues[1]) }

        val rawUrlRegex = Regex(
            """(https?:(?:\\/|/){2}[^\s"'<>\\]+?\.(?:mp4|m3u8|webm|mp3|m4a|pdf|apk|zip)(?:\?[^\s"'<>\\]*)?)""",
            RegexOption.IGNORE_CASE
        )
        rawUrlRegex.findAll(html).forEach { addCandidate(it.groupValues[1]) }

        return found.filter { link ->
            !isDisallowedScheme(link) && SNIFF_EXTENSIONS.any { ext ->
                val path = runCatching { URL(link).path.lowercase(Locale.ROOT) }.getOrDefault(link.lowercase(Locale.ROOT))
                path.endsWith(".$ext") || link.contains(".$ext?", ignoreCase = true)
            }
        }.take(20)
    }

    // endregion
}
