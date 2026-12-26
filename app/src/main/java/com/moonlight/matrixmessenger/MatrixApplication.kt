package com.moonlight.matrixmessenger

import android.app.Application

class MatrixApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        KvCache.init(this)
        Session.load(this)
        Outbox.load(this)
        NetworkMonitor.install(this)
        NetworkMonitor.whenBackOnline { Outbox.flush(this) }
        Outbox.flush(this) // send anything left from last time, if we start up online
        ThemeManager.applySavedTheme(this)
        VoicePlayer.loadSettings(this)
        AppState.install(this)
    }
}
