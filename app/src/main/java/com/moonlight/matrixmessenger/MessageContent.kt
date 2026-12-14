package com.moonlight.matrixmessenger

import android.util.Base64

sealed class MessageContent {

    data class Text(val text: String) : MessageContent()

    data class Voice(
        val fileId: String,
        val durationMs: Long,
        val waveform: ByteArray,
        val size: Long
    ) : MessageContent() {
        fun toMessageText(): String =
            "$VOICE_PREFIX$fileId|$durationMs|${encodeWaveform(waveform)}|$size]]"
    }

    data class File(
        val fileId: String,
        val name: String,
        val mime: String,
        val size: Long
    ) : MessageContent() {
        val isAudio: Boolean get() = isAudioFile(name, mime)
        val isVideo: Boolean get() = isVideoFile(name, mime)
        val isPhoto: Boolean get() = isPhotoFile(name, mime)

        fun toMessageText(): String =
            "$FILE_PREFIX$fileId|${name.replace("|", "_").replace("]]", "__")}|$mime|$size]]"
    }

    // GIF or sticker sent from the keyboard.
    data class Image(val fileId: String, val size: Long, val mime: String, val sticker: Boolean) : MessageContent() {
        fun toMessageText(): String =
            (if (sticker) STICKER_PREFIX else GIF_PREFIX) + "$fileId|$size|$mime]]"
    }

    // A shared contact: tapping it opens a chat with that person.
    data class Contact(val identity: String, val name: String) : MessageContent() {
        fun toMessageText(): String =
            "$CONTACT_PREFIX$identity|${name.replace("|", " ").replace("]]", " ")}]]"
    }

    data class LegacyVoice(val base64Audio: String) : MessageContent()

    companion object {
        const val VOICE_PREFIX = "[[VOICE:"
        const val FILE_PREFIX = "[[FILE:"
        const val LEGACY_VOICE_PREFIX = "[[VOICE_MP3_B64]]"
        const val GIF_PREFIX = "[[GIF:"
        const val STICKER_PREFIX = "[[STICKER:"
        const val CONTACT_PREFIX = "[[CONTACT:"

        // A reply starts with [[REPLY:<message id>]] followed by the message itself.
        const val REPLY_PREFIX = "[[REPLY:"
        const val DELETED_MARKER = "[[DELETED]]"
        const val DELETED_TEXT = "This message was deleted"

        fun replyTo(text: String): String? =
            if (text.startsWith(REPLY_PREFIX) && text.indexOf("]]") > REPLY_PREFIX.length)
                text.substring(REPLY_PREFIX.length, text.indexOf("]]")) else null

        fun withoutReply(text: String): String =
            if (replyTo(text) != null) text.substring(text.indexOf("]]") + 2) else text

        fun isDeleted(text: String) = text == DELETED_MARKER

        fun parse(text: String): MessageContent {
            if (replyTo(text) != null) return parse(withoutReply(text))
            if (isDeleted(text)) return Text(DELETED_TEXT)
            if (text.startsWith(LEGACY_VOICE_PREFIX)) {
                return LegacyVoice(text.removePrefix(LEGACY_VOICE_PREFIX))
            }
            if (text.startsWith(VOICE_PREFIX) && text.endsWith("]]")) {
                val p = text.removePrefix(VOICE_PREFIX).removeSuffix("]]").split("|")
                if (p.size == 4) {
                    val duration = p[1].toLongOrNull()
                    val size = p[3].toLongOrNull()
                    if (duration != null && size != null) {
                        return Voice(p[0], duration, decodeWaveform(p[2]), size)
                    }
                }
            }
            for ((prefix, sticker) in listOf(GIF_PREFIX to false, STICKER_PREFIX to true)) {
                if (text.startsWith(prefix) && text.endsWith("]]")) {
                    val p = text.removePrefix(prefix).removeSuffix("]]").split("|")
                    val size = p.getOrNull(1)?.toLongOrNull()
                    if (p.size == 3 && size != null) return Image(p[0], size, p[2], sticker)
                }
            }
            if (text.startsWith(CONTACT_PREFIX) && text.endsWith("]]")) {
                val p = text.removePrefix(CONTACT_PREFIX).removeSuffix("]]").split("|")
                if (p.size == 2 && Identity.parse(p[0]) != null) return Contact(p[0], p[1])
            }
            if (text.startsWith(FILE_PREFIX) && text.endsWith("]]")) {
                val p = text.removePrefix(FILE_PREFIX).removeSuffix("]]").split("|")
                if (p.size == 4) {
                    val size = p[3].toLongOrNull()
                    if (size != null) return File(p[0], p[1], p[2], size)
                }
            }
            return Text(text)
        }

        // Short text for chat lists and notifications.
        fun preview(text: String): String = when (val c = parse(text)) {
            is Text -> c.text
            is Voice -> "🎤 Voice message (${formatDuration(c.durationMs)})"
            is LegacyVoice -> "🎤 Voice message"
            is File -> when {
                c.isAudio -> "🎵 ${c.name}"
                c.isVideo -> "🎬 Video"
                c.isPhoto -> "📷 Photo"
                else -> "📄 ${c.name}"
            }
            is Contact -> "👤 Contact: ${c.name}"
            is Image -> if (c.sticker) "Sticker" else "GIF"
        }

        fun isAudioFile(name: String, mime: String): Boolean {
            if (mime.startsWith("audio/")) return true
            if (mime.startsWith("video/") || mime.startsWith("image/")) return false
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in AUDIO_EXTENSIONS
        }

        fun isVideoFile(name: String, mime: String): Boolean {
            if (mime.startsWith("video/")) return true
            if (mime.startsWith("audio/")) return false
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTENSIONS && ext !in AUDIO_EXTENSIONS
        }

        fun isPhotoFile(name: String, mime: String): Boolean {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (mime.startsWith("image/")) return !mime.contains("svg")
            return mime == "application/octet-stream" && ext in PHOTO_EXTENSIONS
        }

        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mov", "mkv", "webm", "3gp", "3g2", "avi", "flv", "ts", "mts", "m2ts",
            "mpg", "mpeg", "ogv", "wmv", "asf"
        )

        private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")

        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "mid", "midi",
            "amr", "3gp", "wma", "aif", "aiff", "mka", "xmf", "mxmf", "rtttl", "imy", "ota"
        )

        fun encodeWaveform(bars: ByteArray): String =
            Base64.encodeToString(bars, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        fun decodeWaveform(s: String): ByteArray = try {
            Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        } catch (e: Exception) {
            ByteArray(0)
        }

        // A stable made-up waveform for voice messages that don't carry one.
        fun fakeWaveform(seed: String, bars: Int = WAVEFORM_BARS): ByteArray {
            var h = seed.hashCode().toLong()
            return ByteArray(bars) {
                h = (h * 6364136223846793005L + 1442695040888963407L)
                val v = ((h ushr 33) % 200).toInt() + 40
                v.coerceIn(0, 255).toByte()
            }
        }

        const val WAVEFORM_BARS = 48

        fun formatDuration(ms: Long): String {
            val totalSec = (ms / 1000).coerceAtLeast(0)
            return "%d:%02d".format(totalSec / 60, totalSec % 60)
        }

        fun formatSize(bytes: Long): String = when {
            bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
            bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
            bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
