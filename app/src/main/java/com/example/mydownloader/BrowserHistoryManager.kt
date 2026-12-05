package com.example.mydownloader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.Locale
import java.util.UUID

data class BrowserHistoryItem(
    val id: String,
    val title: String,
    val url: String,
    val timestamp: Long
)

object BrowserHistoryManager {

    private const val PREFS_NAME = "my_downloader_browser_history"
    private const val KEY_HISTORY_JSON = "browser_history_items"
    private const val MAX_HISTORY_ITEMS = 500

    private val lock = Any()
    private var appContext: Context? = null
    private var memoryFallback: List<BrowserHistoryItem> = emptyList()

    fun init(context: Context) {
        synchronized(lock) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
        }
    }

    fun addVisit(title: String, url: String, context: Context? = null) {
        val cleanUrl = url.trim()
        if (!isValidHistoryUrl(cleanUrl)) return

        val host = runCatching { URL(cleanUrl).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        if (host.isBlank() || AdBlocker.isAdHost(host)) return

        val rawTitle = title.trim()
        val resolvedTitle = when {
            rawTitle.isNotBlank() &&
                !rawTitle.equals("about:blank", ignoreCase = true) &&
                !rawTitle.equals(cleanUrl, ignoreCase = true) -> rawTitle
            else -> cleanUrl
        }
        val now = System.currentTimeMillis()

        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val current = loadLocked().toMutableList()
            val newest = current.firstOrNull()
            if (newest != null && newest.url == cleanUrl) {
                val updatedTitle = if (resolvedTitle != cleanUrl) {
                    resolvedTitle
                } else {
                    newest.title
                }
                current[0] = newest.copy(
                    title = updatedTitle,
                    timestamp = now
                )
            } else {
                current.add(
                    0,
                    BrowserHistoryItem(
                        id = UUID.randomUUID().toString(),
                        title = resolvedTitle,
                        url = cleanUrl,
                        timestamp = now
                    )
                )
            }
            val capped = current
                .sortedByDescending { it.timestamp }
                .take(MAX_HISTORY_ITEMS)
            saveLocked(capped)
        }
    }

    fun getAllHistory(context: Context? = null): List<BrowserHistoryItem> {
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            return loadLocked().sortedByDescending { it.timestamp }
        }
    }

    fun getCount(context: Context? = null): Int {
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            return loadLocked().size
        }
    }

    fun deleteById(id: String, context: Context? = null) {
        if (id.isBlank()) return
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val remaining = loadLocked().filterNot { it.id == id }
            saveLocked(remaining)
        }
    }

    fun deleteByIds(ids: Set<String>, context: Context? = null) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val remaining = loadLocked().filterNot { it.id in ids }
            saveLocked(remaining)
        }
    }

    fun restoreItems(items: List<BrowserHistoryItem>, context: Context? = null) {
        if (items.isEmpty()) return
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val current = loadLocked()
            val byId = LinkedHashMap<String, BrowserHistoryItem>()
            for (item in current) byId[item.id] = item
            for (item in items) byId[item.id] = item
            val merged = byId.values
                .sortedByDescending { it.timestamp }
                .take(MAX_HISTORY_ITEMS)
            saveLocked(merged)
        }
    }

    fun clearAll(context: Context? = null) {
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            saveLocked(emptyList())
        }
    }

    internal fun isValidHistoryUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase(Locale.ROOT)
        if (lower == "about:blank" ||
            lower.startsWith("about:") ||
            lower.startsWith("data:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("blob:")
        ) {
            return false
        }
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private fun loadLocked(): List<BrowserHistoryItem> {
        val ctx = appContext ?: return memoryFallback
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_HISTORY_JSON, null) ?: return emptyList()
        if (rawJson.isBlank()) return emptyList()

        return runCatching {
            val array = JSONArray(rawJson)
            val result = ArrayList<BrowserHistoryItem>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val title = obj.optString("title")
                val url = obj.optString("url")
                val ts = obj.optLong("timestamp", 0L)
                if (id.isNotBlank() && url.isNotBlank()) {
                    result.add(
                        BrowserHistoryItem(
                            id = id,
                            title = title.ifBlank { url },
                            url = url,
                            timestamp = ts
                        )
                    )
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(items: List<BrowserHistoryItem>) {
        memoryFallback = items
        val ctx = appContext ?: return
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("url", item.url)
                put("timestamp", item.timestamp)
            }
            array.put(obj)
        }
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_HISTORY_JSON, array.toString()).apply()
    }
}
