package com.example.mydownloader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class BrowserBookmark(
    val id: String,
    val title: String,
    val url: String,
    val timestamp: Long
)

object BookmarkManager {

    private const val PREFS_NAME = "my_downloader_browser_bookmarks"
    private const val KEY_BOOKMARKS_JSON = "bookmarks_json"

    private val lock = Any()
    private var appContext: Context? = null
    private var memoryFallback: List<BrowserBookmark> = emptyList()

    fun init(context: Context) {
        synchronized(lock) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
        }
    }

    fun getAllBookmarks(context: Context? = null): List<BrowserBookmark> {
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            return loadLocked().sortedByDescending { it.timestamp }
        }
    }

    fun isBookmarked(url: String?, context: Context? = null): Boolean {
        val clean = normalizeUrl(url)
        if (clean.isBlank()) return false
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            return loadLocked().any { normalizeUrl(it.url) == clean }
        }
    }

    fun addBookmark(title: String, url: String, context: Context? = null): Boolean {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val normalized = normalizeUrl(cleanUrl)
        val cleanTitle = title.trim().ifBlank { cleanUrl }

        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val current = loadLocked().toMutableList()
            val existingIdx = current.indexOfFirst { normalizeUrl(it.url) == normalized }
            val item = BrowserBookmark(
                id = if (existingIdx >= 0) current[existingIdx].id else UUID.randomUUID().toString(),
                title = cleanTitle,
                url = cleanUrl,
                timestamp = System.currentTimeMillis()
            )
            if (existingIdx >= 0) {
                current[existingIdx] = item
            } else {
                current.add(0, item)
            }
            saveLocked(current.sortedByDescending { it.timestamp })
            return true
        }
    }

    fun removeBookmarkByUrl(url: String, context: Context? = null) {
        val normalized = normalizeUrl(url)
        if (normalized.isBlank()) return
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val remaining = loadLocked().filterNot { normalizeUrl(it.url) == normalized }
            saveLocked(remaining)
        }
    }

    fun removeBookmarkById(id: String, context: Context? = null) {
        if (id.isBlank()) return
        synchronized(lock) {
            context?.let { if (appContext == null) appContext = it.applicationContext }
            val remaining = loadLocked().filterNot { it.id == id }
            saveLocked(remaining)
        }
    }

    fun toggleBookmark(title: String, url: String, context: Context? = null): Boolean {
        return if (isBookmarked(url, context)) {
            removeBookmarkByUrl(url, context)
            false
        } else {
            addBookmark(title, url, context)
            true
        }
    }

    private fun normalizeUrl(url: String?): String {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isBlank()) return ""
        return trimmed.trimEnd('/')
    }

    private fun loadLocked(): List<BrowserBookmark> {
        val ctx = appContext ?: return memoryFallback
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_BOOKMARKS_JSON, null) ?: return emptyList()
        if (rawJson.isBlank()) return emptyList()

        return runCatching {
            val array = JSONArray(rawJson)
            val list = ArrayList<BrowserBookmark>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val title = obj.optString("title")
                val url = obj.optString("url")
                val ts = obj.optLong("timestamp", 0L)
                if (id.isNotBlank() && url.isNotBlank()) {
                    list.add(
                        BrowserBookmark(
                            id = id,
                            title = title.ifBlank { url },
                            url = url,
                            timestamp = ts
                        )
                    )
                }
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(items: List<BrowserBookmark>) {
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
        prefs.edit().putString(KEY_BOOKMARKS_JSON, array.toString()).apply()
    }
}
