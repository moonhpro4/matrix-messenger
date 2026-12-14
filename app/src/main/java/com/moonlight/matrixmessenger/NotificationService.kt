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
    private val kv = CloudflareKvClient()
    private val contactService = ContactService(kv)
    private val messageService = MessageService(kv)
    private val callService = CallService(kv)
    private val profiles = ProfileService(kv)

    @Volatile private var running = false
    private var worker: Thread? = null

    private var ringingFor: String? = null      // caller + startedAt of the call we're ringing for
    private var ringingCaller: String? = null
    private val handledCalls = HashSet<String>()
    private val avatarCache = HashMap<String, Pair<Long, Bitmap?>>()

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
                    try { checkCall() } catch (e: Exception) { }
                    // Messages every other round (about every 6 seconds).
                    if (tick % 2 == 0) try { checkMessages() } catch (e: Exception) { }
                    tick++
                    try { Thread.sleep(3000) } catch (e: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    private fun avatar(identity: String): Bitmap? {
        val cached = avatarCache[identity]
        if (cached != null && System.currentTimeMillis() - cached.first < 10 * 60 * 1000) return cached.second
        val bmp = try { profiles.get(identity)?.avatar } catch (e: Exception) { cached?.second }
        avatarCache[identity] = System.currentTimeMillis() to bmp
        return bmp
    }

    private fun nameOf(identity: String): String {
        val p = try { profiles.get(identity) } catch (e: Exception) { null }
        return p?.name?.takeIf { it.isNotBlank() } ?: Identity.parse(identity)?.username ?: identity
    }

    private fun checkCall() {
        val flag = try { callService.checkCallStatus(me) } catch (e: Exception) { null }
        val id = flag?.let { it.caller + ":" + it.startedAt }
        val stillRinging = flag != null && flag.status == CallStatus.RINGING && flag.caller != me

        // The call we were ringing for has stopped: answered elsewhere, declined, or missed.
        if (ringingFor != null && (id != ringingFor || !stillRinging)) {
            CallNotifications.stopRinging(this)
            val caller = ringingCaller
            if (flag?.status == CallStatus.MISSED || flag?.status == CallStatus.ENDED && flag.answeredAt == null) {
                if (caller != null && !CallActivity.isOpen) CallNotifications.missed(this, me, caller, nameOf(caller))
            }
            ringingFor = null
            ringingCaller = null
        }

        if (!stillRinging || id == null || id in handledCalls) return
        // Ignore calls that are clearly old (the caller's clock may be a little off).
        if (System.currentTimeMillis() / 1000 - flag!!.startedAt > 180) return
        if (try { contactService.isBlocked(me, flag.caller) } catch (e: Exception) { false }) return
        handledCalls.add(id)
        TurnConfig.refresh()
        ringingFor = id
        ringingCaller = flag.caller

        if (AppState.inForeground && !CallActivity.isOpen) {
            // App is open: show the ringing screen right away.
            ContextCompat.getMainExecutor(this).execute {
                startActivity(Intent(this, CallActivity::class.java)
                    .putExtra("username", me).putExtra("otherUsername", flag.caller).putExtra("isIncoming", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        } else if (!CallActivity.isOpen) {
            CallNotifications.ring(this, me, flag.caller, nameOf(flag.caller), avatar(flag.caller))
        }
    }

    private fun checkMessages() {
        val contacts = contactService.listContacts(me)
        val muted = try { contactService.listMuted(me).toSet() } catch (e: Exception) { emptySet() }
        val hidden = try { HiddenMessages.load(me); HiddenMessages.all() } catch (e: Exception) { emptySet() }
        for (contact in contacts) {
            val all = try { messageService.getAllMessages(me, contact) } catch (e: Exception) { continue }
            val newest = all.lastOrNull()?.timestamp ?: 0L
            val notified = ReadState.lastNotified(this, contact)
            if (notified < 0) {
                // First time we see this chat: don't notify for old history.
                ReadState.setNotified(this, contact, newest)
                continue
            }
            if (newest <= notified) continue
            ReadState.setNotified(this, contact, newest)

            if (contact in muted) continue
            if (AppState.openChat == (Identity.parse(contact)?.full() ?: contact) && AppState.inForeground) continue

            val read = ReadState.lastRead(this, contact)
            val unread = all.filter {
                it.from != me && it.timestamp > read && it.id !in hidden && !MessageContent.isDeleted(it.text)
            }
            if (unread.isEmpty()) continue
            MessageNotifications.show(this, me, contact, nameOf(contact), avatar(contact), unread)
        }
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
