package com.loglife.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.loglife.app.data.PreferencesManager
import com.loglife.app.data.ThemeMode

/**
 * App entry point. WorkManager starts itself through androidx.startup,
 * so uploads of voice recordings need no setup here.
 */
class LogLifeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Apply saved theme preference (defaults to dark mode)
        applyThemePreference()
    }

    private fun applyThemePreference() {
        val prefsManager = PreferencesManager.getInstance(this)
        val themeMode = prefsManager.themeMode

        val mode = when (themeMode) {
            ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }

        AppCompatDelegate.setDefaultNightMode(mode)
    }

    companion object {
        lateinit var instance: LogLifeApp
            private set
    }
}
