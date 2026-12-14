package com.moonlight.matrixmessenger

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat

object NotificationChannels {
    const val MESSAGES = "matrix_messages_v2"
    const val CALLS_NORMAL = "matrix_calls_ring_normal"
    const val CALLS_TOY = "matrix_calls_ring_toy"
    const val SERVICE = "matrix_service"
    const val MISSED = "matrix_missed_calls"

    // The system screen where the background notification can be switched off.
    fun hideServiceIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, SERVICE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun create(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "New messages, with reply, mark as read and mute"
            enableVibration(true)
        })
        val ringAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        for ((id, name, raw) in listOf(
            Triple(CALLS_NORMAL, "Incoming calls", R.raw.ringtone),
            Triple(CALLS_TOY, "Incoming calls (Toy mode)", R.raw.toy_ringtone)
        )) {
            nm.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/$raw"), ringAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800, 600)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            })
        }
        nm.createNotificationChannel(NotificationChannel(MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(SERVICE, "Background (you can turn this off)", NotificationManager.IMPORTANCE_MIN).apply {
            description = "Turning this off hides the notification. Messages and calls still arrive."
            setShowBadge(false)
        })
    }
}

// Round photo for notifications.
private fun circle(bitmap: Bitmap): Bitmap {
    val size = minOf(bitmap.width, bitmap.height)
    val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    c.drawCircle(size / 2f, size / 2f, size / 2f, p)
    p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
    val left = (bitmap.width - size) / 2
    val top = (bitmap.height - size) / 2
    c.drawBitmap(bitmap, Rect(left, top, left + size, top + size), Rect(0, 0, size, size), p)
    return out
}

private fun personFor(name: String, key: String, avatar: Bitmap?): Person =
    Person.Builder().setName(name).setKey(key).apply {
        if (avatar != null) setIcon(IconCompat.createWithBitmap(circle(avatar)))
    }.build()

object MessageNotifications {
    const val ACTION_REPLY = "com.moonlight.matrixmessenger.REPLY"
    const val ACTION_READ = "com.moonlight.matrixmessenger.MARK_READ"
    const val ACTION_MUTE = "com.moonlight.matrixmessenger.MUTE"
    const val REPLY_KEY = "reply_text"

    fun id(contact: String) = 1000 + (Identity.parse(contact)?.full() ?: contact).hashCode().and(0x7fffff)

    fun cancel(context: Context, contact: String) = NotificationManagerCompat.from(context).cancel(id(contact))

    // messages: newest last; only ones from the contact that aren't read yet.
    fun show(context: Context, me: String, contact: String, name: String, avatar: Bitmap?, messages: List<ChatMessage>, myReply: String? = null) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val them = personFor(name, contact, avatar)
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").setKey(me).build())
        for (m in messages.takeLast(7)) {
            style.addMessage(MessageContent.preview(m.text), m.timestamp * 1000, them)
        }
        if (myReply != null) style.addMessage(myReply, System.currentTimeMillis(), null as Person?)

        fun action(action: String, req: Int): PendingIntent = PendingIntent.getBroadcast(
            context, id(contact) * 4 + req,
            Intent(context, NotificationActionReceiver::class.java).setAction(action)
                .putExtra("me", me).putExtra("contact", contact)
                .putExtra("upTo", messages.lastOrNull()?.timestamp ?: 0L),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (req == 0) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        )

        val reply = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send, "Reply", action(ACTION_REPLY, 0)
        ).addRemoteInput(RemoteInput.Builder(REPLY_KEY).setLabel("Message $name").build())
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
        val read = NotificationCompat.Action.Builder(android.R.drawable.ic_menu_view, "Mark as read", action(ACTION_READ, 1))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
        val mute = NotificationCompat.Action.Builder(android.R.drawable.ic_lock_silent_mode, "Mute", action(ACTION_MUTE, 2))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MUTE)
            .setShowsUserInterface(false)
            .build()

        val open = PendingIntent.getActivity(
            context, id(contact),
            Intent(context, ChatActivity::class.java).putExtra("username", me).putExtra("otherUsername", contact)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val n = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setStyle(style)
            .setLargeIcon(avatar?.let { circle(it) })
            .setContentTitle(name)
            .setContentText(messages.lastOrNull()?.let { MessageContent.preview(it.text) } ?: myReply ?: "")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(myReply != null)
            .setNumber(messages.size)
            .addAction(reply)
            .addAction(read)
            .addAction(mute)
            .build()
        try { NotificationManagerCompat.from(context).notify(id(contact), n) } catch (e: SecurityException) { /* permission off */ }
    }
}

