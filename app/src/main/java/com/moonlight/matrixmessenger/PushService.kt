package com.moonlight.matrixmessenger

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Push: when a message or call arrives, our server asks Google to wake this phone with a
// tiny signal (no message text). The app then fetches what's new from our own server.
class PushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        Push.register(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val me = SessionManager.getSession(applicationContext) ?: return
        NotificationChannels.create(applicationContext)
        val data = message.data
        try {
            when (data["type"]) {
                "call" -> Inbox.checkCall(applicationContext, me)
                "call-end" -> {
                    CallNotifications.stopRinging(applicationContext)
                    Inbox.checkCall(applicationContext, me)
                    val caller = data["sender"]
                    if (data["missed"] == "1" && caller != null && !CallActivity.isOpen) {
                        CallNotifications.missed(applicationContext, me, caller, Inbox.nameOf(caller))
                    }
                }
                "drive-login" -> MatrixFiles.notifyLogin(applicationContext, me)
                "drive-reset" -> MatrixFiles.notifyTakeOver(applicationContext, me)
                "message" -> Inbox.checkMessages(applicationContext, me, data["sender"])
            }
        } catch (e: Exception) {
            // No connection right now: the next push or opening the app catches up.
        }
    }
}

object Push {
    private const val PREFS = "push"

    // Push is working on this phone (so the always-on background service isn't needed).
    fun working(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("ok", false)

    fun setUp(context: Context) {
        try {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { register(context.applicationContext, it) }
                .addOnFailureListener { markWorking(context, false) }
        } catch (e: Exception) {
            markWorking(context, false) // no Google Play services on this phone
        }
    }

    private fun markWorking(context: Context, ok: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("ok", ok).apply()
        if (ok) {
            // Push wakes the app now, so drop the background service and its notification.
            NotificationService.stop(context)
        } else {
            SessionManager.getSession(context)?.let { NotificationService.start(context, it) }
        }
    }

    fun register(context: Context, token: String) {
        val me = SessionManager.getSession(context) ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", token).apply()
        Thread {
            val ok = post("/push/register", JSONObject().put("identity", me).put("token", token))
            val ready = ok?.optBoolean("enabled", false) == true
            android.os.Handler(android.os.Looper.getMainLooper()).post { markWorking(context, ready) }
        }.start()
    }

    // Logging out: this phone stops getting that account's pushes.
    fun unregister(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString("token", null) ?: return
        val me = SessionManager.getSession(context) ?: return
        prefs.edit().putBoolean("ok", false).apply()
        Thread { post("/push/unregister", JSONObject().put("identity", me).put("token", token)) }.start()
    }

    private fun post(path: String, body: JSONObject): JSONObject? = try {
        val conn = URL(CloudflareKvClient.SERVER_BASE + path).openConnection() as HttpURLConnection
        Session.sign(conn)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 60_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode in 200..299) JSONObject(conn.inputStream.bufferedReader().readText()) else null
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) { null }
}
