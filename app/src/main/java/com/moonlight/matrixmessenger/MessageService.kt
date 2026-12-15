package com.moonlight.matrixmessenger

import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

data class ChatMessage(
    val id: String,
    val from: String, // full identity, e.g. "waseem@matrix.fun"
    val text: String,
    val timestamp: Long,
    val edited: Boolean = false
) {
    fun toJson(): String {
        val editedPart = if (edited) ",\"edited\":true" else ""
        return """{"id":"${esc(id)}","from":"${esc(from)}","text":"${esc(text)}","timestamp":$timestamp$editedPart}"""
    }

    companion object {
        fun fromJson(json: String): ChatMessage {
            val map = SimpleJson.parseObject(json)
            return ChatMessage(
                id = map["id"] as String,
                from = map["from"] as String,
                text = map["text"] as String,
                timestamp = (map["timestamp"] as String).toLong(),
                edited = (map["edited"] as String?) == "true"
            )
        }

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

class MessageService(private val kv: KvStore) {

    companion object {
        private val WRITE_LOCK = Any()
    }

    private val authService = AuthService(kv)

    private fun normalize(fullIdentity: String): String =
        Identity.parse(fullIdentity)?.full() ?: fullIdentity.trim().lowercase()

    // Deterministic conversation key regardless of who's "from" or "to".
    private fun conversationKey(userA: String, userB: String): String {
        val sorted = listOf(normalize(userA), normalize(userB)).sorted()
        return "messages:${sorted[0]}:${sorted[1]}"
    }

    private val contactService = ContactService(kv)

    fun sendMessage(from: String, to: String, text: String): ChatMessage {
        val key = conversationKey(from, to)
        val message = ChatMessage(
            id = generateId(),
            from = normalize(from),
            text = text,
            timestamp = Instant.now().epochSecond
        )
        // Several files can finish at once: write one at a time so none is lost.
        synchronized(WRITE_LOCK) {
            val existing = getAllMessages(from, to).toMutableList()
            existing.add(message)
            kv.put(key, encodeMessages(existing))
        }

        // Auto-add both people as contacts of each other, so a first
        // message pops up on both sides without needing to add first.
        contactService.addContact(normalize(from), normalize(to))
        contactService.addContact(normalize(to), normalize(from))

        // Verified-badge trigger: if the OFFICIAL matrix account sends the
        // secret phrase to someone, that recipient becomes verified.
        if (AuthService.isOfficialAccount(from) &&
            text.trim().equals(AuthService.VERIFIED_TRIGGER_PHRASE, ignoreCase = true)
        ) {
            authService.markVerified(normalize(to))
        }

        return message
    }

    // Full history for this conversation.
    fun getAllMessages(userA: String, userB: String): List<ChatMessage> {
        val json = kv.get(conversationKey(userA, userB)) ?: return emptyList()
        return decodeMessages(json)
    }

    fun replaceConversation(userA: String, userB: String, messages: List<ChatMessage>) {
        kv.put(conversationKey(userA, userB), encodeMessages(messages))
    }

    // Changes the text of one of your own messages.
    fun editMessage(me: String, other: String, id: String, newText: String): Boolean {
        return synchronized(WRITE_LOCK) {
            val all = getAllMessages(me, other)
            val target = all.firstOrNull { it.id == id && it.from == normalize(me) } ?: return false
            replaceConversation(me, other, all.map { if (it === target) it.copy(text = newText, edited = true) else it })
            true
        }
    }

    // Deletes one of your own messages for both people, for good (nothing is kept).
    fun deleteForEveryone(me: String, other: String, id: String): ChatMessage? {
        return synchronized(WRITE_LOCK) {
            val all = getAllMessages(me, other)
            val target = all.firstOrNull { it.id == id && it.from == normalize(me) } ?: return null
            replaceConversation(me, other, all.filter { it !== target })
            target
        }
    }

    // Deletes a whole chat for both people, and the files sent in it, to free up space.
    // Returns the ids of those files (so this phone's copies can be removed too).
    fun deleteConversation(me: String, other: String): List<String> {
        val ids = synchronized(WRITE_LOCK) {
            val all = getAllMessages(me, other)
            kv.delete(conversationKey(me, other))
            all.mapNotNull { m ->
                when (val c = MessageContent.parse(m.text)) {
                    is MessageContent.Voice -> c.fileId
                    is MessageContent.File -> c.fileId
                    is MessageContent.Image -> c.fileId
                    else -> null
                }
            }
        }
        ids.forEach { FileService.delete(it) }
        return ids
    }

    fun getNewMessages(userA: String, userB: String, sinceTimestamp: Long): List<ChatMessage> {
        return getAllMessages(userA, userB).filter { it.timestamp > sinceTimestamp }
    }

    private fun encodeMessages(messages: List<ChatMessage>): String {
        return "[" + messages.joinToString(",") { it.toJson() } + "]"
    }

    private fun decodeMessages(json: String): List<ChatMessage> {
        val trimmed = json.trim().removePrefix("[").removeSuffix("]").trim()
        if (trimmed.isEmpty()) return emptyList()

        val objects = mutableListOf<String>()
        var depth = 0
        val sb = StringBuilder()
        for (c in trimmed) {
            if (depth == 0 && sb.isEmpty() && c != '{') continue // skip separators between objects
            if (c == '{') depth++
            if (c == '}') depth--
            sb.append(c)
            if (depth == 0 && c == '}') {
                objects.add(sb.toString())
                sb.clear()
            }
        }
        return objects.map { ChatMessage.fromJson(it) }
    }

    private fun generateId(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
