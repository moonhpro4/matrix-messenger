package com.moonlight.matrixmessenger

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

// WhatsApp-style outbox. Everything you send waits here until it has actually gone through. If you're offline, it stays and
// goes out by itself the moment you're back online — texts, voice notes, pictures and files alike.
// The queue is saved to disk, so it survives closing the app.
object Outbox {

    class Pending(
        val localId: String,
        val from: String,
        val to: String,
        val kind: Kind,
        val name: String,
        val mime: String,
        val text: String = "",
        val durationMs: Long = 0,
        val waveform: ByteArray = ByteArray(0),
        val createdAt: Long = System.currentTimeMillis() / 1000
    ) {
        @Volatile var progress: Float = 0f
        @Volatile var status: String = "Sending…"
        @Volatile var failed: Boolean = false
        @Volatile var size: Long = 0
        @Volatile var cancelled: Boolean = false
        // The copy we keep to send; for media it lives in the outbox folder so it survives a restart.
        internal var source: File? = null
        internal var uri: Uri? = null
    }

    enum class Kind { TEXT, VOICE, FILE, GIF, STICKER }

    const val BIG_UPLOAD_BYTES = 500L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val kv = CloudflareKvClient()
    private val messageService = MessageService(kv)

    val pending = CopyOnWriteArrayList<Pending>()
    private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())

    var listener: (() -> Unit)? = null   // fired often (progress): just redraw
    var onSent: (() -> Unit)? = null      // fired when an item finishes: reload messages

    private var storeDir: File? = null
    @Volatile private var appCtx: Context? = null
    private fun outboxDir(app: Context): File =
        (storeDir ?: File(app.filesDir, "outbox").also { storeDir = it }).apply { mkdirs() }
    private fun queueFile(app: Context) = File(app.filesDir, "outbox.json")

    fun find(localId: String): Pending? = pending.firstOrNull { it.localId == localId }

    fun forChat(me: String, other: String): List<Pending> =
        pending.filter { it.from == me && it.to == other }

    private fun changed() = main.post { listener?.invoke() }
    private fun sentOne() = main.post { onSent?.invoke() }

    // ---------- enqueue ----------

    fun sendText(context: Context, from: String, to: String, text: String) {
        val p = Pending("local-" + System.nanoTime(), from, to, Kind.TEXT, "text", "text/plain", text = text)
        add(context, p)
    }

    fun sendVoice(context: Context, from: String, to: String, rec: VoiceRecorder.Result) {
        val p = Pending("local-" + System.nanoTime(), from, to, Kind.VOICE, "voice.m4a", "audio/mp4", durationMs = rec.durationMs, waveform = rec.waveform)
        p.source = keep(context, rec.file, p.localId, copy = false) // the recording is ours to move
        p.size = p.source?.length() ?: 0
        add(context, p)
    }

    fun sendFile(context: Context, from: String, to: String, uri: Uri, name: String, mime: String, size: Long) {
        val p = Pending("local-" + System.nanoTime(), from, to, Kind.FILE, name, mime)
        p.uri = uri
        p.size = size
        p.status = "Preparing…"
        add(context, p)
    }

    fun sendImage(context: Context, from: String, to: String, file: File, mime: String, sticker: Boolean) {
        val ext = if (mime.contains("gif")) "gif" else mime.substringAfter("/", "png")
        val p = Pending("local-" + System.nanoTime(), from, to, if (sticker) Kind.STICKER else Kind.GIF, "image.$ext", mime)
        p.source = keep(context, file, p.localId, copy = false)
        p.size = p.source?.length() ?: 0
        add(context, p)
    }

    private fun add(context: Context, p: Pending) {
        val app = context.applicationContext
        appCtx = app
        pending.add(p)
        save(app)
        changed()
        process(app, p)
    }

    // Moves (or copies) a payload into the outbox folder so it's still there after a restart.
    private fun keep(context: Context, src: File, localId: String, copy: Boolean): File {
        val dest = File(outboxDir(context.applicationContext), localId)
        try {
            if (!copy && src.renameTo(dest)) return dest
            src.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
            if (!copy) src.delete()
        } catch (e: Exception) { return src }
        return dest
    }

    // ---------- user actions ----------

    fun retry(context: Context, p: Pending) {
        if (!p.failed) return
        p.failed = false
        p.progress = 0f
        p.status = "Sending…"
        changed()
        process(context.applicationContext, p)
    }

    fun discard(p: Pending) {
        p.cancelled = true
        pending.remove(p)
        p.source?.takeIf { it.parentFile?.name == "outbox" }?.delete()
        appCtx?.let { save(it) }
        changed()
    }

    fun cancel(p: Pending) = discard(p)

    // ---------- the queue on disk ----------

    private fun save(app: Context) {
        try {
            val arr = JSONArray()
            for (p in pending) {
                arr.put(JSONObject().apply {
                    put("localId", p.localId); put("from", p.from); put("to", p.to); put("kind", p.kind.name)
                    put("name", p.name); put("mime", p.mime); put("text", p.text); put("durationMs", p.durationMs)
                    put("size", p.size); put("createdAt", p.createdAt)
                    put("waveform", Base64.encodeToString(p.waveform, Base64.NO_WRAP))
                    put("file", p.source?.absolutePath ?: "")
                })
            }
            queueFile(app).writeText(arr.toString())
        } catch (e: Exception) { /* a lost queue only means a manual resend */ }
    }

    // Called once at startup: bring back whatever didn't finish last time.
    fun load(context: Context) {
        val app = context.applicationContext
        appCtx = app
        storeDir = File(app.filesDir, "outbox")
        val f = queueFile(app)
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val kind = try { Kind.valueOf(o.getString("kind")) } catch (e: Exception) { continue }
                val p = Pending(o.getString("localId"), o.getString("from"), o.getString("to"), kind,
                    o.optString("name", "file"), o.optString("mime", "application/octet-stream"),
                    o.optString("text", ""), o.optLong("durationMs", 0),
                    Base64.decode(o.optString("waveform", ""), Base64.NO_WRAP), o.optLong("createdAt", System.currentTimeMillis() / 1000))
                p.size = o.optLong("size", 0)
                val path = o.optString("file", "")
                if (path.isNotEmpty()) { val src = File(path); if (src.exists()) p.source = src else if (kind != Kind.TEXT) continue }
                else if (kind != Kind.TEXT) continue // a media item with no saved payload can't be resent
                p.status = "Waiting to send…"
                pending.add(p)
            }
        } catch (e: Exception) { /* ignore a corrupt queue */ }
    }

    // Try to send everything that's waiting. Safe to call often.
    fun flush(context: Context) {
        if (!NetworkMonitor.online) return
        val app = context.applicationContext
        appCtx = app
        for (p in pending) if (!p.failed) process(app, p)
    }

    // ---------- sending ----------

    private fun process(app: Context, p: Pending) {
        if (p.cancelled || !inFlight.add(p.localId)) return
        scope.launch {
            try {
                when (p.kind) {
                    Kind.TEXT -> {
                        messageService.sendMessage(p.from, p.to, p.text)
                    }
                    else -> uploadAndPost(app, p)
                }
                pending.remove(p)
                save(app)
                changed()
                sentOne()
            } catch (e: FileService.CancelledException) {
                pending.remove(p)
                p.source?.delete()
                save(app)
                changed()
            } catch (e: StorageFullException) {
                fail(app, p, "Not sent: storage is full. Tap to retry")
            } catch (e: Exception) {
                val tooBig = e is IllegalStateException && (e.message?.contains("2 GB") == true)
                if (tooBig) {
                    fail(app, p, "Not sent: ${e.message}")
                } else if (p.cancelled) {
                    pending.remove(p); p.source?.delete(); save(app); changed()
                } else {
                    // Almost always just no connection: keep it and send when we're back.
                    p.status = "Waiting for connection…"
                    p.progress = 0f
                    changed()
                }
            } finally {
                inFlight.remove(p.localId)
            }
        }
    }

    private fun fail(app: Context, p: Pending, message: String) {
        p.failed = true
        p.status = message
        save(app)
        changed()
    }

    // Upload the payload, then post the message that points at it.
    private suspend fun uploadAndPost(app: Context, p: Pending) {
        // Make sure we have a local copy (a picked file is copied in now, so it survives a restart).
        val local = p.source ?: run {
            val uri = p.uri ?: throw IllegalStateException("Nothing to send")
            val tmp = File(outboxDir(app), p.localId)
            var copied = 0L
            var lastPing = 0L
            app.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (p.cancelled) throw FileService.CancelledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                        if (p.size > 0 && System.currentTimeMillis() - lastPing > 300) {
                            lastPing = System.currentTimeMillis()
                            p.status = "Preparing… ${(copied * 100 / p.size).coerceAtMost(100)}%"
                            changed()
                        }
                    }
                }
            } ?: throw IllegalStateException("Couldn't read that file")
            if (p.cancelled) { tmp.delete(); throw FileService.CancelledException() }
            if (tmp.length() > FileService.MAX_FILE_BYTES) { tmp.delete(); throw IllegalStateException("That file is bigger than 2 GB") }
            p.size = tmp.length()
            p.source = tmp
            save(app)
            tmp
        }

        p.status = "Sending…"
        changed()
        var lastPing = 0L
        val fileId = FileService.upload(local, p.name, p.mime, onProgress = { sent, total ->
            p.progress = if (total > 0) sent.toFloat() / total else 0f
            if (System.currentTimeMillis() - lastPing > 250) { lastPing = System.currentTimeMillis(); changed() }
        }, isCancelled = { p.cancelled })
        if (p.cancelled) throw FileService.CancelledException()

        val name = if (p.kind == Kind.VOICE) "voice.m4a" else p.name
        LocalMedia.adoptSent(app, local, fileId, name)
        p.source = null
        val text = when (p.kind) {
            Kind.VOICE -> MessageContent.Voice(fileId, p.durationMs, p.waveform, p.size).toMessageText()
            Kind.FILE -> MessageContent.File(fileId, p.name, p.mime, p.size).toMessageText()
            Kind.GIF, Kind.STICKER -> MessageContent.Image(fileId, p.size, p.mime, p.kind == Kind.STICKER).toMessageText()
            Kind.TEXT -> p.text
        }
        messageService.sendMessage(p.from, p.to, text)
    }

}
