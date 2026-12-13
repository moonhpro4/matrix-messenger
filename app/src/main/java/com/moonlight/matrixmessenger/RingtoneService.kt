package com.moonlight.matrixmessenger

import java.util.Base64

data class RingtoneMeta(
    val id: String,
    val name: String,
    val sizeBytes: Int
) {
    fun toJson(): String {
        return """{"id":"${esc(id)}","name":"${esc(name)}","sizeBytes":$sizeBytes}"""
    }

    companion object {
        fun fromJson(json: String): RingtoneMeta {
            val map = SimpleJson.parseObject(json)
            return RingtoneMeta(
                id = map["id"] as String,
                name = map["name"] as String,
                sizeBytes = (map["sizeBytes"] as String).toInt()
            )
        }

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

class RingtoneService(private val kv: KvStore) {

    companion object {
        const val MAX_RINGTONE_BYTES = 25L * 1024 * 1024

        val BUILT_IN_RINGTONES = listOf(
            "Pulse (default)" to "ringtone",
            "Halloween Ringtone" to "halloween_ringtone",
            "Matone" to "matone",
            "Nerdeysen" to "nerdeysen",
            "Offical Matrix Ringtone" to "offical_matrix_ringtone",
            "Sus Ohio Ringotne" to "sus_ohio_ringotne",
            "Wieird Ringtone" to "wieird_ringtone"
        )
    }

    private fun listKey(owner: String) = "ringtones:${owner.trim().toLowerCase(java.util.Locale.ROOT)}"
    private fun audioKey(owner: String, id: String) = "ringtone-audio:${owner.trim().toLowerCase(java.util.Locale.ROOT)}:$id"
    private fun selectedKey(owner: String) = "ringtone-selected:${owner.trim().toLowerCase(java.util.Locale.ROOT)}"

    fun listCustomRingtones(owner: String): List<RingtoneMeta> {
        val json = kv.get(listKey(owner)) ?: return emptyList()
        return splitJsonObjects(json).mapNotNull {
            try { RingtoneMeta.fromJson(it) } catch (e: Exception) { null }
        }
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

    fun addCustomRingtone(owner: String, name: String, audioBytes: ByteArray): AuthResult {
        if (audioBytes.size > MAX_RINGTONE_BYTES) {
            return AuthResult.fail("That file is too large - please pick one under 2MB.")
        }
        if (name.isBlank()) return AuthResult.fail("Give your ringtone a name.")

        val id = generateId()
        val encoded = Base64.getEncoder().encodeToString(audioBytes)
        kv.put(audioKey(owner, id), encoded)

        val meta = RingtoneMeta(id, name.trim(), audioBytes.size)
        val existingMetaJson = kv.get(listKey(owner))
        val existingList = if (existingMetaJson != null) {
            splitJsonObjects(existingMetaJson).toMutableList()
        } else {
            mutableListOf()
        }
        existingList.add(meta.toJson())
        kv.put(listKey(owner), "[" + existingList.joinToString(",") + "]")

        return AuthResult.ok(id)
    }

    fun getCustomRingtoneAudio(owner: String, id: String): ByteArray? {
        val encoded = kv.get(audioKey(owner, id)) ?: return null
        return Base64.getDecoder().decode(encoded)
    }

    fun deleteCustomRingtone(owner: String, id: String) {
        val metaList = listCustomRingtones(owner).filter { it.id != id }
        kv.put(listKey(owner), "[" + metaList.joinToString(",") { it.toJson() } + "]")
        kv.delete(audioKey(owner, id))

        // If the deleted one was selected, fall back to the default.
        if (kv.get(selectedKey(owner)) == id) {
            kv.delete(selectedKey(owner))
        }
    }

    // Pass null/"default" to select the built-in bundled ringtone.
    fun setSelectedRingtone(owner: String, ringtoneId: String?) {
        if (ringtoneId == null || ringtoneId == "default") {
            kv.delete(selectedKey(owner))
        } else {
            kv.put(selectedKey(owner), ringtoneId)
        }
    }

    fun getSelectedRingtoneId(owner: String): String? {
        return kv.get(selectedKey(owner))
    }

    private fun generateId(): String {
        val bytes = ByteArray(9)
        java.security.SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
