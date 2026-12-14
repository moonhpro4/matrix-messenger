package com.moonlight.matrixmessenger

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import java.io.File

// The sound theme for calls: Normal (the usual calling sound and your chosen ringtone),
// Toy mode, or Custom (your own calling sound and ringtone). Kept on this phone.
object CallSounds {

    enum class Theme(val label: String) { NORMAL("Normal"), TOY("Toy mode"), CUSTOM("Custom") }

    private const val PREFS = "call_sounds"

    fun theme(context: Context): Theme = try {
        Theme.valueOf(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("theme", null) ?: "NORMAL")
    } catch (e: Exception) { Theme.NORMAL }

    fun setTheme(context: Context, theme: Theme) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", theme.name).apply()
    }

    private fun dir(context: Context) = File(context.filesDir, "call_sounds").apply { mkdirs() }
    fun customFile(context: Context, which: String) = File(dir(context), "$which.audio")
    fun customName(context: Context, which: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("name_$which", null)
            ?.takeIf { customFile(context, which).exists() }

    // Copies a picked sound into the app. which = "calling" or "ringtone".
    fun saveCustom(context: Context, which: String, uri: Uri, name: String): Boolean {
        val dest = customFile(context, which)
        return try {
            val size = FileService.describe(context, uri).second
            if (size > 25L * 1024 * 1024) return false
            context.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } } ?: return false
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("name_$which", name).apply()
            true
        } catch (e: Exception) {
            dest.delete()
            false
        }
    }

    // A looping player for the sound you hear while your call rings someone.
    fun callingPlayer(context: Context): MediaPlayer? = when (theme(context)) {
        Theme.TOY -> MediaPlayer.create(context, R.raw.toy_calling_sound)
        Theme.CUSTOM -> fromFile(customFile(context, "calling")) ?: MediaPlayer.create(context, R.raw.calling_sound)
        Theme.NORMAL -> MediaPlayer.create(context, R.raw.calling_sound)
    }

    // The ringtone for incoming calls, or null to use the one picked under Ringtones (Normal).
    fun ringtonePlayer(context: Context): MediaPlayer? = when (theme(context)) {
        Theme.TOY -> MediaPlayer.create(context, R.raw.toy_ringtone)
        Theme.CUSTOM -> fromFile(customFile(context, "ringtone"))
        Theme.NORMAL -> null
    }

    private fun fromFile(f: File): MediaPlayer? {
        if (!f.exists()) return null
        return try {
            MediaPlayer().apply { setDataSource(f.absolutePath); prepare() }
        } catch (e: Exception) { null }
    }
}
