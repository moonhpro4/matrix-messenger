package com.moonlight.matrixmessenger

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// The key the server gives this phone when you log in. It goes with every request, so the
// server knows whose chats it may hand over. Kept out of Android's cloud backup.
object Session {
    private var file: File? = null
    @Volatile var key: String? = null
        private set

    fun load(context: Context) {
        file = File(context.noBackupFilesDir, "session")
        key = file?.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }
    }
    fun save(newKey: String) { key = newKey; file?.writeText(newKey) }
    fun clear() { key = null; file?.delete() }

    // Android hides this header once it's set, so sign() returns the key it used.
    fun sign(conn: HttpURLConnection): String? = key?.also { conn.setRequestProperty("Authorization", "Bearer $it") }

    // The server no longer knows this key (e.g. the password was changed): log in again.
    fun check(used: String?, status: Int) { if (status == 401 && used != null && used == key) clear() }

    class Refused(message: String) : Exception(message)

    // Blocking. Saves the key when the server sends one.
    fun call(path: String, body: JSONObject): JSONObject {
        val conn = URL(CloudflareKvClient.SERVER_BASE + "/session" + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            sign(conn)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (code !in 200..299) throw Refused(json.optString("error").ifBlank { "Server error ($code)" })
            json.optString("session").takeIf { it.isNotEmpty() }?.let { save(it) }
            return json
        } finally { conn.disconnect() }
    }
}
