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

object LocalMedia {

    enum class State { READY, DOWNLOADING, DELETED_BY_ME, UNAVAILABLE, WAITING }

    private const val PREFS = "matrix_media"
    private const val KEY_DELETED = "deleted"
    private const val KEY_GONE = "gone"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    // fileId -> progress 0..1 for downloads in flight.
    val downloading = ConcurrentHashMap<String, Float>()
    private val failedAttempts = ConcurrentHashMap<String, Int>()

    var listener: (() -> Unit)? = null

    fun dir(context: Context): File {
        val d = context.getExternalFilesDir("Matrix Media") ?: File(context.filesDir, "media")
        d.mkdirs()
        return d
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120).ifBlank { "file" }

    // Where fileId is (or will be) stored.
    fun fileFor(context: Context, fileId: String, name: String): File =
        File(dir(context), "${fileId}_${safeName(name)}")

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
            // Voice messages from before: put them in Documents too (each only once).
            index.forEach { (id, f) -> if (f.name.endsWith("_voice.m4a")) exportVoice(context, id, f, null) }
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

    // ---------- voice messages: a copy in Documents/Matrix Messenger/Voice Messages ----------
    // (Android 10 and up.) The app plays its own copy; this one is for you, and it stays
    // even if the app is uninstalled. Deleting the message or chat removes it too.
    private fun voiceKey(fileId: String) = "voiceDoc:$fileId"

    fun exportVoice(context: Context, fileId: String, file: File, who: String?) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val app = context.applicationContext
        if (prefs(app).getString(voiceKey(fileId), null) != null) return
        scope.launch {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.US).format(java.util.Date(file.lastModified()))
            val label = safeName(if (who.isNullOrBlank()) stamp else "$stamp $who").replace("@", " at ")
            val resolver = app.contentResolver
            val collection = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
            for (mime in listOf("audio/mp4", "application/octet-stream")) {
                try {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "$label - $fileId.m4a")
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Matrix Messenger/Voice Messages")
                    }
                    val uri = resolver.insert(collection, values) ?: continue
                    try {
                        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    } catch (e: Exception) {
                        resolver.delete(uri, null, null)
                        continue
                    }
                    prefs(app).edit().putString(voiceKey(fileId), uri.toString()).apply()
                    return@launch
                } catch (e: Exception) {
                    // Some phones only take audio in Documents under a general type: try that next.
                }
            }
        }
    }

    private fun removeExportedVoice(context: Context, fileId: String) {
        val uri = prefs(context).getString(voiceKey(fileId), null) ?: return
        try { context.contentResolver.delete(Uri.parse(uri), null, null) } catch (e: Exception) { }
        prefs(context).edit().remove(voiceKey(fileId)).apply()
    }

    fun deleteFromPhone(context: Context, fileId: String) {
        removeExportedVoice(context, fileId)
        find(context, fileId)?.delete()
        index.remove(fileId)
        addToSet(context, KEY_DELETED, fileId)
        notifyChanged()
    }

    // Adopts a file we just sent: moves it into place under its new fileId.
    fun adoptSent(context: Context, temp: File, fileId: String, name: String): File {
        val dest = fileFor(context, fileId, name)
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
        index[fileId] = dest
        if (name == "voice.m4a") exportVoice(context, fileId, dest, "sent")
        return dest
    }

    fun newTempFile(context: Context, suffix: String): File =
        File.createTempFile("outgoing", suffix, dir(context))

    // me/sender let a file that's gone from the server be asked for again.
    fun autoDownload(context: Context, fileId: String, name: String, size: Long, me: String? = null, sender: String? = null) {
        val app = context.applicationContext
        val current = state(app, fileId)
        if (current == State.UNAVAILABLE && me != null && sender != null) FileResend.request(me, sender, fileId)
        if (current != State.WAITING) return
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
                if (name == "voice.m4a") exportVoice(app, fileId, dest, sender?.let { "from " + it.substringBefore("@") })
                try { FileService.ack(fileId) } catch (e: Exception) { /* server will expire it anyway */ }
            } catch (e: FileService.FileGoneException) {
                addToSet(app, KEY_GONE, fileId)
                if (me != null && sender != null) FileResend.request(me, sender, fileId)
            } catch (e: Exception) {
                failedAttempts[fileId] = (failedAttempts[fileId] ?: 0) + 1
                delay(5000) // allow a retry on a later refresh
            } finally {
                downloading.remove(fileId)
                notifyChanged()
            }
        }
    }

    fun retry(context: Context, fileId: String, name: String, size: Long) {
        failedAttempts.remove(fileId)
        autoDownload(context, fileId, name, size)
    }

    private fun notifyChanged() {
        main.post { listener?.invoke() }
    }

    // Opens a file with whatever app on the phone handles its type.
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
