package com.example.mydownloader

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowInsetsControllerCompat

object ThemeManager {

    private const val PREFS_NAME = "my_downloader_theme_prefs"
    private const val KEY_THEME_MODE = "theme_mode"

    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    fun getThemeMode(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_THEME_MODE, THEME_LIGHT) ?: THEME_LIGHT
    }

    fun isDarkTheme(context: Context): Boolean {
        return getThemeMode(context) == THEME_DARK
    }

    fun setThemeMode(context: Context, mode: String) {
        val normalized = if (mode == THEME_DARK) THEME_DARK else THEME_LIGHT
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_THEME_MODE, normalized).commit()
        applyNightMode(normalized)
    }

    fun applySavedNightMode(context: Context) {
        applyNightMode(getThemeMode(context))
    }

    private fun applyNightMode(mode: String) {
        val target = if (mode == THEME_DARK) {
            AppCompatDelegate.MODE_NIGHT_YES
        } else {
            AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() != target) {
            AppCompatDelegate.setDefaultNightMode(target)
        }
    }

    fun applyThemeBeforeSetContent(activity: AppCompatActivity) {
        applySavedNightMode(activity)
        activity.setTheme(R.style.Theme_MyDownloader)
    }

    fun applySystemBars(activity: AppCompatActivity) {
        val window = activity.window
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }
}
