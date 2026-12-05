package com.example.mydownloader

import android.app.Application

class MyDownloaderApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeManager.applySavedNightMode(this)
        DownloadRepository.init(this)
        BrowserHistoryManager.init(this)
        BookmarkManager.init(this)
    }
}
