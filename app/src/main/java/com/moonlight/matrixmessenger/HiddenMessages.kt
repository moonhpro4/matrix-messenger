package com.moonlight.matrixmessenger

import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

// Messages someone deleted "for me": hidden only on their own account,
// on every device they log in to.
object HiddenMessages {
    private val kv = CloudflareKvClient()
    private val ids = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loadedFor: String? = null

    private fun key(me: String) = "hidden:" + (Identity.parse(me)?.keyPrefix() ?: me.trim().lowercase())

    fun all(): Set<String> = ids

    // Blocking: call from a background thread.
    fun load(me: String) {
        if (loadedFor == me) return
        val json = try { kv.get(key(me)) } catch (e: Exception) { return }
        ids.clear()
        if (json != null) {
            val arr = try { JSONArray(json) } catch (e: Exception) { JSONArray() }
            for (i in 0 until arr.length()) ids.add(arr.optString(i))
        }
        loadedFor = me
    }

    // Blocking: call from a background thread.
    fun hide(me: String, id: String) {
        load(me)
        ids.add(id)
        val latest = try { kv.get(key(me))?.let { JSONArray(it) } } catch (e: Exception) { null } ?: JSONArray()
        val merged = HashSet<String>()
        for (i in 0 until latest.length()) merged.add(latest.optString(i))
        merged.addAll(ids)
        kv.put(key(me), JSONArray(merged.toList()).toString())
    }

    fun reset() {
        ids.clear()
        loadedFor = null
    }
}