object CallNotifications {
    const val ID = 2
    const val MISSED_ID_BASE = 500
    const val ACTION_DECLINE = "com.moonlight.matrixmessenger.DECLINE_CALL"

    fun ring(context: Context, me: String, caller: String, name: String, avatar: Bitmap?) {
        val screen = Intent(context, CallActivity::class.java)
            .putExtra("username", me).putExtra("otherUsername", caller).putExtra("isIncoming", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val full = PendingIntent.getActivity(context, 10, screen, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val answer = PendingIntent.getActivity(
            context, 11, Intent(screen).putExtra("autoAnswer", true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val decline = PendingIntent.getBroadcast(
            context, 12,
            Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_DECLINE).putExtra("me", me).putExtra("contact", caller),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val channel = if (CallSounds.theme(context) == CallSounds.Theme.TOY) NotificationChannels.CALLS_TOY else NotificationChannels.CALLS_NORMAL
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(name)
            .setContentText("Incoming Matrix call")
            .setLargeIcon(avatar?.let { circle(it) })
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setOngoing(true)
            .setAutoCancel(false)
            .setTimeoutAfter(60_000)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", decline)
            .addAction(android.R.drawable.sym_action_call, "Answer", answer)
            .build()
        // Keep ringing until answered, declined or given up.
        n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
        try { NotificationManagerCompat.from(context).notify(ID, n) } catch (e: SecurityException) { }
    }

    fun stopRinging(context: Context) = NotificationManagerCompat.from(context).cancel(ID)

    fun missed(context: Context, me: String, caller: String, name: String) {
        val open = PendingIntent.getActivity(
            context, 13,
            Intent(context, ChatActivity::class.java).putExtra("username", me).putExtra("otherUsername", caller)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, NotificationChannels.MISSED)
            .setSmallIcon(android.R.drawable.sym_call_missed)
            .setContentTitle("Missed call")
            .setContentText("from $name")
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(context).notify(MISSED_ID_BASE + caller.hashCode().and(0xffff), n) } catch (e: SecurityException) { }
    }
}

// Buttons inside notifications: reply, mark as read, mute, decline.
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val me = intent.getStringExtra("me") ?: return
        val contact = intent.getStringExtra("contact") ?: return
        val upTo = intent.getLongExtra("upTo", 0)
        val pending = goAsync()
        Thread {
            try {
                val kv = CloudflareKvClient()
                when (intent.action) {
                    MessageNotifications.ACTION_REPLY -> {
                        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(MessageNotifications.REPLY_KEY)?.toString()?.trim()
                        if (!text.isNullOrEmpty()) {
                            MessageService(kv).sendMessage(me, contact, text)
                            ReadState.markRead(context, contact, upTo)
                            // Show the reply in the notification for a moment, then clear it.
                            val name = Avatars.displayName(contact)
                            MessageNotifications.show(context, me, contact, name, null, emptyList(), myReply = text)
                            Thread.sleep(1500)
                            MessageNotifications.cancel(context, contact)
                        }
                    }
                    MessageNotifications.ACTION_READ -> ReadState.markRead(context, contact, upTo)
                    MessageNotifications.ACTION_MUTE -> {
                        ContactService(kv).muteContact(me, contact)
                        ReadState.markRead(context, contact, upTo)
                    }
                    CallNotifications.ACTION_DECLINE -> {
                        CallNotifications.stopRinging(context)
                        CallService(kv).declineCall(me)
                    }
                }
            } catch (e: Exception) {
                // No connection: leave things as they are.
            } finally {
                pending.finish()
            }
        }.start()
    }
}
