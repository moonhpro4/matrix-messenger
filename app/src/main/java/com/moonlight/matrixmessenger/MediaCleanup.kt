package com.moonlight.matrixmessenger

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat

// Once a week (checked when the app opens), if the media saved on the phone is over 20 GB,
// a notification offers to delete it all. Nothing is ever deleted without you tapping it.
object MediaCleanup {
    private const val PREFS = "mediacleanup"
    private const val LAST = "lastCheck"
    private const val WEEK_MS = 7L * 24 * 3600 * 1000
    private const val LIMIT_BYTES = 20L * 1024 * 1024 * 1024  // 20 GB
    const val CHANNEL = "matrix_storage"
    const val NOTIF_ID = 90210
    const val ACTION_DELETE = "com.moonlight.matrixmessenger.DELETE_SAVED_MEDIA"

    fun maybeCheck(context: Context) {
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong(LAST, 0) < WEEK_MS) return
        p.edit().putLong(LAST, now).apply()
        Thread {
            val bytes = LocalMedia.savedMediaBytes(app)
            if (bytes > LIMIT_BYTES) notifyFull(app, bytes)
        }.start()
    }

    private fun notifyFull(context: Context, bytes: Long) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Storage", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val delete = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, MediaCleanupReceiver::class.java).setAction(ACTION_DELETE), flags
        )
        val text = "Your saved videos, music and voice messages use %.1f GB. Delete them all to free space?".format(gb)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Matrix storage is filling up")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(0, "Delete everything", delete)
            .setAutoCancel(true)
            .build()
        try { nm.notify(NOTIF_ID, n) } catch (e: SecurityException) { /* notifications off */ }
    }
}

class MediaCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MediaCleanup.ACTION_DELETE) return
        LocalMedia.clearSavedMedia(context)
        context.getSystemService(NotificationManager::class.java)?.cancel(MediaCleanup.NOTIF_ID)
        Toast.makeText(context, "Deleted the saved videos, music and voice messages", Toast.LENGTH_LONG).show()
    }
}
