package com.moonlight.matrixmessenger

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import android.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Sends one file to the paired drive as fast as possible. On the same network the drive takes it
// straight from this phone (encrypted). Otherwise several pieces at a time go straight to cloud
// storage, and the drive saves each one while the next are still on their way.
class DriveSend(
    private val source: Source,
    private val name: String, private val mime: String, private val dest: String,
    private val post: (String, JSONObject) -> JSONObject,      // to the server, as this phone; throws Gone on 410
    private val relay: (ByteArray) -> String,                  // the slower way through the server
    private val onProgress: (sent: Long, wifi: Boolean) -> Unit,
    private val pieceSize: Int = PIECE,
    private val addresses: () -> List<String> = { DirectLine.addresses() }
) {
    interface Source { val size: Long; fun read(at: Long, into: ByteArray, count: Int) } // reads exactly [count] bytes
    class Gone : IOException("The drive no longer wants this file")

    private val count = ((source.size + pieceSize - 1) / pieceSize).toInt()
    private val given = BooleanArray(count)     // the drive took it over wifi
    private val uploaded = BooleanArray(count)  // it's in the cloud
    private val busy = BooleanArray(count)
    private val wanted = HashSet<Int>()         // the drive asked for these through the cloud
    private val counted = BooleanArray(count)
    private val sent = AtomicLong(0)
    private val lastWifi = AtomicLong(0)
    @Volatile private var met = false           // the drive has reached this phone directly
    @Volatile private var gone = false
    @Volatile private var failure: Exception? = null
    @Volatile var fileId = ""; private set

    private fun len(i: Int) = minOf(pieceSize.toLong(), source.size - i.toLong() * pieceSize).toInt()
    private fun quiet() = System.currentTimeMillis() - lastWifi.get()
    private fun done(i: Int, wifi: Boolean) {
        synchronized(counted) { if (counted[i]) return; counted[i] = true }
        onProgress(sent.addAndGet(len(i).toLong()), wifi)
    }

    // Blocking. True: the drive has saved it. False: all of it is in the cloud, waiting for the drive.
    fun run(): Boolean {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val lan = try { addresses() } catch (e: Exception) { emptyList() }
        val j = post("/send/start", JSONObject().put("name", name).put("size", source.size).put("mime", mime).put("dest", dest)
            .put("pieceSize", pieceSize).put("key", Base64.encodeToString(key, Base64.NO_WRAP)).put("lan", JSONArray(lan)))
        fileId = j.getString("fileId")
        // An open drive gets a moment to reach this phone directly before the cloud is used.
        lastWifi.set(if (j.optBoolean("online") && lan.isNotEmpty()) System.currentTimeMillis() else 0)
        DirectLine.offer(fileId, DirectLine.Offer(key, source, pieceSize, count, { met = true; lastWifi.set(System.currentTimeMillis()) }) { i ->
            synchronized(busy) { given[i] = true }
            done(i, true)
        })
        val workers = (0 until minOf(MOST_AT_ONCE, count)).map { n -> Thread { work(n) }.apply { isDaemon = true; start() } }
        try {
            var lastAnswer = System.currentTimeMillis()
            while (true) {
                failure?.let { throw it }
                if (gone) return true
                if (synchronized(busy) { uploaded.all { it } }) return false
                try {
                    val s = post("/send/state", JSONObject().put("fileId", fileId))
                    lastAnswer = System.currentTimeMillis()
                    if (s.optBoolean("gone")) {
                        if (synchronized(busy) { (0 until count).all { given[it] || uploaded[it] } }) return true
                        throw IOException("The drive stopped this file")
                    }
                    s.optJSONArray("want")?.let { w -> synchronized(busy) { for (k in 0 until w.length()) if (!uploaded[w.getInt(k)]) wanted.add(w.getInt(k)) } }
                } catch (e: Gone) { throw e
                } catch (e: IOException) {
                    if (e.message == "The drive stopped this file") throw e
                    if (System.currentTimeMillis() - lastAnswer > 10 * 60_000) throw IOException("No connection")
                }
                Thread.sleep(700)
            }
        } catch (e: Exception) {
            try { post("/send/cancel", JSONObject().put("fileId", fileId)) } catch (x: Exception) { }
            throw e
        } finally {
            gone = true
            DirectLine.withdraw(fileId)
            workers.forEach { it.interrupt() }
        }
    }

    // The next piece the cloud should get, or -1 while the drive is taking them over wifi.
    private fun next(): Int = synchronized(busy) {
        val q = quiet()
        for (i in 0 until count) {
            if (busy[i] || uploaded[i]) continue
            if (i in wanted || (q > (if (met) 5000 else 1500) && !given[i]) || q > 30_000) { busy[i] = true; return i }
        }
        -1
    }

    // More at a time while pieces go up quickly, fewer when the connection can't keep up.
    @Volatile private var atOnce = 8
    @Synchronized private fun pace(ms: Long) { atOnce = (if (ms < 8000) atOnce + 2 else if (ms > 20_000) atOnce - 2 else atOnce).coerceIn(3, MOST_AT_ONCE) }

    private fun work(n: Int) {
        val buf = ByteArray(64 * 1024)
        while (!gone && failure == null) {
            val i = if (n < atOnce) next() else -1
            if (i < 0) { try { Thread.sleep(100) } catch (e: InterruptedException) { return }; continue }
            try {
                val began = System.currentTimeMillis()
                upload(i, buf)
                pace(System.currentTimeMillis() - began)
                synchronized(busy) { uploaded[i] = true; busy[i] = false; wanted.remove(i) }
                done(i, false)
            } catch (e: Exception) {
                synchronized(busy) { busy[i] = false }
                if (gone || e is InterruptedException) return
                failure = e
            }
        }
    }

    private fun upload(i: Int, buf: ByteArray) {
        var tries = 0
        while (true) {
            try {
                val links = if (tries % 3 == 2) null else post("/send/links", JSONObject().put("fileId", fileId).put("indexes", JSONArray().put(i))).optJSONArray("links")
                val piece = if (links != null) {
                    val l = links.getJSONObject(0)
                    put(l, i, buf)
                    l.getString("fileId")
                } else relay(ByteArray(len(i)).also { source.read(i.toLong() * pieceSize, it, it.size) })
                post("/send/ready", JSONObject().put("fileId", fileId).put("index", i).put("piece", piece))
                return
            } catch (e: Gone) { gone = true; return
            } catch (e: IOException) {
                if (gone || ++tries >= 9) throw e
                Thread.sleep(minOf(8000L, 700L * tries))
            }
        }
    }

    private fun put(link: JSONObject, i: Int, buf: ByteArray) {
        val conn = URL(link.getString("url")).openConnection() as HttpURLConnection
        conn.requestMethod = "PUT"
        conn.doOutput = true
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        link.optJSONObject("headers")?.let { h -> for (k in h.keys()) conn.setRequestProperty(k, h.getString(k)) }
        conn.setFixedLengthStreamingMode(len(i))
        var at = i.toLong() * pieceSize
        var left = len(i)
        conn.outputStream.use { out ->
            while (left > 0) {
                val n = minOf(buf.size, left)
                source.read(at, buf, n)
                out.write(buf, 0, n)
                at += n; left -= n
            }
        }
        val code = conn.responseCode
        (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { s -> while (s.read(buf) >= 0) { /* so the connection is used again */ } }
        if (code !in 200..299) throw IOException("Cloud error ($code)")
    }

    companion object {
        const val PIECE = 8 * 1024 * 1024
        private const val MOST_AT_ONCE = 16
    }
}

// The direct line: a tiny server the drive can fetch from on the same network. It only knows the
// files being sent right now, and everything it gives out is encrypted with that file's own key.
object DirectLine {
    class Offer(val key: ByteArray, val source: DriveSend.Source, val pieceSize: Int, val count: Int, val onAsked: () -> Unit, val onGiven: (Int) -> Unit)
    private val offers = ConcurrentHashMap<String, Offer>()
    private var server: ServerSocket? = null
    private val atOnce = Semaphore(4)                         // pieces in memory
    private val spare = java.util.concurrent.ConcurrentLinkedQueue<Array<ByteArray>>()

    fun offer(id: String, o: Offer) { offers[id] = o }
    fun withdraw(id: String) {
        offers.remove(id)
        if (offers.isEmpty()) spare.clear()
    }

    @Synchronized private fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(0, 64)
        server = s
        Thread {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                Thread { try { c.use { talk(it) } } catch (e: Exception) { /* the drive asks again */ } }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        return s.localPort
    }

    // This phone's addresses on wifi, cable or its own hotspot (not the mobile network).
    fun addresses(): List<String> {
        val ips = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.matches(Regex("^(rmnet|ccmni|pdp|tun|ppp|clat|v4-).*")) }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
        return if (ips.isEmpty()) emptyList() else port().let { p -> ips.take(6).map { "$it:$p" } }
    }

    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == 10) return sb.toString().trimEnd()
            if (sb.length > 2000) throw IOException("bad request")
            sb.append(c.toChar())
        }
    }

    private fun talk(socket: Socket) {
        socket.soTimeout = 30_000
        socket.tcpNoDelay = true
        val input = socket.getInputStream().buffered()
        val out = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
        while (true) {
            val path = (line(input) ?: return).split(" ").takeIf { it.size == 3 && it[0] == "GET" }?.get(1)?.split("/") ?: return
            while ((line(input) ?: return).isNotEmpty()) { /* headers */ }
            val o = path.getOrNull(1)?.let { offers[it] }
            val i = path.getOrNull(2)?.toIntOrNull()
            fun head(code: String, length: Int) = out.write("HTTP/1.1 $code\r\nContent-Type: application/octet-stream\r\nContent-Length: $length\r\n\r\n".toByteArray())
            if (o != null && path[2] == "hello") {
                o.onAsked()
                head("200 OK", path[1].length)
                out.write(path[1].toByteArray())
            } else if (o != null && i != null && i in 0 until o.count) {
                o.onAsked()
                val n = minOf(o.pieceSize.toLong(), o.source.size - i.toLong() * o.pieceSize).toInt()
                atOnce.acquire()
                try {
                    // Buffers are used again: a new pair for every piece would keep the phone busy cleaning up.
                    val b = spare.poll()?.takeIf { it[0].size >= n } ?: arrayOf(ByteArray(n), ByteArray(n + 16))
                    o.source.read(i.toLong() * o.pieceSize, b[0], n)
                    val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(o.key, "AES"), GCMParameterSpec(128, nonce))
                    c.updateAAD("${path[1]}/$i".toByteArray())
                    val m = c.doFinal(b[0], 0, n, b[1], 0)
                    head("200 OK", 12 + m)
                    out.write(nonce)
                    var at = 0
                    while (at < m) { val k = minOf(256 * 1024, m - at); out.write(b[1], at, k); at += k; o.onAsked() }
                    out.flush()
                    if (offers.isNotEmpty()) spare.offer(b)
                } finally { atOnce.release() }
                o.onGiven(i)
            } else head("404 Not Found", 0)
            out.flush()
        }
    }
}
