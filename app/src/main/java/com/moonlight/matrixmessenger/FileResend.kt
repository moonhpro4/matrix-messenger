package com.moonlight.matrixmessenger

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

// When a received file is gone from the server (it restarted, or the file
// expired), the recipient asks for it again and the sender's phone, which
// still has its copy, uploads it again and points the message at the new copy.
//
//   resendreq:<sender>  list of {"id", "by"} waiting for the sender's phone
//   resend:<fileId>     {"state": requested | done | missing, "newId"}
object FileResend {

    enum class State { REQUESTED, DONE, MISSING }

    private val kv = CloudflareKvClient()
    private val messages = MessageService(kv)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    private val states = ConcurrentHashMap<String, State>()
    private val asked = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastHandled = 0L
    @Volatile private var lastRefreshed = 0L
    @Volatile private var handling = false

    var listener: (() -> Unit)? = null

    fun state(fileId: String): State? = states[fileId]

    private fun prefix(identity: String) = Identity.parse(identity)?.keyPrefix() ?: identity.trim().lowercase()

    // Recipient side: ask the sender's phone for this file again.
    fun request(me: String, sender: String, fileId: String) {
        if (sender == me || !asked.add(fileId)) return
        scope.launch {
            try {
                val existing = kv.get("resend:$fileId")?.let { JSONObject(it) }
                if (existing != null) {
                    states[fileId] = parseState(existing.optString("state"))
                    changed()
                    return@launch
                }
                kv.put("resend:$fileId", JSONObject()
                    .put("state", "requested").put("by", me).put("to", sender)
                    .put("at", System.currentTimeMillis()).toString())
                val key = "resendreq:${prefix(sender)}"
                val list = kv.get(key)?.let { JSONArray(it) } ?: JSONArray()
                val already = (0 until list.length()).any { list.optJSONObject(it)?.optString("id") == fileId }
                if (!already) {
                    list.put(JSONObject().put("id", fileId).put("by", me))
                    kv.put(key, list.toString())
                }
                states[fileId] = State.REQUESTED
                changed()
            } catch (e: Exception) {
                asked.remove(fileId) // try again on a later refresh
            }
        }
    }

    // Recipient side: see whether requested files came back or can't be sent.
    fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastRefreshed < 30_000) return
        lastRefreshed = now
        val pending = states.filterValues { it == State.REQUESTED }.keys
        if (pending.isEmpty()) return
        scope.launch {
            var any = false
            for (id in pending) {
                try {
                    val o = kv.get("resend:$id")?.let { JSONObject(it) } ?: continue
                    val s = parseState(o.optString("state"))
                    if (s != states[id]) { states[id] = s; any = true }
                } catch (e: Exception) { /* next time */ }
            }
            if (any) changed()
        }
    }

    // Sender side: upload again anything people asked for.
    fun handleRequests(context: Context, me: String) {
        val now = System.currentTimeMillis()
        if (handling || now - lastHandled < 20_000) return
        lastHandled = now
        handling = true
        val app = context.applicationContext
        scope.launch {
            try {
                val key = "resendreq:${prefix(me)}"
                val list = kv.get(key)?.let { JSONArray(it) } ?: return@launch
                if (list.length() == 0) return@launch
                val handled = mutableSetOf<String>()
                for (i in 0 until list.length()) {
                    val req = list.optJSONObject(i) ?: continue
                    val id = req.optString("id")
                    val by = req.optString("by")
                    if (id.isBlank() || by.isBlank()) { handled.add(id); continue }
                    try {
                        resendOne(app, me, by, id)
                        handled.add(id)
                    } catch (e: Exception) {
                        // Network trouble: leave it for next time.
                    }
                }
                if (handled.isNotEmpty()) {
                    val latest = kv.get(key)?.let { JSONArray(it) } ?: JSONArray()
                    val keep = JSONArray()
                    for (i in 0 until latest.length()) {
                        val o = latest.optJSONObject(i) ?: continue
                        if (o.optString("id") !in handled) keep.put(o)
                    }
                    if (keep.length() == 0) kv.delete(key) else kv.put(key, keep.toString())
                }
            } catch (e: Exception) {
                // Try again on the next poll.
            } finally {
                handling = false
            }
        }
    }

    private fun resendOne(app: Context, me: String, other: String, oldId: String) {
        val all = messages.getAllMessages(me, other)
        val msg = all.lastOrNull { it.from == Identity.parse(me)?.full() && it.text.contains(oldId) }
        val local = LocalMedia.find(app, oldId)
        if (msg == null || local == null) {
            mark(oldId, "missing", null)
            return
        }
        val (name, mime) = when (val c = MessageContent.parse(msg.text)) {
            is MessageContent.Voice -> "voice.m4a" to "audio/mp4"
            is MessageContent.File -> c.name to c.mime
            is MessageContent.Image -> local.name.substringAfter("${oldId}_") to c.mime
            else -> { mark(oldId, "missing", null); return }
        }
        val newId = FileService.upload(local, name, mime)
        LocalMedia.adoptSent(app, local, newId, local.name.substringAfter("${oldId}_").ifBlank { name })

        // Read again right before writing so a message sent meanwhile isn't lost.
        val fresh = messages.getAllMessages(me, other)
        messages.replaceConversation(me, other, fresh.map {
            if (it.id == msg.id) it.copy(text = it.text.replace(oldId, newId)) else it
        })
        mark(oldId, "done", newId)
    }

    private fun mark(id: String, state: String, newId: String?) {
        val o = JSONObject().put("state", state).put("at", System.currentTimeMillis())
        if (newId != null) o.put("newId", newId)
        kv.put("resend:$id", o.toString())
    }

    private fun parseState(s: String) = when (s) {
        "done" -> State.DONE
        "missing" -> State.MISSING
        else -> State.REQUESTED
    }

    private fun changed() = main.post { listener?.invoke() }
}
