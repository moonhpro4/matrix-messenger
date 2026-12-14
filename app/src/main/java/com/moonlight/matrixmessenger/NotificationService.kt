package com.moonlight.matrixmessenger

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

// Runs in the background while you're logged in: rings for incoming calls and
// shows notifications for new messages.
class NotificationService : Service() {

    private lateinit var me: String

    @Volatile private var running = false
    private var worker: Thread? = null


    override fun onCreate() {
        super.onCreate()
        NotificationChannels.create(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // After Android restarts the service there's no intent: use the saved login.
        val user = intent?.getStringExtra("username") ?: SessionManager.getSession(this)
        if (user == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        me = user

        // Android insists on this notification while we work in the background.
        // Tapping it opens the switch to hide it (the app keeps working).
        val open = PendingIntent.getActivity(
            this, 0, NotificationChannels.hideServiceIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val ongoing = NotificationCompat.Builder(this, NotificationChannels.SERVICE)
            .setContentTitle("Matrix Messenger")
            .setContentText("Tap to hide this notification")
            .setShowWhen(false)
            .setSilent(true)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(FOREGROUND_ID, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
            } else {
                startForeground(FOREGROUND_ID, ongoing)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!running) {
            running = true
            worker = Thread {
                var tick = 0
                while (running) {
                    try { Inbox.checkCall(applicationContext, me) } catch (e: Exception) { }
                    // Messages every other round (about every 6 seconds).
                    if (tick % 2 == 0) try { Inbox.checkMessages(applicationContext, me) } catch (e: Exception) { }
                    tick++
                    try { Thread.sleep(3000) } catch (e: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val FOREGROUND_ID = 1

        fun start(context: Context, username: String) {
            val intent = Intent(context, NotificationService::class.java).putExtra("username", username)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // Android may refuse when the app isn't on screen; it starts next time it is.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NotificationService::class.java))
        }
    }
}
