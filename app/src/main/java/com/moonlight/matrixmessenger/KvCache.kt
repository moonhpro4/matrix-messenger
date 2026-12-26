package com.moonlight.matrixmessenger

import android.content.Context
import java.io.File
import java.security.MessageDigest

// A copy of what the server last told us, kept on this phone. When there's no connection, the app
// reads from here so your chats, messages, contacts and profiles still show. It's updated every
// time the server answers, so it only ever holds real, already-seen data.
object KvCache {
    @Volatile private var dir: File? = null

    fun init(context: Context) {
        dir = File(context.filesDir, "kvcache").apply { mkdirs() }
    }

    private fun fileFor(key: String): File? {
        val d = dir ?: return null
        val name = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(d, name)
    }

    fun save(key: String, value: String) {
        val f = fileFor(key) ?: return
        try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(value)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (e: Exception) { /* a cache miss later is harmless */ }
    }

    fun load(key: String): String? =
        try { fileFor(key)?.takeIf { it.exists() }?.readText() } catch (e: Exception) { null }

    fun remove(key: String) {
        try { fileFor(key)?.delete() } catch (e: Exception) { }
    }
}
