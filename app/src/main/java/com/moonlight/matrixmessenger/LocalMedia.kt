package com.moonlight.matrixmessenger

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Files sent and received in chats live only on the phone, in the app's
 * "Matrix Media" folder (the server deletes its copy once delivered).
 *
 * This object knows where each file is, remembers files the person deleted
 * from this phone, and automatically downloads incoming files the moment a
 * chat shows them ([autoDownload]).
 */
object LocalMedia {

    enum class State { READY, DOWNLOADING, DELETED_BY_ME, UNAVAILABLE, WAITING }

    private const val PREFS = "matrix_media"
    private const val KEY_DELETED = "deleted"
    private const val KEY_GONE = "gone"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    /** fileId -> progress 0..1 for downloads in flight. */
    val downloading = ConcurrentHashMap<String, Float>()
    private val failedAttempts = ConcurrentHashMap<String, Int>()

    /** Called on the main thread whenever a download starts, progresses or ends. */
    var listener: (() -> Unit)? = null

    fun dir(context: Context): File {
        val d = context.getExternalFilesDir("Matrix Media") ?: File(context.filesDir, "media")
        d.mkdirs()
        return d
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120).ifBlank { "file" }

    /** Where [fileId] is (or will be) stored. */
    fun fileFor(context: Context, fileId: String, name: String): File =
        File(dir(context), "${fileId}_${safeName(name)}")

    /** fileId -> file on this phone. Filled once from the folder, then kept up to date. */
    private val index = ConcurrentHashMap<String, File>()
    @Volatile private var indexed = false

    private fun ensureIndex(context: Context) {
        if (indexed) return
        synchronized(this) {
            if (indexed) return
            dir(context).listFiles()?.forEach { f ->
                if (!f.name.endsWith(".part") && f.name.contains("_")) index[f.name.substringBefore("_")] = f
            }
            indexed = true
        }
    }

    fun find(context: Context, fileId: String): File? {
        ensureIndex(context)
        val f = index[fileId] ?: return null
        if (!f.exists()) { index.remove(fileId); return null }
        return f
    }

    fun voiceFileFor(context: Context, fileId: String): File = fileFor(context, fileId, "voice.m4a")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun idSet(context: Context, key: String): Set<String> =
        prefs(context).getStringSet(key, emptySet()) ?: emptySet()

    private fun addToSet(context: Context, key: String, id: String) {
        val updated = idSet(context, key).toMutableSet().apply { add(id) }
        prefs(context).edit().putStringSet(key, updated).apply()
    }

    fun isDeletedByMe(context: Context, fileId: String) = idSet(context, KEY_DELETED).contains(fileId)

    fun state(context: Context, fileId: String): State = when {
        find(context, fileId) != null -> State.READY
        downloading.containsKey(fileId) -> State.DOWNLOADING
        isDeletedByMe(context, fileId) -> State.DELETED_BY_ME
        idSet(context, KEY_GONE).contains(fileId) -> State.UNAVAILABLE
        else -> State.WAITING
    }

    /** Deletes the file from this phone only, and remembers that the person did it. */
    fun deleteFromPhone(context: Context, fileId: String) {
        find(context, fileId)?.delete()
        index.remove(fileId)
        addToSet(context, KEY_DELETED, fileId)
        notifyChanged()
    }

    /** Adopts a file we just sent: moves it into place under its new fileId. */
    fun adoptSent(context: Context, temp: File, fileId: String, name: String): File {
        val dest = fileFor(context, fileId, name)
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
        index[fileId] = dest
        return dest
    }

    fun newTempFile(context: Context, suffix: String): File =
        File.createTempFile("outgoing", suffix, dir(context))

    /**
     * Downloads an incoming file right away if this phone doesn't have it yet,
     * then tells the server to delete its copy.
     */
    fun autoDownload(context: Context, fileId: String, name: String, size: Long) {
        val app = context.applicationContext
        if (state(app, fileId) != State.WAITING) return
        if ((failedAttempts[fileId] ?: 0) >= 3) return
        downloading[fileId] = 0f
        notifyChanged()
        scope.launch {
            try {
                val dest = fileFor(app, fileId, name)
                var lastPing = 0L
                FileService.download(fileId, dest, size) { got, total ->
                    downloading[fileId] = if (total > 0) got.toFloat() / total else 0f
                    val now = System.currentTimeMillis()
                    if (now - lastPing > 250) { lastPing = now; notifyChanged() }
                }
                index[fileId] = dest
                try { FileService.ack(fileId) } catch (e: Exception) { /* server will expire it anyway */ }
            } catch (e: FileService.FileGoneException) {
                addToSet(app, KEY_GONE, fileId)
            } catch (e: Exception) {
                failedAttempts[fileId] = (failedAttempts[fileId] ?: 0) + 1
                delay(5000) // allow a retry on a later refresh
            } finally {
                downloading.remove(fileId)
                notifyChanged()
            }
        }
    }

    /** Lets a person retry a download that failed (not one the server no longer has). */
    fun retry(context: Context, fileId: String, name: String, size: Long) {
        failedAttempts.remove(fileId)
        autoDownload(context, fileId, name, size)
    }

    private fun notifyChanged() {
        main.post { listener?.invoke() }
    }

    /** Opens a file with whatever app on the phone handles its type. */
    fun open(context: Context, file: File, mime: String): Boolean {
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime.ifBlank { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            false
        }
    }
}
