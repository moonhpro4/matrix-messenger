package com.moonlight.matrixmessenger

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

// Matrix Files: sends files to the USB drive paired to this account, wherever it is.
// This phone holds a secret that approves drives; the account password can't stand in for it.
object MatrixFiles {
    class Refused(val code: Int, message: String) : Exception(message)
    private const val NOTIF_ID = 90211

    // Kept out of Android's cloud backup.
    private fun secretFile(context: Context, me: String) = File(context.noBackupFilesDir, "drive-" + me.replace(Regex("[^a-z0-9@._+-]"), "_"))
    fun secret(context: Context, me: String): String? = secretFile(context, me).takeIf { it.exists() }?.readText()

    // Blocking.
    private fun post(path: String, body: JSONObject): JSONObject {
        val conn = URL(CloudflareKvClient.SERVER_BASE + "/drive" + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (code !in 200..299) throw Refused(code, json.optString("error", "Server error ($code)"))
            return json
        } finally { conn.disconnect() }
    }

    fun turnOn(context: Context, me: String, password: String) {
        val s = post("/phone/claim", JSONObject().put("account", me).put("password", password)).getString("secret")
        secretFile(context, me).writeText(s)
    }

    private fun mine(context: Context, me: String) =
        JSONObject().put("account", me).put("secret", secret(context, me) ?: throw IllegalStateException("Turn on Matrix Files first"))

    data class Status(val paired: Boolean, val queued: Set<String>)
    fun status(context: Context, me: String): Status {
        val j = post("/status", mine(context, me))
        val ids = j.optJSONArray("queuedIds") ?: JSONArray()
        return Status(j.optBoolean("paired"), (0 until ids.length()).map { ids.getString(it) }.toSet())
    }

    data class Login(val requestId: String, val choices: List<Int>)
    fun waitingLogin(context: Context, me: String): Login? {
        val j = post("/pair/pending", mine(context, me))
        if (!j.optBoolean("pending")) return null
        val c = j.getJSONArray("choices")
        return Login(j.getString("requestId"), (0 until c.length()).map { c.getInt(it) })
    }

    // Null when it worked, otherwise what went wrong.
    fun approve(context: Context, me: String, login: Login, pick: Int): String? {
        val j = post("/pair/approve", mine(context, me).put("requestId", login.requestId).put("pick", pick))
        return if (j.optBoolean("ok")) null else j.optString("error", "Couldn't approve it")
    }
    fun deny(context: Context, me: String, login: Login) { post("/pair/deny", mine(context, me).put("requestId", login.requestId)) }
    fun unpair(context: Context, me: String) { post("/unpair", mine(context, me)) }

    // ---- sending (carries on if you leave the screen) ----
    enum class Stage { UPLOADING, WAITING, DONE, FAILED }
    class Send(val account: String, val name: String, val dest: String) {
        @Volatile var stage = Stage.UPLOADING
        @Volatile var percent = 0
        @Volatile var fileId: String? = null
        @Volatile var error: String? = null
    }
    val sends = CopyOnWriteArrayList<Send>()
    @Volatile var listener: (() -> Unit)? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    fun changed() { main.post { listener?.invoke() } }

    fun send(context: Context, me: String, uri: Uri, dest: String) {
        val app = context.applicationContext
        val (name, _) = FileService.describe(app, uri)
        val mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
        val s = Send(me, name, dest)
        sends.add(0, s)
        changed()
        scope.launch {
            val tmp = File.createTempFile("drive", ".tmp", app.cacheDir)
            try {
                app.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                    ?: throw IllegalStateException("Couldn't read that file")
                val id = FileService.upload(tmp, name, mime, onProgress = { done, total ->
                    val p = if (total > 0) (done * 100 / total).toInt() else 0
                    if (p != s.percent) { s.percent = p; changed() }
                })
                post("/inbox/send", mine(app, me).put("fileId", id).put("name", name).put("size", tmp.length()).put("mime", mime).put("dest", dest))
                s.fileId = id
                s.stage = Stage.WAITING
            } catch (e: Exception) {
                s.error = e.message ?: "Couldn't send it"
                s.stage = Stage.FAILED
            } finally {
                tmp.delete()
                changed()
            }
        }
    }

    // The drive takes a file off its queue only after saving it.
    fun markSaved(me: String, queued: Set<String>, sentBefore: List<Send>) {
        sentBefore.filter { it.account == me && it.stage == Stage.WAITING && it.fileId !in queued }.forEach { it.stage = Stage.DONE }
    }

    fun notifyLogin(context: Context, me: String) {
        if (secret(context, me) == null) return
        val open = PendingIntent.getActivity(
            context, NOTIF_ID, Intent(context, MatrixFilesActivity::class.java).putExtra("username", me),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Someone is logging in to your USB drive")
            .setContentText("Is this you? Tap to check.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(5 * 60 * 1000L)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n) } catch (e: SecurityException) { }
    }
    fun clearLoginNotice(context: Context) { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
}
