package com.moonlight.matrixmessenger

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Makes an account feel the same on every phone.
 *
 * Messages, contacts, profile and ringtones already live on the server, so
 * logging in anywhere shows them. This adds:
 *  - the phone-only settings (theme, language, voice note speed), saved to
 *    "settings:<subdomain>:<username>" and put back when you log in
 *  - an automatic save file: once a day a compressed backup is stored on the
 *    server, and if you log in somewhere and your chats are missing, it is
 *    loaded back in automatically
 */
object AccountSync {

    private const val PREFS = "matrix_sync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun key(identity: String) =
        "settings:" + (Identity.parse(identity)?.keyPrefix() ?: identity.trim().lowercase())

    private fun currentSettings(context: Context): JSONObject = JSONObject()
        .put("theme", ThemeManager.getThemeMode(context).name)
        .put("language", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        .put("voiceSpeed", VoicePlayer.speed.toDouble())

    /** Saves this phone's settings to the account (only when they changed). */
    fun pushSettings(context: Context, identity: String) {
        val app = context.applicationContext
        val json = currentSettings(app).toString()
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("lastPushed", null) == json) return
        scope.launch {
            try {
                CloudflareKvClient().put(key(identity), json)
                prefs.edit().putString("lastPushed", json).apply()
            } catch (e: Exception) { /* try again next time */ }
        }
    }

    /**
     * Run right after logging in (before opening Home). Puts back settings
     * and, if this account has no chats here but a save file exists, restores it.
     * Returns a short note to show the person, or null.
     */
    suspend fun restoreOnLogin(context: Context, identity: String): String? {
        val kv = CloudflareKvClient()
        val app = context.applicationContext

        val settings = withContext(Dispatchers.IO) {
            try { kv.get(key(identity))?.let { JSONObject(it) } } catch (e: Exception) { null }
        }
        if (settings != null) {
            // Theme and language changes restart the screen, which would cut
            // the login short, so they're stored now and applied when the
            // chat list opens (see applyRestoredTheme / applyRestoredLanguage).
            try {
                ThemeManager.storeThemeMode(app, ThemeMode.valueOf(settings.optString("theme", ThemeMode.AUTO.name)))
            } catch (e: Exception) { }
            pendingLanguage = settings.optString("language", "")
            app.getSharedPreferences("matrix_playback", Context.MODE_PRIVATE).edit()
                .putFloat("speed", settings.optDouble("voiceSpeed", 1.0).toFloat()).apply()
            VoicePlayer.loadSettings(app)
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("lastPushed", settings.toString()).apply()
        }

        return withContext(Dispatchers.IO) {
            try {
                val contacts = ContactService(kv)
                if (contacts.listContacts(identity).isNotEmpty()) return@withContext null
                val backup = BackupService(kv, contacts, MessageService(kv))
                if (!backup.hasCloudBackup(identity)) return@withContext null
                val result = backup.restoreFromCloud(identity)
                if (result.success) "Welcome back! Your save file was loaded: ${result.username}" else null
            } catch (e: Exception) {
                null
            }
        }
    }

    @Volatile private var pendingLanguage: String = ""

    /** Call before super.onCreate of the first screen after login. */
    fun applyRestoredTheme(context: Context) = ThemeManager.applySavedTheme(context)

    /** Call after the first screen after login is created (may recreate it once). */
    fun applyRestoredLanguage() {
        val lang = pendingLanguage
        pendingLanguage = ""
        if (lang.isNotBlank() && lang != AppCompatDelegate.getApplicationLocales().toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
        }
    }

    /** Refreshes the save file on the server at most once a day. */
    fun autoSaveIfDue(context: Context, identity: String) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastKey = "lastAutoSave:$identity"
        if (System.currentTimeMillis() - prefs.getLong(lastKey, 0) < 24 * 3600 * 1000L) return
        scope.launch {
            try {
                val kv = CloudflareKvClient()
                val contacts = ContactService(kv)
                if (contacts.listContacts(identity).isEmpty()) return@launch // nothing worth saving yet
                BackupService(kv, contacts, MessageService(kv)).saveToCloud(identity)
                prefs.edit().putLong(lastKey, System.currentTimeMillis()).apply()
            } catch (e: Exception) { /* retry next launch */ }
        }
    }
}
