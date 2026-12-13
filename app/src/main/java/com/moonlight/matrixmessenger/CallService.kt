package com.moonlight.matrixmessenger

import java.time.Instant

enum class CallStatus { RINGING, ANSWERED, DECLINED, ENDED, MISSED }

data class CallFlag(
    val caller: String,
    val callee: String,
    val status: CallStatus,
    val startedAt: Long,
    val answeredAt: Long? = null,
    val endedAt: Long? = null
) {
    fun toJson(): String {
        val answeredPart = answeredAt?.toString() ?: "null"
        val endedPart = endedAt?.toString() ?: "null"
        return """{"caller":"${esc(caller)}","callee":"${esc(callee)}","status":"${status.name}","startedAt":$startedAt,"answeredAt":$answeredPart,"endedAt":$endedPart}"""
    }

    companion object {
        fun fromJson(json: String): CallFlag {
            val map = SimpleJson.parseObject(json)
            return CallFlag(
                caller = map["caller"] as String,
                callee = map["callee"] as String,
                status = CallStatus.valueOf(map["status"] as String),
                startedAt = (map["startedAt"] as String).toLong(),
                answeredAt = (map["answeredAt"] as String?)?.toLong(),
                endedAt = (map["endedAt"] as String?)?.toLong()
            )
        }

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

class CallService(private val kv: KvStore) {

    private fun callKey(callee: String) = "call:${callee.trim().toLowerCase(java.util.Locale.ROOT)}"

    fun startCall(caller: String, callee: String): CallFlag {
        val flag = CallFlag(
            caller = caller.trim().toLowerCase(java.util.Locale.ROOT),
            callee = callee.trim().toLowerCase(java.util.Locale.ROOT),
            status = CallStatus.RINGING,
            startedAt = Instant.now().epochSecond
        )
        kv.put(callKey(callee), flag.toJson())
        return flag
    }

    // Background poller calls this to check if there's a call waiting.
    fun checkIncomingCall(username: String): CallFlag? {
        val json = kv.get(callKey(username)) ?: return null
        val flag = CallFlag.fromJson(json)
        return if (flag.status == CallStatus.RINGING) flag else null
    }

    fun answerCall(callee: String) {
        val json = kv.get(callKey(callee)) ?: return
        val flag = CallFlag.fromJson(json)
        val updated = flag.copy(status = CallStatus.ANSWERED, answeredAt = Instant.now().epochSecond)
        kv.put(callKey(callee), updated.toJson())
    }

    fun declineCall(callee: String) {
        val json = kv.get(callKey(callee)) ?: return
        val flag = CallFlag.fromJson(json)
        val updated = flag.copy(status = CallStatus.DECLINED, endedAt = Instant.now().epochSecond)
        kv.put(callKey(callee), updated.toJson())
    }

    fun checkCallStatus(callee: String): CallFlag? {
        val json = kv.get(callKey(callee)) ?: return null
        return CallFlag.fromJson(json)
    }

    fun endCall(callee: String) {
        val json = kv.get(callKey(callee)) ?: return
        val flag = CallFlag.fromJson(json)
        val updated = flag.copy(status = CallStatus.ENDED, endedAt = Instant.now().epochSecond)
        kv.put(callKey(callee), updated.toJson())
    }

    fun markMissed(callee: String) {
        val json = kv.get(callKey(callee)) ?: return
        val flag = CallFlag.fromJson(json)
        if (flag.status == CallStatus.RINGING) {
            val updated = flag.copy(status = CallStatus.MISSED, endedAt = Instant.now().epochSecond)
            kv.put(callKey(callee), updated.toJson())
        }
    }

    private fun offerKey(callee: String) = "call-offer:${callee.trim().toLowerCase(java.util.Locale.ROOT)}"
    private fun answerKey(caller: String) = "call-answer:${caller.trim().toLowerCase(java.util.Locale.ROOT)}"
    private fun iceKey(target: String, from: String) =
        "call-ice:${target.trim().toLowerCase(java.util.Locale.ROOT)}:${from.trim().toLowerCase(java.util.Locale.ROOT)}"

    // Caller writes their SDP offer for the callee to pick up.
    fun sendOffer(callee: String, sdp: String) {
        kv.put(offerKey(callee), sdp)
    }

    // Callee polls for the caller's SDP offer.
    fun getOffer(callee: String): String? = kv.get(offerKey(callee))

    // Callee writes their SDP answer for the caller to pick up.
    fun sendAnswer(caller: String, sdp: String) {
        kv.put(answerKey(caller), sdp)
    }

    // Caller polls for the callee's SDP answer.
    fun getAnswer(caller: String): String? = kv.get(answerKey(caller))

    fun addIceCandidate(target: String, from: String, candidateJson: String) {
        val key = iceKey(target, from)
        val existing = kv.get(key)
        val list = if (existing != null) splitJsonObjects(existing).toMutableList() else mutableListOf()
        list.add(candidateJson)
        kv.put(key, "[" + list.joinToString(",") + "]")
    }

    fun getIceCandidates(target: String, from: String): List<String> {
        val json = kv.get(iceKey(target, from)) ?: return emptyList()
        return splitJsonObjects(json)
    }

    fun clearSignaling(caller: String, callee: String) {
        kv.delete(offerKey(callee))
        kv.delete(answerKey(caller))
        kv.delete(iceKey(callee, caller))
        kv.delete(iceKey(caller, callee))
    }

    private fun splitJsonObjects(json: String): List<String> {
        val trimmed = json.trim().removePrefix("[").removeSuffix("]").trim()
        if (trimmed.isEmpty()) return emptyList()

        val objects = mutableListOf<String>()
        var depth = 0
        val sb = StringBuilder()
        for (c in trimmed) {
            if (c == '{') depth++
            if (c == '}') depth--
            sb.append(c)
            if (depth == 0 && c == '}') {
                objects.add(sb.toString())
                sb.clear()
            }
        }
        return objects
    }
}
