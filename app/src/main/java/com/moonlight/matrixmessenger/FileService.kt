package com.moonlight.matrixmessenger

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

object FileService {

    const val MAX_FILE_BYTES = 2048L * 1024 * 1024 // 2 GB (matches MAX_FILE_BYTES on the server)

    class CancelledException : IOException("Cancelled")

    class FileGoneException : IOException("This file is no longer on the server")

    private val base get() = CloudflareKvClient.SERVER_BASE

    // The free host can take ~1 minute to wake from sleep, so API calls get a long timeout.
    private const val API_TIMEOUT_MS = 90_000

    // Reads display name and size of a picked file.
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

    private const val PARALLEL_PARTS = 4

    fun upload(
        file: File,
        name: String,
        mime: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): String {
        val size = file.length()
        require(size > 0) { "The file is empty" }
        require(size <= MAX_FILE_BYTES) { "File is too large (max 2 GB)" }

        val initBody = JSONObject().put("filename", name).put("mimetype", mime).put("size", size).toString()
        val init = JSONObject(request("POST", "$base/files/init", initBody.toByteArray(), "application/json"))
        val fileId = init.getString("fileId")
        val chunkSize = init.optLong("chunkSize", 8L * 1024 * 1024).coerceAtLeast(64L * 1024)

        if (init.optBoolean("parallel", false)) {
            uploadParts(file, fileId, size, chunkSize, onProgress, isCancelled)
        } else {
            uploadInOrder(file, fileId, size, chunkSize, onProgress, isCancelled)
        }
        if (isCancelled()) cancel(fileId)
        request("POST", "$base/files/$fileId/complete", ByteArray(0), "application/json")
        return fileId
    }

    private fun cancel(fileId: String): Nothing {
        try { delete(fileId) } catch (e: Exception) { /* the server clears it later */ }
        throw CancelledException()
    }

    // Several parts at once, each written to its own place on the server.
    private fun uploadParts(
        file: File, fileId: String, size: Long, chunkSize: Long,
        onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean
    ) {
        val total = ((size + chunkSize - 1) / chunkSize).toInt()
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        val sent = java.util.concurrent.atomic.AtomicLong(0)
        val failure = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
        val workers = (1..minOf(PARALLEL_PARTS, total)).map {
            Thread {
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        val buf = ByteArray(chunkSize.toInt())
                        while (failure.get() == null) {
                            val index = next.getAndIncrement()
                            if (index >= total) break
                            val start = index * chunkSize
                            val len = minOf(chunkSize, size - start).toInt()
                            raf.seek(start)
                            raf.readFully(buf, 0, len)
                            var tries = 0
                            while (true) {
                                if (isCancelled()) throw CancelledException()
                                try {
                                    putPart(fileId, index, buf, len)
                                    break
                                } catch (e: FileGoneException) {
                                    throw e
                                } catch (e: IOException) {
                                    if (isCancelled()) throw CancelledException()
                                    if (++tries > 6) throw e
                                    Thread.sleep(1000L * tries)
                                }
                            }
                            onProgress(sent.addAndGet(len.toLong()), size)
                        }
                    }
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                }
            }.apply { start() }
        }
        workers.forEach { it.join() }
        failure.get()?.let { e ->
            if (e is CancelledException || isCancelled()) cancel(fileId)
            throw e
        }
    }

    private fun putPart(fileId: String, index: Int, buf: ByteArray, len: Int) {
        val conn = URL("$base/files/$fileId/part?index=$index").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setFixedLengthStreamingMode(len)
            conn.outputStream.use { it.write(buf, 0, len) }
            val code = conn.responseCode
            (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
            when {
                code in 200..299 -> return
                code == 410 -> throw FileGoneException()
                else -> throw IOException("Upload failed ($code)")
            }
        } finally {
            conn.disconnect()
        }
    }

    // Older servers take one chunk at a time, in order.
    private fun uploadInOrder(
        file: File, fileId: String, size: Long, chunkSize: Long,
        onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean
    ) {
        RandomAccessFile(file, "r").use { raf ->
            var offset = 0L
            var failures = 0
            val buf = ByteArray(chunkSize.toInt())
            while (offset < size) {
                if (isCancelled()) cancel(fileId)
                val len = minOf(chunkSize, size - offset).toInt()
                raf.seek(offset)
                raf.readFully(buf, 0, len)
                try {
                    val resp = JSONObject(putChunk(fileId, offset, buf, len))
                    offset = resp.getLong("received")
                    failures = 0
                    onProgress(offset, size)
                } catch (e: ChunkOutOfStepException) {
                    offset = e.received // server tells us where to carry on
                } catch (e: FileGoneException) {
                    throw e
                } catch (e: IOException) {
                    // Dropped connection: wait a moment, ask the server how much
                    // it has, and resume from there.
                    if (++failures > 6) throw e
                    Thread.sleep(1500L * failures)
                    offset = status(fileId)?.optLong("received", offset) ?: offset
                }
            }
        }
    }

    private class ChunkOutOfStepException(val received: Long) : IOException("out of step")

    private fun putChunk(fileId: String, offset: Long, buf: ByteArray, len: Int): String {
        val conn = URL("$base/files/$fileId/chunk?offset=$offset").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setFixedLengthStreamingMode(len)
            conn.outputStream.use { it.write(buf, 0, len) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            when {
                code in 200..299 -> return text
                code == 409 && text.contains("received") ->
                    throw ChunkOutOfStepException(JSONObject(text).getLong("received"))
                code == 410 -> throw FileGoneException()
                else -> throw IOException("Upload failed ($code): $text")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun status(fileId: String): JSONObject? = try {
        JSONObject(request("GET", "$base/files/$fileId/status", null, null))
    } catch (e: Exception) {
        null
    }

    fun download(fileId: String, dest: File, expectedSize: Long, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val part = File(dest.parentFile, dest.name + ".part")
        val conn = URL("$base/files/$fileId/download").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            val code = conn.responseCode
            if (code == 410 || code == 404) throw FileGoneException()
            if (code !in 200..299) throw IOException("Download failed ($code)")
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, expectedSize)
                    }
                }
            }
            if (expectedSize > 0 && part.length() != expectedSize) {
                part.delete()
                throw IOException("Download was cut off, will retry")
            }
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
        } finally {
            conn.disconnect()
            if (part.exists() && !dest.exists()) part.delete()
        }
    }

    // Recipient has the file: the server deletes its copy.
    // Says the server's own copy isn't needed; true once the cloud has the file.
    fun ackStored(fileId: String): Boolean = try {
        JSONObject(request("POST", "$base/files/$fileId/ack", ByteArray(0), "application/json")).optBoolean("stored")
    } catch (e: Exception) { false }

    fun ack(fileId: String) {
        request("POST", "$base/files/$fileId/ack", ByteArray(0), "application/json")
    }

    // Removes the file from the server (e.g. sender cancels).
    fun delete(fileId: String) {
        try {
            request("DELETE", "$base/files/$fileId", null, null)
        } catch (e: Exception) { /* best effort */ }
    }

    private fun request(method: String, url: String, body: ByteArray?, contentType: String?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        val used = Session.sign(conn)
        try {
            conn.requestMethod = method
            conn.connectTimeout = API_TIMEOUT_MS
            conn.readTimeout = API_TIMEOUT_MS
            if (body != null) {
                conn.doOutput = true
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            Session.check(used, code)
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            if (code == 410) throw FileGoneException()
            if (code == 507) throw IOException("The server is out of space right now. Try again later.")
            if (code !in 200..299) throw IOException("Server error ($code): $text")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
