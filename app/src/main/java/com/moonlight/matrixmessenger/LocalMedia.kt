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
            index.forEach { (id, f) -> exportAny(context, id, f, f.name.substringAfter("${id}_"), null) }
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

    private fun mediaKey(fileId: String) = "mediaDoc:$fileId"
    private val VIDEO_EXT = setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "3g2", "avi", "flv", "ts", "mts", "m2ts", "mpg", "mpeg", "wmv")
    private val MUSIC_EXT = setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "wma", "amr", "mid", "midi")
    private fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

    // Copies a saved file into Documents/Matrix Messenger/<folder> so it's yours to keep, even
    // if the app is uninstalled. Runs once per file (it remembers the saved copy's location).
    private fun exportToDocuments(app: Context, prefKey: String, displayName: String, folder: String, mimes: List<String>, file: File) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        if (prefs(app).getString(prefKey, null) != null) return
        scope.launch {
            val resolver = app.contentResolver
            val collection = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
            for (mime in mimes) {
                try {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Matrix Messenger/$folder")
                    }
                    val uri = resolver.insert(collection, values) ?: continue
                    try {
                        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    } catch (e: Exception) {
                        resolver.delete(uri, null, null)
                        continue
                    }
                    prefs(app).edit().putString(prefKey, uri.toString()).apply()
                    return@launch
                } catch (e: Exception) {
                    // Some phones only accept a general type in Documents: try that next.
                }
            }
        }
    }

    fun exportVoice(context: Context, fileId: String, file: File, who: String?) {
        val app = context.applicationContext
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.US).format(java.util.Date(file.lastModified()))
        val label = safeName(if (who.isNullOrBlank()) stamp else "$stamp $who").replace("@", " at ")
        exportToDocuments(app, voiceKey(fileId), "$label - $fileId.m4a", "Voice Messages", listOf("audio/mp4", "application/octet-stream"), file)
    }

    // Received videos go to Documents/Matrix Messenger/Videos, music to .../Music. Other
    // file types aren't copied out (they stay inside the app only).
    fun exportMedia(context: Context, fileId: String, file: File, name: String) {
        val app = context.applicationContext
        val ext = extOf(name)
        val folder: String
        val mime: String
        when {
            VIDEO_EXT.contains(ext) -> { folder = "Videos"; mime = "video/" + when (ext) { "mov" -> "quicktime"; "mkv" -> "x-matroska"; "avi" -> "x-msvideo"; else -> ext } }
            MUSIC_EXT.contains(ext) -> { folder = "Music"; mime = "audio/" + when (ext) { "m4a" -> "mp4"; "mp3" -> "mpeg"; else -> ext } }
            else -> return
        }
        val base = safeName(name.substringBeforeLast('.', name))
        exportToDocuments(app, mediaKey(fileId), "$base - $fileId.$ext", folder, listOf(mime, "application/octet-stream"), file)
    }

    // Both voice and video/music go to the right folder, by their file name.
    private fun exportAny(context: Context, fileId: String, file: File, name: String, who: String?) {
        // Only voice messages are copied to Documents; videos and music stay on the cloud and in the app.
        if (name == "voice.m4a") exportVoice(context, fileId, file, who)
    }

    private fun removeExported(context: Context, fileId: String) {
        for (key in listOf(voiceKey(fileId), mediaKey(fileId))) {
            val uri = prefs(context).getString(key, null) ?: continue
            try { context.contentResolver.delete(Uri.parse(uri), null, null) } catch (e: Exception) { }
            prefs(context).edit().remove(key).apply()
        }
    }

    // Total bytes of media saved inside the app (used for the weekly storage check).
    fun savedMediaBytes(context: Context): Long =
        dir(context).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    // "Delete everything": removes every saved file in the app and the copies in Documents.
    fun clearSavedMedia(context: Context) {
        val app = context.applicationContext
        dir(app).listFiles()?.forEach { it.delete() }
        index.clear()
        val p = prefs(app)
        val keys = p.all.keys.filter { it.startsWith("voiceDoc:") || it.startsWith("mediaDoc:") }
        for (k in keys) p.getString(k, null)?.let { try { app.contentResolver.delete(Uri.parse(it), null, null) } catch (e: Exception) { } }
        p.edit().apply { keys.forEach { remove(it) } }.apply()
        notifyChanged()
    }

    fun deleteFromPhone(context: Context, fileId: String) {
        removeExported(context, fileId)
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
        exportAny(context, fileId, dest, name, "sent")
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
                exportAny(app, fileId, dest, name, sender?.let { "from " + it.substringBefore("@") })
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
