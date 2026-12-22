package com.moonlight.matrixmessenger

import android.content.Context

object SessionManager {
    private const val PREFS_NAME = "matrix_session"
    private const val KEY_IDENTITY = "logged_in_identity"

    fun saveSession(context: Context, fullIdentity: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_IDENTITY, fullIdentity).apply()
    }

    fun getSession(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Logged in before session keys existed, or the key stopped working: log in once more.
        if (Session.key == null) return null
        return prefs.getString(KEY_IDENTITY, null)
    }

    // Who was logged in here last, even if they need to log in again.
    fun lastIdentity(context: Context): String? = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_IDENTITY, null)

    fun clearSession(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_IDENTITY).commit()
    }

    // Forget the saved login and go back to the start screen.
    fun logOut(activity: android.app.Activity) {
        Push.unregister(activity)
        NotificationService.stop(activity)
        CallNotifications.stopRinging(activity)
        VoicePlayer.stop()
        HiddenMessages.reset()
        Thread { try { Session.call("/logout", org.json.JSONObject()) } catch (e: Exception) { }; Session.clear() }.apply { start(); join(1500) }
        Session.clear()
        clearSession(activity)
        activity.startActivity(android.content.Intent(activity, LoginActivity::class.java).apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        activity.finish()
    }
}
