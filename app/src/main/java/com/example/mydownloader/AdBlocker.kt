package com.example.mydownloader

import java.util.Locale

object AdBlocker {

    private val AD_HOSTS = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "admob.com",
        "ads.yahoo.com",
        "adnxs.com",
        "taboola.com",
        "outbrain.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "adsterra.com",
        "mgid.com",
        "revcontent.com",
        "criteo.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "amazon-adsystem.com",
        "scorecardresearch.com",
        "zedo.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky.net",
        "adsafeprotected.com",
        "moatads.com",
        "monetag.com",
        "onclickalgo.com",
        "highperformanceformat.com",
        "bonuscaf.com",
        "bonuscasf.com",
        "1xbet.com",
        "1xbet.mobi",
        "1x-bet.com",
        "pushame.com",
        "realsrv.com",
        "a-ads.com",
        "hilltopads.net",
        "bidvertiser.com",
        "clickadu.com",
        "adcash.com",
        "richpush.co",
        "notix.io",
        "propu.sh",
        "shorte.st",
        "ouo.io",
        "adf.ly"
    )

    private val AD_HOST_TOKENS = listOf(
        "doubleclick",
        "googlesyndication",
        "googleadservices",
        "adsterra",
        "popads",
        "popcash",
        "propellerads",
        "exoclick",
        "monetag",
        "trafficjunky",
        "onclickalgo",
        "highperformanceformat",
        "bonuscaf",
        "bonuscasf",
        "1xbet",
        "clickadu",
        "hilltopads",
        "propu.sh",
        "inpagepush",
        "vignette"
    )

    private val COSMETIC_WHITELIST_HOSTS = setOf(
        "google.com",
        "google.co.in",
        "gstatic.com",
        "googleapis.com",
        "search.brave.com",
        "duckduckgo.com",
        "bing.com",
        "ecosia.org",
        "search.yahoo.com",
        "youtube.com",
        "youtu.be",
        "github.com",
        "archive.org"
    )

    private val TRUSTED_FILE_CDN_HOSTS = setOf(
        "cloudflarestorage.com",
        "googleapis.com",
        "googleusercontent.com",
        "github.com",
        "githubusercontent.com",
        "archive.org",
        "mediafire.com",
        "vimeo.com",
        "youtube.com",
        "youtu.be",
        "dropbox.com",
        "drive.google.com",
        "docs.google.com",
        "sourceforge.net"
    )

    private val DIRECT_FILE_EXTENSIONS = listOf(
        ".mp4", ".mkv", ".webm", ".m3u8",
        ".mp3", ".m4a", ".aac", ".wav",
        ".apk", ".pdf", ".zip", ".rar", ".7z",
        ".jpg", ".jpeg", ".png", ".webp", ".gif"
    )

    fun isAdHost(host: String?): Boolean {
        val normalized = host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (normalized.isBlank()) return false
        if (isCosmeticWhitelistedHost(normalized)) return false
        if (AD_HOSTS.any { ad -> normalized == ad || normalized.endsWith(".$ad") }) {
            return true
        }
        return AD_HOST_TOKENS.any { token -> normalized.contains(token) }
    }

    fun isCosmeticWhitelistedHost(host: String?): Boolean {
        val normalized = host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (normalized.isBlank()) return false
        if (normalized.startsWith("google.") || normalized.contains(".google.")) {
            return true
        }
        return COSMETIC_WHITELIST_HOSTS.any { trusted ->
            normalized == trusted || normalized.endsWith(".$trusted")
        }
    }

    fun isTrustedFileOrCdnHost(host: String?): Boolean {
        val normalized = host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (normalized.isBlank()) return false
        return TRUSTED_FILE_CDN_HOSTS.any { trusted ->
            normalized == trusted || normalized.endsWith(".$trusted")
        }
    }

    fun isSearchEngineHost(host: String?): Boolean {
        val normalized = host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return normalized.contains("google.") ||
            normalized == "search.brave.com" ||
            normalized.endsWith(".brave.com") ||
            normalized == "duckduckgo.com" ||
            normalized.endsWith(".duckduckgo.com") ||
            normalized == "bing.com" ||
            normalized.endsWith(".bing.com") ||
            normalized == "ecosia.org" ||
            normalized.endsWith(".ecosia.org") ||
            normalized == "search.yahoo.com" ||
            normalized.endsWith(".search.yahoo.com")
    }

    fun isSameSite(hostA: String?, hostB: String?): Boolean {
        val a = registrableBase(hostA)
        val b = registrableBase(hostB)
        return a.isNotBlank() && a == b
    }

    fun isDirectMediaOrArchiveUrl(url: String): Boolean {
        val lowerPath = runCatching { java.net.URL(url).path.lowercase(Locale.ROOT) }
            .getOrDefault(url.lowercase(Locale.ROOT))
        return DIRECT_FILE_EXTENSIONS.any { ext ->
            lowerPath.endsWith(ext) || url.contains("$ext?", ignoreCase = true)
        }
    }

    private fun registrableBase(host: String?): String {
        val parts = host?.lowercase(Locale.ROOT)?.trim()?.split(".")?.filter { it.isNotBlank() }.orEmpty()
        return if (parts.size >= 2) {
            "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        } else {
            parts.firstOrNull().orEmpty()
        }
    }
}
