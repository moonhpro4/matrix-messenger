package com.moonlight.matrixmessenger

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends and receives files (photos, videos, APKs, archives... up to 2 GB).
 *
 * Files are NOT stored in the chat message and do NOT pass through the
 * server's memory. The flow is:
 *   1. ask matrix-server for a one-time upload URL   (POST /files/init)
 *   2. stream the file straight to cloud storage      (PUT <uploadUrl>)
 *   3. tell the server it finished                    (POST /files/:id/complete)
 * The chat message then only carries a small [FileRef].
 *
 * All functions block — call them from a background thread / coroutine.
 */
object FileService {

    const val MAX_FILE_BYTES = 2048L * 1024 * 1024 // 2 GB (matches MAX_FILE_BYTES on the server)

    /** The lightweight reference that goes inside a chat message. */
    data class FileRef(
        val fileId: String,
        val filename: String,
        val mimetype: String,
        val size: Long
    ) {
        /** Compact text form to embed in a message: "[[FILE:id|name|mime|size]]" */
        fun toMessageText(): String =
            "$FILE_MARKER${fileId}|${filename.replace("|", "_")}|${mimetype}|${size}]]"

        companion object {
            fun fromMessageText(text: String): FileRef? {
                if (!text.startsWith(FILE_MARKER) || !text.endsWith("]]")) return null
                val parts = text.removePrefix(FILE_MARKER).removeSuffix("]]").split("|")
                if (parts.size != 4) return null
                val size = parts[3].toLongOrNull() ?: return null
                return FileRef(parts[0], parts[1], parts[2], size)
            }
        }
    }

    const val FILE_MARKER = "[[FILE:"

    private val base get() = CloudflareKvClient.SERVER_BASE

    // The free host can take ~1 minute to wake from sleep, so API calls get a long timeout.
    private const val API_TIMEOUT_MS = 90_000

    /** Reads display name and size of a picked file. */
    fun describe(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = c.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0) name = c.getString(n) ?: name
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
            }
        }
        return name to size
    }

    /**
     * Uploads [uri] and returns the reference to put in the message.
     * [onProgress] gets (bytesSent, totalBytes).
     */
    fun upload(
        context: Context,
        uri: Uri,
        mimetypeHint: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): FileRef {
        val (name, size) = describe(context, uri)
        require(size > 0) { "Could not read the file size" }
        require(size <= MAX_FILE_BYTES) { "File is too large (max 2 GB)" }
        val mime = mimetypeHint ?: context.contentResolver.getType(uri) ?: "application/octet-stream"

        // 1. init
        val initBody = JSONObject()
            .put("filename", name).put("mimetype", mime).put("size", size).toString()
        val init = JSONObject(postJson("$base/files/init", initBody))
        val fileId = init.getString("fileId")
        val uploadUrl = init.getString("uploadUrl")
        val headers = init.optJSONObject("uploadHeaders")

        // 2. stream straight to storage (never loads the whole file into memory)
        val conn = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.setFixedLengthStreamingMode(size)
            headers?.keys()?.forEach { k -> conn.setRequestProperty(k, headers.getString(k)) }
            context.contentResolver.openInputStream(uri)!!.use { input ->
                conn.outputStream.use { out ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        onProgress(sent, size)
                    }
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
                throw RuntimeException("Upload failed ($code): $err")
            }
        } finally {
            conn.disconnect()
        }

        // 3. complete
        postJson("$base/files/$fileId/complete", "")
        return FileRef(fileId, name, mime, size)
    }

    /** Downloads a file to [dest]. Redirects to storage are followed automatically. */
    fun download(ref: FileRef, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val conn = URL("$base/files/${ref.fileId}/download").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            if (conn.responseCode !in 200..299) {
                throw RuntimeException("Download failed (${conn.responseCode})")
            }
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, ref.size)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Removes the file from server storage. */
    fun delete(fileId: String) {
        val conn = URL("$base/files/$fileId").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "DELETE"
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun postJson(url: String, body: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw RuntimeException("Server error ($code): $text")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
