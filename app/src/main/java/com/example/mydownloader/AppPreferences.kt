package com.example.mydownloader

import android.content.Context
import android.net.Uri

object AppPreferences {

    private const val PREFS_NAME = "my_downloader_settings"
    private const val KEY_STORAGE_MODE = "storage_mode"
    private const val KEY_SAF_URI = "saf_tree_uri"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val KEY_SEARCH_ENGINE_CHOSEN = "search_engine_chosen"
    private const val KEY_AD_BLOCKER = "ad_blocker_enabled"
    private const val KEY_MAX_CONCURRENT = "max_concurrent_downloads"
    private const val KEY_SAFE_SEARCH_MODE = "safe_search_mode"
    private const val KEY_UNIVERSAL_SAFESEARCH = "universal_safesearch"

    const val STORAGE_INTERNAL = "internal"
    const val STORAGE_SAF = "saf"

    const val SEARCH_GOOGLE = "google"
    const val SEARCH_BRAVE = "brave"
    const val SEARCH_DUCKDUCKGO = "duckduckgo"
    const val SEARCH_BING = "bing"
    const val SEARCH_ECOSIA = "ecosia"
    const val SEARCH_YAHOO = "yahoo"

    const val SAFE_SEARCH_OFF = "off"
    const val SAFE_SEARCH_BLUR = "blur"
    const val SAFE_SEARCH_FILTER = "filter"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getStorageMode(context: Context): String {
        return prefs(context).getString(KEY_STORAGE_MODE, STORAGE_INTERNAL) ?: STORAGE_INTERNAL
    }

    fun setStorageMode(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_STORAGE_MODE, mode).apply()
    }

    fun getSafTreeUri(context: Context): Uri? {
        val raw = prefs(context).getString(KEY_SAF_URI, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setSafTreeUri(context: Context, uri: Uri?) {
        prefs(context).edit().putString(KEY_SAF_URI, uri?.toString()).apply()
    }

    fun getSearchEngine(context: Context): String {
        return prefs(context).getString(KEY_SEARCH_ENGINE, SEARCH_GOOGLE) ?: SEARCH_GOOGLE
    }

    fun setSearchEngine(context: Context, engine: String) {
        prefs(context).edit().putString(KEY_SEARCH_ENGINE, engine).apply()
    }

    fun hasChosenSearchEngine(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_SEARCH_ENGINE_CHOSEN, false)
    }

    fun setSearchEngineChosen(context: Context, chosen: Boolean) {
        prefs(context).edit().putBoolean(KEY_SEARCH_ENGINE_CHOSEN, chosen).apply()
    }

    fun getSearchUrl(context: Context, query: String): String {
        val engine = SearchEngine.fromId(getSearchEngine(context))
        val mode = getUniversalSafeSearch(context)
        return SearchEngineManager.buildSearchUrl(engine, query, mode)
    }

    fun getUniversalSafeSearch(context: Context): UniversalSafeSearch {
        val rawUniversal = prefs(context).getString(KEY_UNIVERSAL_SAFESEARCH, null)
        UniversalSafeSearch.fromRaw(rawUniversal)?.let { return it }

        val legacy = prefs(context).getString(KEY_SAFE_SEARCH_MODE, null)
        UniversalSafeSearch.fromRaw(legacy)?.let { migrated ->
            prefs(context).edit().putString(KEY_UNIVERSAL_SAFESEARCH, migrated.prefValue).apply()
            return migrated
        }
        return UniversalSafeSearch.MODERATE
    }

    fun setUniversalSafeSearch(context: Context, mode: UniversalSafeSearch) {
        val legacyValue = when (mode) {
            UniversalSafeSearch.OFF -> SAFE_SEARCH_OFF
            UniversalSafeSearch.MODERATE -> SAFE_SEARCH_BLUR
            UniversalSafeSearch.STRICT -> SAFE_SEARCH_FILTER
        }
        prefs(context).edit()
            .putString(KEY_UNIVERSAL_SAFESEARCH, mode.prefValue)
            .putString(KEY_SAFE_SEARCH_MODE, legacyValue)
            .apply()
    }

    fun getSafeSearchMode(context: Context): String? {
        val raw = prefs(context).getString(KEY_SAFE_SEARCH_MODE, null)
        return normalizeSafeSearchMode(raw)
    }

    fun setSafeSearchMode(context: Context, mode: String?) {
        val normalized = normalizeSafeSearchMode(mode)
        prefs(context).edit().putString(KEY_SAFE_SEARCH_MODE, normalized).apply()
    }

    fun normalizeSafeSearchMode(raw: String?): String? {
        return when (raw?.trim()?.lowercase()) {
            SAFE_SEARCH_OFF -> SAFE_SEARCH_OFF
            SAFE_SEARCH_BLUR, "images" -> SAFE_SEARCH_BLUR
            SAFE_SEARCH_FILTER, "active", "on", "strict", "high" -> SAFE_SEARCH_FILTER
            else -> null
        }
    }

    fun toGoogleSafeQueryParam(mode: String?): String? {
        return when (normalizeSafeSearchMode(mode)) {
            SAFE_SEARCH_OFF -> "off"
            SAFE_SEARCH_BLUR -> "images"
            SAFE_SEARCH_FILTER -> "active"
            else -> null
        }
    }

    fun toGooglePrefF2Flag(mode: String?): String? {
        return when (normalizeSafeSearchMode(mode)) {
            SAFE_SEARCH_OFF -> "f2=8000000"
            SAFE_SEARCH_BLUR -> "f2=4000000"
            SAFE_SEARCH_FILTER -> "f2=1000000"
            else -> null
        }
    }

    fun isAdBlockerEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AD_BLOCKER, true)
    }

    fun setAdBlockerEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AD_BLOCKER, enabled).apply()
    }

    fun getMaxConcurrentDownloads(context: Context): Int {
        return prefs(context).getInt(KEY_MAX_CONCURRENT, 3).coerceIn(1, 4)
    }

    fun setMaxConcurrentDownloads(context: Context, count: Int) {
        prefs(context).edit().putInt(KEY_MAX_CONCURRENT, count.coerceIn(1, 4)).apply()
    }
}
