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

    // The server says another phone has taken over: this one lets go.
    fun forget(context: Context, me: String) { secretFile(context, me).delete() }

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

    // ---- lost the old phone: this one takes over after a day ----
    private fun ticketFile(context: Context, me: String) = File(context.noBackupFilesDir, "drivereset-" + me.replace(Regex("[^a-z0-9@._+-]"), "_"))
    private fun ticket(context: Context, me: String) = ticketFile(context, me).takeIf { it.exists() }?.let { try { JSONObject(it.readText()) } catch (e: Exception) { null } }
    // When this phone can take over (this phone's clock), or null if it hasn't asked.
    fun takeOverAt(context: Context, me: String): Long? = ticket(context, me)?.optLong("at")

    fun askTakeOver(context: Context, me: String, password: String) {
        val j = post("/phone/reset", JSONObject().put("account", me).put("password", password))
        ticketFile(context, me).writeText(JSONObject().put("ticket", j.getString("ticket")).put("at", System.currentTimeMillis() + j.getLong("waitMs")).toString())
    }
    // True once this phone has taken over. Throws if the request was stopped.
    fun tryTakeOver(context: Context, me: String): Boolean {
        val t = ticket(context, me) ?: return false
        try {
            secretFile(context, me).writeText(post("/phone/reset/finish", JSONObject().put("account", me).put("ticket", t.getString("ticket"))).getString("secret"))
        } catch (e: Refused) {
            if (e.code == 425) return false
            if (e.code == 410) ticketFile(context, me).delete()
            throw e
        }
        ticketFile(context, me).delete()
        return true
    }
    fun stopTakeOver(context: Context, me: String, password: String) { post("/phone/reset/stop", mine(context, me).put("password", password)) }

    private fun mine(context: Context, me: String) =
        JSONObject().put("account", me).put("secret", secret(context, me) ?: throw IllegalStateException("Turn on Matrix Files first"))

    // room: the biggest file that fits right now, or null if the drive hasn't said yet.
    data class Status(val paired: Boolean, val queued: Set<String>, val room: Long?, val maxFile: Long?, val resetIn: Long?)
    fun status(context: Context, me: String): Status {
        val j = post("/status", mine(context, me))
        val ids = j.optJSONArray("queuedIds") ?: JSONArray()
        return Status(j.optBoolean("paired"), (0 until ids.length()).map { ids.getString(it) }.toSet(),
            if (j.isNull("room")) null else j.getLong("room"), if (j.isNull("maxFile")) null else j.getLong("maxFile"),
            if (j.isNull("resetIn")) null else j.getLong("resetIn"))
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
                val size = sizeOf(app, uri)
                val st = status(app, me)
                if (st.room != null && size > st.room) {
                    val fat = st.maxFile != null && size > st.maxFile
                    throw IllegalStateException(if (fat) "This drive is FAT32, which can't hold files over 4 GB"
                        else "This is ${MessageContent.formatSize(size)}, but the drive has room for ${MessageContent.formatSize(st.room)}")
                }
                val ids = JSONArray()
                var done = 0L
                (app.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Couldn't read that file")).use { input ->
                    while (true) {
                        val n = copyPiece(input, tmp)
                        if (n == 0L) break
                        val before = done
                        ids.put(sendPiece(tmp, name, mime) { sent ->
                            val p = ((before + sent) * 100 / size).toInt().coerceIn(0, 100)
                            if (p != s.percent) { s.percent = p; changed() }
                        })
                        done += n
                    }
                }
                if (done != size) throw IllegalStateException("The file changed while it was being sent")
                post("/inbox/send", mine(app, me).put("fileId", ids.getString(0)).put("pieces", ids).put("name", name).put("size", size).put("mime", mime).put("dest", dest))
                s.fileId = ids.getString(0)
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

    private const val PIECE = 32L * 1024 * 1024

    private fun sizeOf(app: Context, uri: Uri): Long {
        val told = FileService.describe(app, uri).second
        if (told > 0) return told
        // Some apps don't say: count it.
        val buf = ByteArray(256 * 1024)
        var n = 0L
        app.contentResolver.openInputStream(uri)?.use { while (true) { val r = it.read(buf); if (r < 0) break; n += r } }
        return n.also { if (it == 0L) throw IllegalStateException("The file is empty") }
    }

    private fun copyPiece(input: java.io.InputStream, to: File): Long {
        val buf = ByteArray(256 * 1024)
        var n = 0L
        to.outputStream().use { out ->
            while (n < PIECE) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), PIECE - n).toInt())
                if (r < 0) break
                out.write(buf, 0, r)
                n += r
            }
        }
        return n
    }

    // Uploads one piece, trying again if the connection drops, then waits until it's in cloud
    // storage so a huge file never piles up on the server's own small disk.
    private suspend fun sendPiece(piece: File, name: String, mime: String, onSent: (Long) -> Unit): String {
        var tries = 0
        while (true) {
            try {
                val id = FileService.upload(piece, name, mime, onProgress = { sent, _ -> onSent(sent) })
                for (i in 1..60) { if (FileService.ackStored(id)) break; kotlinx.coroutines.delay(1000) }
                return id
            } catch (e: Exception) {
                if (++tries >= 6) throw e
                kotlinx.coroutines.delay(tries * 3000L)
            }
        }
    }

    // The drive takes a file off its queue only after saving it.
    fun markSaved(me: String, queued: Set<String>, sentBefore: List<Send>) {
        sentBefore.filter { it.account == me && it.stage == Stage.WAITING && it.fileId !in queued }.forEach { it.stage = Stage.DONE }
    }

    fun notifyLogin(context: Context, me: String) =
        notice(context, me, "Someone is logging in to your USB drive", "Is this you? Tap to check.", 5 * 60 * 1000L)
    fun notifyTakeOver(context: Context, me: String) =
        notice(context, me, "Another phone wants to use Matrix Files", "Not you? Tap to stop it.", 24 * 3600 * 1000L)

    private fun notice(context: Context, me: String, title: String, message: String, lasts: Long) {
        if (secret(context, me) == null) return
        val open = PendingIntent.getActivity(
            context, NOTIF_ID, Intent(context, MatrixFilesActivity::class.java).putExtra("username", me),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(lasts)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n) } catch (e: SecurityException) { }
    }
    fun clearLoginNotice(context: Context) { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
}
