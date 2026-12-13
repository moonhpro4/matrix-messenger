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

object AccountSync {

    private const val PREFS = "matrix_sync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun key(identity: String) =
        "settings:" + (Identity.parse(identity)?.keyPrefix() ?: identity.trim().lowercase())

    private fun currentSettings(context: Context): JSONObject = JSONObject()
        .put("theme", ThemeManager.getThemeMode(context).name)
        .put("language", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        .put("voiceSpeed", VoicePlayer.speed.toDouble())

    // Saves this phone's settings to the account (only when they changed).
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

    suspend fun restoreOnLogin(context: Context, identity: String): String? {
        val kv = CloudflareKvClient()
        val app = context.applicationContext

        val settings = withContext(Dispatchers.IO) {
            try { kv.get(key(identity))?.let { JSONObject(it) } } catch (e: Exception) { null }
        }
        if (settings != null) {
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

    // Call before super.onCreate of the first screen after login.
    fun applyRestoredTheme(context: Context) = ThemeManager.applySavedTheme(context)

    fun applyRestoredLanguage() {
        val lang = pendingLanguage
        pendingLanguage = ""
        if (lang.isNotBlank() && lang != AppCompatDelegate.getApplicationLocales().toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
        }
    }

    // Refreshes the save file on the server at most once a day.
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
