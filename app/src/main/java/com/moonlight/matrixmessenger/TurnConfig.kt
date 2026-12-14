package com.moonlight.matrixmessenger

import org.json.JSONObject
import org.webrtc.PeerConnection
import java.net.HttpURLConnection
import java.net.URL

// Connection servers for calls: STUN, plus the TURN relay our server hands out
// (short-lived passwords) for networks where phones can't connect directly.
object TurnConfig {
    private val DEFAULT = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )
    @Volatile private var cached: List<PeerConnection.IceServer>? = null
    @Volatile private var cachedAt = 0L

    fun servers(): List<PeerConnection.IceServer> = cached ?: DEFAULT

    val fresh: Boolean get() = cached != null && System.currentTimeMillis() - cachedAt < 3 * 3600 * 1000L

    // Blocking: call from a background thread.
    fun refresh() {
        if (fresh) return
        try {
            val conn = URL(CloudflareKvClient.SERVER_BASE + "/turn").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val text = try { conn.inputStream.bufferedReader().readText() } finally { conn.disconnect() }
            val arr = JSONObject(text).getJSONArray("iceServers")
            val list = (0 until arr.length()).mapNotNull { i ->
                val s = arr.getJSONObject(i)
                val urls = s.opt("urls")
                val urlList = when (urls) {
                    is org.json.JSONArray -> (0 until urls.length()).map { urls.getString(it) }
                    is String -> listOf(urls)
                    else -> emptyList()
                }
                if (urlList.isEmpty()) return@mapNotNull null
                PeerConnection.IceServer.builder(urlList).apply {
                    s.optString("username").takeIf { it.isNotEmpty() }?.let { setUsername(it) }
                    s.optString("credential").takeIf { it.isNotEmpty() }?.let { setPassword(it) }
                }.createIceServer()
            }
            if (list.isNotEmpty()) {
                cached = list
                cachedAt = System.currentTimeMillis()
            }
        } catch (e: Exception) {
            // Offline or no relay: direct connections still work for most calls.
        }
    }

    fun prefetch() = Thread { refresh() }.start()

    // Before a call starts: wait a moment for fresh servers, but never long.
    fun ensure(maxWaitMs: Long = 4000) {
        if (fresh) return
        val t = Thread { refresh() }
        t.start()
        try { t.join(maxWaitMs) } catch (e: InterruptedException) { }
    }
}
