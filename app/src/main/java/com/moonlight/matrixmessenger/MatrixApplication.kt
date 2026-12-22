package com.moonlight.matrixmessenger

import android.app.Application

class MatrixApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Session.load(this)
        ThemeManager.applySavedTheme(this)
        VoicePlayer.loadSettings(this)
        AppState.install(this)
    }
}
