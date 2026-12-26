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

    // ---------- a copy in a "Matrix Backup" folder you can see ----------
    // Videos and subtitles (.srt) go to Matrix Backup/Movies; music, audio, voice notes and
    // everything else go to Matrix Backup. It stays even if the app is uninstalled, and it's
    // written once per file. On Android 10+ it needs no permission.
    private const val BACKUP = "Matrix Backup"
    private fun backupKey(fileId: String) = "backup:$fileId"

    private val VIDEO_EXT = setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "3g2", "avi", "flv", "ts", "mts", "m2ts", "mpg", "mpeg", "wmv")
    private fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

    private fun guessMime(ext: String): String = when (ext) {
        in VIDEO_EXT -> "video/" + when (ext) { "mov" -> "quicktime"; "mkv" -> "x-matroska"; "avi" -> "x-msvideo"; "3gp", "3g2" -> "3gpp"; "m4v" -> "mp4"; else -> ext }
        "mp3" -> "audio/mpeg"; "m4a", "aac" -> "audio/mp4"; "wav" -> "audio/x-wav"
        "ogg", "oga", "opus" -> "audio/ogg"; "flac" -> "audio/flac"; "amr" -> "audio/amr"; "wma" -> "audio/x-ms-wma"
        "mid", "midi" -> "audio/midi"
        "srt" -> "application/x-subrip"
        "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    // Both voice and every other media file go to the right place, by their name.
    private fun exportAny(context: Context, fileId: String, file: File, name: String, who: String?) {
        val app = context.applicationContext
        if (prefs(app).getString(backupKey(fileId), null) != null) return
        val ext = extOf(name)
        val toMovies = ext in VIDEO_EXT || ext == "srt"
        val display: String
        val mime: String
        if (name == "voice.m4a") {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.US).format(java.util.Date(file.lastModified()))
            display = safeName((if (who.isNullOrBlank()) stamp else "$stamp $who").replace("@", " at ")) + " - $fileId.m4a"
            mime = "audio/mp4"
        } else {
            val base = safeName(name.substringBeforeLast('.', name))
            display = base + " - " + fileId + (if (ext.isBlank()) "" else ".$ext")
            mime = guessMime(ext)
        }
        scope.launch { saveToBackup(app, backupKey(fileId), display, toMovies, mime, file) }
    }

    private fun saveToBackup(app: Context, prefKey: String, display: String, toMovies: Boolean, mime: String, file: File) {
        if (prefs(app).getString(prefKey, null) != null) return
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val resolver = app.contentResolver
                val collection = android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, display)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/$BACKUP" + if (toMovies) "/Movies" else "")
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: return
                try {
                    resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    resolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) {
                    try { resolver.delete(uri, null, null) } catch (x: Exception) { }
                    return
                }
                prefs(app).edit().putString(prefKey, uri.toString()).apply()
            } else {
                // Older Android: straight into the public Downloads folder (needs the storage permission).
                val base = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), BACKUP + if (toMovies) "/Movies" else "")
                base.mkdirs()
                val dest = File(base, display)
                file.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
                prefs(app).edit().putString(prefKey, dest.absolutePath).apply()
            }
        } catch (e: Exception) { /* no permission or no space: the in-app copy still works */ }
    }

    private fun removeExported(context: Context, fileId: String) {
        val value = prefs(context).getString(backupKey(fileId), null) ?: return
        try {
            if (value.startsWith("content:")) context.contentResolver.delete(Uri.parse(value), null, null)
            else File(value).delete()
        } catch (e: Exception) { }
        prefs(context).edit().remove(backupKey(fileId)).apply()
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
        val keys = p.all.keys.filter { it.startsWith("backup:") || it.startsWith("voiceDoc:") || it.startsWith("mediaDoc:") }
        for (k in keys) p.getString(k, null)?.let { v ->
            try { if (v.startsWith("content:")) app.contentResolver.delete(Uri.parse(v), null, null) else File(v).delete() } catch (e: Exception) { }
        }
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
