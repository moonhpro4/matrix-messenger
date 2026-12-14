package com.moonlight.matrixmessenger

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

object Outbox {

    class Pending(
        val localId: String,
        val from: String,
        val to: String,
        val kind: Kind,
        val name: String,
        val mime: String,
        val durationMs: Long = 0,
        val waveform: ByteArray = ByteArray(0),
        val createdAt: Long = System.currentTimeMillis() / 1000
    ) {
        @Volatile var progress: Float = 0f
        @Volatile var status: String = "Sending…"
        @Volatile var failed: Boolean = false
        @Volatile var size: Long = 0
        @Volatile var cancelled: Boolean = false
        internal var source: File? = null
        internal var uri: Uri? = null
    }

    enum class Kind { VOICE, FILE, GIF, STICKER }

    const val BIG_UPLOAD_BYTES = 500L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val kv = CloudflareKvClient()
    private val messageService = MessageService(kv)

    val pending = CopyOnWriteArrayList<Pending>()

    var listener: (() -> Unit)? = null

    fun forChat(me: String, other: String): List<Pending> =
        pending.filter { it.from == me && it.to == other }

    private fun changed() = main.post { listener?.invoke() }

    fun sendVoice(context: Context, from: String, to: String, rec: VoiceRecorder.Result) {
        val p = Pending(
            "local-" + System.nanoTime(), from, to, Kind.VOICE, "voice.m4a", "audio/mp4",
            rec.durationMs, rec.waveform
        )
        p.source = rec.file
        p.size = rec.file.length()
        pending.add(p)
        changed()
        process(context.applicationContext, p)
    }

    fun sendFile(context: Context, from: String, to: String, uri: Uri, name: String, mime: String, size: Long) {
        val p = Pending("local-" + System.nanoTime(), from, to, Kind.FILE, name, mime)
        p.uri = uri
        p.size = size
        p.status = "Preparing…"
        pending.add(p)
        changed()
        process(context.applicationContext, p)
    }

    fun sendImage(context: Context, from: String, to: String, file: File, mime: String, sticker: Boolean) {
        val ext = if (mime.contains("gif")) "gif" else mime.substringAfter("/", "png")
        val p = Pending("local-" + System.nanoTime(), from, to,
            if (sticker) Kind.STICKER else Kind.GIF, "image.$ext", mime)
        p.source = file
        p.size = file.length()
        pending.add(p)
        changed()
        process(context.applicationContext, p)
    }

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
        // A voice note's recording is ours to delete, a picked file's temp copy too.
        p.source?.delete()
        changed()
    }

    // The X on a file that's still uploading.
    fun cancel(p: Pending) = discard(p)

    private fun process(app: Context, p: Pending) {
        scope.launch {
            try {
                // 1. Keep our own copy on this phone (the server won't keep one).
                val local = p.source ?: run {
                    val uri = p.uri ?: throw IllegalStateException("Nothing to send")
                    val tmp = LocalMedia.newTempFile(app, ".tmp")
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
                    if (tmp.length() > FileService.MAX_FILE_BYTES) {
                        tmp.delete()
                        throw IllegalStateException("That file is bigger than 2 GB")
                    }
                    p.size = tmp.length()
                    p.source = tmp
                    tmp
                }

                // 2. Upload in chunks.
                p.status = "Sending…"
                changed()
                var lastPing = 0L
                val fileId = FileService.upload(local, p.name, p.mime, onProgress = { sent, total ->
                    p.progress = if (total > 0) sent.toFloat() / total else 0f
                    if (System.currentTimeMillis() - lastPing > 250) {
                        lastPing = System.currentTimeMillis()
                        changed()
                    }
                }, isCancelled = { p.cancelled })
                if (p.cancelled) throw FileService.CancelledException()

                // 3. Move our copy into place under the new id, then post the message.
                val name = when (p.kind) {
                    Kind.VOICE -> "voice.m4a"
                    else -> p.name
                }
                LocalMedia.adoptSent(app, local, fileId, name)
                p.source = null
                val text = when (p.kind) {
                    Kind.VOICE -> MessageContent.Voice(fileId, p.durationMs, p.waveform, p.size).toMessageText()
                    Kind.FILE -> MessageContent.File(fileId, p.name, p.mime, p.size).toMessageText()
                    Kind.GIF, Kind.STICKER ->
                        MessageContent.Image(fileId, p.size, p.mime, p.kind == Kind.STICKER).toMessageText()
                }
                messageService.sendMessage(p.from, p.to, text)
                pending.remove(p)
                changed()
            } catch (e: Exception) {
                if (p.cancelled) {
                    p.source?.delete()
                    return@launch
                }
                p.failed = true
                p.status = "Not sent: ${e.message ?: "connection problem"}. Tap to retry"
                changed()
            }
        }
    }
}
