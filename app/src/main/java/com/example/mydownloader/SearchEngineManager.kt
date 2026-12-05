package com.example.mydownloader

import android.content.Context
import android.webkit.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

enum class UniversalSafeSearch(
    val prefValue: String,
    val displayName: String
) {
    OFF("off", "Off"),
    MODERATE("moderate", "Moderate"),
    STRICT("strict", "Strict");

    companion object {
        fun fromRaw(raw: String?): UniversalSafeSearch? {
            return when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "off", "-2", "0", "p" -> OFF
                "moderate", "blur", "images", "demote", "-1", "1_moderate", "i" -> MODERATE
                "strict", "filter", "active", "on", "high", "2", "r" -> STRICT
                else -> null
            }
        }
    }
}

enum class SearchEngine(
    val id: String,
    val displayName: String,
    val homeUrl: String,
    val searchTemplate: String,
    val iconRes: Int,
    val safeParamName: String
) {
    GOOGLE(
        id = "google",
        displayName = "Google",
        homeUrl = "https://www.google.com",
        searchTemplate = "https://www.google.com/search?q=%s",
        iconRes = R.drawable.ic_engine_google,
        safeParamName = "safe"
    ),
    BRAVE(
        id = "brave",
        displayName = "Brave Search",
        homeUrl = "https://search.brave.com",
        searchTemplate = "https://search.brave.com/search?q=%s",
        iconRes = R.drawable.ic_engine_brave,
        safeParamName = "safesearch"
    ),
    DUCKDUCKGO(
        id = "duckduckgo",
        displayName = "DuckDuckGo",
        homeUrl = "https://duckduckgo.com",
        searchTemplate = "https://duckduckgo.com/?q=%s",
        iconRes = R.drawable.ic_engine_ddg,
        safeParamName = "kp"
    ),
    BING(
        id = "bing",
        displayName = "Bing",
        homeUrl = "https://www.bing.com",
        searchTemplate = "https://www.bing.com/search?q=%s",
        iconRes = R.drawable.ic_engine_bing,
        safeParamName = "adlt"
    ),
    ECOSIA(
        id = "ecosia",
        displayName = "Ecosia",
        homeUrl = "https://www.ecosia.org",
        searchTemplate = "https://www.ecosia.org/search?q=%s",
        iconRes = R.drawable.ic_engine_ecosia,
        safeParamName = "safesearch"
    ),
    YAHOO(
        id = "yahoo",
        displayName = "Yahoo",
        homeUrl = "https://search.yahoo.com",
        searchTemplate = "https://search.yahoo.com/search?p=%s",
        iconRes = R.drawable.ic_engine_yahoo,
        safeParamName = "vm"
    );

    companion object {
        fun fromId(id: String?): SearchEngine {
            return values().firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: GOOGLE
        }
    }
}

object SearchEngineManager {

    private val GOOGLE_SEARCH_HOST_REGEX =
        Regex("^([a-z0-9-]+\\.)*google\\.(com|co\\.[a-z]{2}|com\\.[a-z]{2}|[a-z]{2})$")

    fun allEngines(): List<SearchEngine> = SearchEngine.values().toList()

    fun getSelectedEngine(context: Context): SearchEngine {
        return SearchEngine.fromId(AppPreferences.getSearchEngine(context))
    }

    fun setSelectedEngine(context: Context, engine: SearchEngine) {
        AppPreferences.setSearchEngine(context, engine.id)
        AppPreferences.setSearchEngineChosen(context, true)
    }

    fun getUniversalSafeSearch(context: Context): UniversalSafeSearch {
        return AppPreferences.getUniversalSafeSearch(context)
    }

    fun setUniversalSafeSearch(
        context: Context,
        mode: UniversalSafeSearch,
        applyCookies: Boolean = true
    ) {
        AppPreferences.setUniversalSafeSearch(context, mode)
        if (applyCookies) {
            applyAllEngineSafeSearchCookies(mode)
        }
    }

    fun getSafeParamValue(engine: SearchEngine, mode: UniversalSafeSearch): String {
        return when (engine) {
            SearchEngine.GOOGLE -> when (mode) {
                UniversalSafeSearch.OFF -> "off"
                UniversalSafeSearch.MODERATE -> "images"
                UniversalSafeSearch.STRICT -> "active"
            }
            SearchEngine.DUCKDUCKGO -> when (mode) {
                UniversalSafeSearch.OFF -> "-2"
                UniversalSafeSearch.MODERATE -> "-1"
                UniversalSafeSearch.STRICT -> "1"
            }
            SearchEngine.BING -> when (mode) {
                UniversalSafeSearch.OFF -> "off"
                UniversalSafeSearch.MODERATE -> "demote"
                UniversalSafeSearch.STRICT -> "strict"
            }
            SearchEngine.BRAVE -> when (mode) {
                UniversalSafeSearch.OFF -> "off"
                UniversalSafeSearch.MODERATE -> "moderate"
                UniversalSafeSearch.STRICT -> "strict"
            }
            SearchEngine.ECOSIA -> when (mode) {
                UniversalSafeSearch.OFF -> "0"
                UniversalSafeSearch.MODERATE -> "1"
                UniversalSafeSearch.STRICT -> "2"
            }
            SearchEngine.YAHOO -> when (mode) {
                UniversalSafeSearch.OFF -> "p"
                UniversalSafeSearch.MODERATE -> "i"
                UniversalSafeSearch.STRICT -> "r"
            }
        }
    }

