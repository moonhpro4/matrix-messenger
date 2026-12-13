package com.moonlight.matrixmessenger

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Builds a backup of every contact and message, and restores accounts from one.
 *
 * The backup is plain text inside, then squeezed with XZ (LZMA2) at the
 * strongest settings, so a typical account ends up a few KB. It can be
 * exported as a file and is also kept on the server (Neon) under
 * "backup:<subdomain>:<username>". If the server says it's full, only the
 * contacts are saved instead.
 *
 * Files and voice notes are not inside the backup (only their names), since
 * those live on the phones, not on the server.
 */
class BackupService(
    private val kv: KvStore,
    private val contactService: ContactService,
    private val messageService: MessageService
) {

    private val SECTION_MARKER = "=====MATRIX_MESSENGER_BACKUP====="
    private val CONTACT_MARKER = "--CONTACT--"
    private val MESSAGE_MARKER = "--MESSAGES--"

    enum class Saved { FULL, CONTACTS_ONLY }

    private fun cloudKey(owner: String) =
        "backup:" + (Identity.parse(owner)?.keyPrefix() ?: owner.trim().lowercase())

    /**
     * Builds the backup text for [owner]: every contact, and (unless
     * [contactsOnly]) every message in every conversation.
     */
    fun generateBackup(owner: String, contactsOnly: Boolean = false): String {
        val sb = StringBuilder()
        sb.append(SECTION_MARKER).append("\n")
        sb.append("Matrix Messenger Backup").append("\n")
        sb.append("Account: $owner").append("\n")
        sb.append("Type: ${if (contactsOnly) "contacts only" else "full"}").append("\n")
        sb.append("Generated: ${java.time.Instant.now()}").append("\n")
        sb.append(SECTION_MARKER).append("\n")
        sb.append("\n")

        for (contact in contactService.listContacts(owner)) {
            sb.append(CONTACT_MARKER).append("\n")
            sb.append(contact).append("\n")
            sb.append(MESSAGE_MARKER).append("\n")
            if (!contactsOnly) {
                for (msg in messageService.getAllMessages(owner, contact)) {
                    // Old voice messages carried the audio inside the text; that
                    // would make the backup huge, so keep a placeholder instead.
                    val text = if (msg.text.startsWith(MessageContent.LEGACY_VOICE_PREFIX)) "🎤 Voice message" else msg.text
                    // One line per message: newlines inside the text are escaped.
                    val safeText = text.replace("\\", "\\\\").replace("\n", "\\n")
                    sb.append("[${msg.timestamp}] ${msg.from}: $safeText").append("\n")
                }
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    // ---------------- ultra compression ----------------

    /** XZ at maximum effort. The dictionary is sized to the data, so phones don't run out of memory. */
    fun compress(text: String): ByteArray {
        val input = text.toByteArray(Charsets.UTF_8)
        var dict = LZMA2Options.DICT_SIZE_MIN
        while (dict < input.size && dict < 16 * 1024 * 1024) dict *= 2
        val opts = LZMA2Options(9).apply {
            dictSize = dict
            niceLen = LZMA2Options.NICE_LEN_MAX
            depthLimit = 1000
        }
        val out = ByteArrayOutputStream()
        XZOutputStream(out, opts).use { it.write(input) }
        return out.toByteArray()
    }

    /** Reads a backup file: XZ-compressed (new) or plain text (older backups). */
    fun decompress(bytes: ByteArray): String {
        val xzMagic = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
        val isXz = bytes.size >= 6 && (0 until 6).all { bytes[it] == xzMagic[it] }
        if (!isXz) return String(bytes, Charsets.UTF_8)
        return XZInputStream(ByteArrayInputStream(bytes)).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    fun exportFile(owner: String): ByteArray = compress(generateBackup(owner))

    // ---------------- server copy ----------------

    /**
     * Saves the compressed backup on the server. If the database is full,
     * saves just the contacts so at least those survive.
     */
    fun saveToCloud(owner: String): Saved {
        val full = compress(generateBackup(owner))
        try {
            if (full.size > 8 * 1024 * 1024) throw StorageFullException("backup too large")
            kv.put(cloudKey(owner), encode(full))
            return Saved.FULL
        } catch (e: StorageFullException) {
            val contacts = compress(generateBackup(owner, contactsOnly = true))
            kv.put(cloudKey(owner), encode(contacts))
            return Saved.CONTACTS_ONLY
        }
    }

    fun hasCloudBackup(owner: String): Boolean = kv.get(cloudKey(owner)) != null

    fun restoreFromCloud(owner: String): AuthResult {
        val stored = kv.get(cloudKey(owner)) ?: return AuthResult.fail("There's no backup saved for this account yet.")
        val bytes = try { decode(stored) } catch (e: Exception) {
            return AuthResult.fail("The saved backup couldn't be read.")
        }
        return loadBackup(owner, decompress(bytes))
    }

    private fun encode(bytes: ByteArray): String =
        "xz64:" + java.util.Base64.getEncoder().encodeToString(bytes)

    private fun decode(stored: String): ByteArray =
        if (stored.startsWith("xz64:")) java.util.Base64.getDecoder().decode(stored.removePrefix("xz64:"))
        else stored.toByteArray(Charsets.UTF_8)

    // ---------------- restore ----------------

    /**
     * Restores contacts and messages from backup text into [owner]'s account.
     * Messages are merged with what's already on the server, so nothing newer
     * is lost.
     */
    fun loadBackup(owner: String, backupText: String): AuthResult {
        if (!backupText.contains(SECTION_MARKER)) {
            return AuthResult.fail("This doesn't look like a valid Matrix Messenger backup file.")
        }

        val lines = backupText.lines()
        var i = 0
        while (i < lines.size && lines[i] != CONTACT_MARKER) i++

        var restoredContacts = 0
        var restoredMessages = 0

        while (i < lines.size) {
            if (lines[i] == CONTACT_MARKER) {
                i++
                if (i >= lines.size) break
                val contact = lines[i].trim()
                i++
                val messages = mutableListOf<ChatMessage>()
                if (i < lines.size && lines[i] == MESSAGE_MARKER) {
                    i++
                    while (i < lines.size && lines[i] != CONTACT_MARKER && lines[i].isNotBlank()) {
                        parseMessageLine(lines[i])?.let { messages.add(it) }
                        i++
                    }
                }
                if (contact.isNotBlank()) {
                    contactService.addContact(owner, contact) // "already a contact" is fine
                    if (messages.isNotEmpty()) restoredMessages += mergeConversation(owner, contact, messages)
                    restoredContacts++
                }
            } else {
                i++
            }
        }

        return AuthResult.ok("Restored $restoredContacts contact(s) and $restoredMessages message(s).")
    }

    private fun parseMessageLine(line: String): ChatMessage? {
        // Format: [timestamp] from: text
        val closeBracket = line.indexOf(']')
        if (!line.startsWith("[") || closeBracket == -1) return null
        val timestamp = line.substring(1, closeBracket).toLongOrNull() ?: return null
        val rest = line.substring(closeBracket + 1).trim()
        val colonIndex = rest.indexOf(':')
        if (colonIndex == -1) return null
        val from = rest.substring(0, colonIndex).trim()
        val text = rest.substring(colonIndex + 1).trim()
            .replace("\\n", "\n")
            .replace("\\\\", "\\")
        return ChatMessage(id = "restored-$timestamp-${(from + text).hashCode()}", from = from, text = text, timestamp = timestamp)
    }

    /** Adds backup messages the server doesn't have yet. Returns how many were added. */
    private fun mergeConversation(owner: String, contact: String, fromBackup: List<ChatMessage>): Int {
        val existing = messageService.getAllMessages(owner, contact)
        fun sig(m: ChatMessage) = "${m.timestamp}|${m.from}|${m.text}"
        val have = existing.map { sig(it) }.toHashSet()
        val missing = fromBackup.filter { sig(it) !in have }
        if (missing.isEmpty()) return 0
        messageService.replaceConversation(owner, contact, (existing + missing).sortedBy { it.timestamp })
        return missing.size
    }
}