    fun buildHomeUrl(engine: SearchEngine, mode: UniversalSafeSearch?): String {
        if (mode == null || engine == SearchEngine.GOOGLE) {
            return engine.homeUrl
        }
        val paramValue = getSafeParamValue(engine, mode)
        return "${engine.homeUrl}/?${engine.safeParamName}=$paramValue"
    }

    fun buildSearchUrl(engine: SearchEngine, query: String, mode: UniversalSafeSearch?): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val base = engine.searchTemplate.replace("%s", encoded)
        return if (mode != null) {
            enforceSafeSearchOnUrl(base, mode)
        } else {
            base
        }
    }

    fun isGoogleDomain(host: String?): Boolean {
        val h = host?.lowercase(Locale.ROOT)?.trim()?.trimEnd('.') ?: return false
        if (h.isBlank()) return false
        if (GOOGLE_SEARCH_HOST_REGEX.matches(h)) return true
        return h == "gstatic.com" ||
            h.endsWith(".gstatic.com") ||
            h == "googleapis.com" ||
            h.endsWith(".googleapis.com")
    }

    fun detectEngineForHost(host: String?): SearchEngine? {
        val h = host?.lowercase(Locale.ROOT)?.trim()?.trimEnd('.') ?: return null
        if (h.isBlank()) return null
        return when {
            GOOGLE_SEARCH_HOST_REGEX.matches(h) -> SearchEngine.GOOGLE
            h == "search.brave.com" || h.endsWith(".brave.com") -> SearchEngine.BRAVE
            h == "duckduckgo.com" || h.endsWith(".duckduckgo.com") -> SearchEngine.DUCKDUCKGO
            h == "bing.com" || h.endsWith(".bing.com") -> SearchEngine.BING
            h == "ecosia.org" || h.endsWith(".ecosia.org") -> SearchEngine.ECOSIA
            h == "search.yahoo.com" || h.endsWith(".search.yahoo.com") -> SearchEngine.YAHOO
            else -> null
        }
    }

    fun isSupportedSearchHost(host: String?): Boolean {
        return detectEngineForHost(host) != null || isGoogleDomain(host)
    }

    fun isSearchResultOrQueryUrl(engine: SearchEngine, parsed: URI): Boolean {
        val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
        val rawQuery = parsed.rawQuery
        return when (engine) {
            SearchEngine.GOOGLE -> path == "/search" || path == "/search/"
            SearchEngine.BRAVE -> path == "/search" || path == "/search/" ||
                path == "/images" || path == "/videos" || path == "/news"
            SearchEngine.DUCKDUCKGO -> hasQueryKey(rawQuery, "q")
            SearchEngine.BING -> path == "/search" || path == "/search/" ||
                path == "/images/search" || path == "/videos/search" || path == "/news/search"
            SearchEngine.ECOSIA -> path == "/search" || path == "/search/" ||
                path.startsWith("/images") || path.startsWith("/videos") || path.startsWith("/news")
            SearchEngine.YAHOO -> path.startsWith("/search") || hasQueryKey(rawQuery, "p")
        }
    }

    fun enforceSafeSearchOnUrl(url: String, mode: UniversalSafeSearch?): String {
        if (mode == null || url.isBlank()) return url
        val parsed = runCatching { URI(url) }.getOrNull() ?: return url
        val engine = detectEngineForHost(parsed.host) ?: return url
        if (!isSearchResultOrQueryUrl(engine, parsed)) return url

        return setOrReplaceQueryParam(
            url = url,
            paramName = engine.safeParamName,
            paramValue = getSafeParamValue(engine, mode)
        )
    }

    fun extractSafeSearchLoopKey(url: String): String? {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return null
        val engine = detectEngineForHost(parsed.host) ?: return null
        val qParam = getQueryParam(parsed.rawQuery, if (engine == SearchEngine.YAHOO) "p" else "q").orEmpty()
        val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
        return "${engine.id}|$path|$qParam"
    }

    fun detectSafeSearchChangeFromGoogleUrl(url: String?): UniversalSafeSearch? {
        if (url.isNullOrBlank()) return null
        val parsed = runCatching { URI(url) }.getOrNull() ?: return null
        if (!isGoogleDomain(parsed.host)) return null
        val rawQuery = parsed.rawQuery ?: return null
        val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
        val isPrefsPath = path.startsWith("/safesearch") ||
            path.startsWith("/setprefs") ||
            path.startsWith("/preferences")

        var detected: UniversalSafeSearch? = null
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            val key = (if (eqIdx >= 0) pair.substring(0, eqIdx) else pair).lowercase(Locale.ROOT)
            val value = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            if (key == "safeui") {
                UniversalSafeSearch.fromRaw(value)?.let { return it }
            } else if (key == "safe" && isPrefsPath) {
                detected = UniversalSafeSearch.fromRaw(value) ?: detected
            }
        }
        return detected
    }

    fun buildGooglePrefCookieHeader(existingCookies: String?, mode: UniversalSafeSearch): String {
        val f2Flag = when (mode) {
            UniversalSafeSearch.OFF -> "f2=8000000"
            UniversalSafeSearch.MODERATE -> "f2=4000000"
            UniversalSafeSearch.STRICT -> "f2=1000000"
        }
        return "PREF=${mergeAmpersandCookieFlag(existingCookies, "PREF", "f2", f2Flag)}; path=/; Secure"
    }

    fun buildBingAdltCookieHeader(existingCookies: String?, mode: UniversalSafeSearch): String {
        val adltFlag = when (mode) {
            UniversalSafeSearch.OFF -> "ADLT=OFF"
            UniversalSafeSearch.MODERATE -> "ADLT=DEMOTE"
            UniversalSafeSearch.STRICT -> "ADLT=STRICT"
        }
        return "SRCHHPGUSR=${mergeAmpersandCookieFlag(existingCookies, "SRCHHPGUSR", "ADLT", adltFlag)}; path=/; Secure"
    }

    fun buildDuckDuckGoCookieHeader(mode: UniversalSafeSearch): String {
        val pVal = getSafeParamValue(SearchEngine.DUCKDUCKGO, mode)
        return "p=$pVal; path=/; Secure"
    }

    fun buildBraveCookieHeader(mode: UniversalSafeSearch): String {
        val safeVal = getSafeParamValue(SearchEngine.BRAVE, mode)
        return "safesearch=$safeVal; path=/; Secure"
    }

    fun applyAllEngineSafeSearchCookies(mode: UniversalSafeSearch) {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)

            for (googleDomain in listOf("https://www.google.com", "https://www.google.co.in")) {
                val existing = cm.getCookie(googleDomain)
                cm.setCookie(googleDomain, buildGooglePrefCookieHeader(existing, mode))
            }

            cm.setCookie("https://duckduckgo.com", buildDuckDuckGoCookieHeader(mode))

            val existingBing = cm.getCookie("https://www.bing.com")
            cm.setCookie("https://www.bing.com", buildBingAdltCookieHeader(existingBing, mode))

            cm.setCookie("https://search.brave.com", buildBraveCookieHeader(mode))

            cm.flush()
        }
    }

    private fun mergeAmpersandCookieFlag(
        existingCookies: String?,
        cookieName: String,
        flagKey: String,
        newFlagPair: String
    ): String {
        val existingVal = existingCookies
            ?.split(';')
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$cookieName=", ignoreCase = true) }
            ?.substringAfter('=', "")
            .orEmpty()

        if (existingVal.isBlank()) {
            return newFlagPair
        }
        val parts = existingVal
            .split('&')
            .filter { it.isNotBlank() && !it.startsWith("$flagKey=", ignoreCase = true) }
            .toMutableList()
        parts.add(newFlagPair)
        return parts.joinToString("&")
    }

    private fun setOrReplaceQueryParam(url: String, paramName: String, paramValue: String): String {
        val hashIdx = url.indexOf('#')
        val basePart = if (hashIdx >= 0) url.substring(0, hashIdx) else url
        val fragmentPart = if (hashIdx >= 0) url.substring(hashIdx) else ""
        val qIdx = basePart.indexOf('?')
        val prefix = if (qIdx >= 0) basePart.substring(0, qIdx) else basePart
        val rawQuery = if (qIdx >= 0) basePart.substring(qIdx + 1) else ""

        val params = rawQuery
            .split('&')
            .filter { it.isNotBlank() }
            .toMutableList()

        val existing = params
            .filter {
                it.equals(paramName, ignoreCase = true) ||
                    it.startsWith("$paramName=", ignoreCase = true)
            }
            .map { it.substringAfter('=', "") }
        if (existing.size == 1 && existing[0].equals(paramValue, ignoreCase = true)) {
            return url
        }

        params.removeAll {
            it.equals(paramName, ignoreCase = true) ||
                it.startsWith("$paramName=", ignoreCase = true)
        }
        params.add("$paramName=$paramValue")
        return "$prefix?${params.joinToString("&")}$fragmentPart"
    }

    private fun hasQueryKey(rawQuery: String?, keyName: String): Boolean {
        if (rawQuery.isNullOrBlank()) return false
        return rawQuery.split('&').any { pair ->
            val key = pair.substringBefore('=')
            key.equals(keyName, ignoreCase = true) && pair.substringAfter('=', "").isNotBlank()
        }
    }

    private fun getQueryParam(rawQuery: String?, keyName: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        return rawQuery.split('&')
            .firstOrNull { pair -> pair.substringBefore('=').equals(keyName, ignoreCase = true) }
            ?.substringAfter('=', "")
    }
}
