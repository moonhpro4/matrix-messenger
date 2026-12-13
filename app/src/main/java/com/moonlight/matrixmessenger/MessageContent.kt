package com.moonlight.matrixmessenger

import android.util.Base64

/**
 * What a chat message actually contains. Messages are still stored as one
 * text string (see ChatMessage), and media messages put a small marker in
 * that string instead of the file itself:
 *
 *   voice note  [[VOICE:fileId|durationMs|waveform|size]]
 *   any file    [[FILE:fileId|name|mime|size]]
 *   old voice   [[VOICE_MP3_B64]]<base64 audio>   (messages from older app versions)
 *
 * A voice note is something recorded with the mic button and is shown as a
 * waveform bubble. An audio file someone attached (mp3, midi, wav, ...) is a
 * FILE whose type is audio, and is shown as a music-player bubble instead.
 */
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

        fun toMessageText(): String =
            "$FILE_PREFIX$fileId|${name.replace("|", "_").replace("]]", "__")}|$mime|$size]]"
    }

    /** A voice message from an older app version, with the audio inside the text. */
    data class LegacyVoice(val base64Audio: String) : MessageContent()

    companion object {
        const val VOICE_PREFIX = "[[VOICE:"
        const val FILE_PREFIX = "[[FILE:"
        const val LEGACY_VOICE_PREFIX = "[[VOICE_MP3_B64]]"

        fun parse(text: String): MessageContent {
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
            if (text.startsWith(FILE_PREFIX) && text.endsWith("]]")) {
                val p = text.removePrefix(FILE_PREFIX).removeSuffix("]]").split("|")
                if (p.size == 4) {
                    val size = p[3].toLongOrNull()
                    if (size != null) return File(p[0], p[1], p[2], size)
                }
            }
            return Text(text)
        }

        /** Short text for chat lists and notifications. */
        fun preview(text: String): String = when (val c = parse(text)) {
            is Text -> c.text
            is Voice -> "🎤 Voice message (${formatDuration(c.durationMs)})"
            is LegacyVoice -> "🎤 Voice message"
            is File -> if (c.isAudio) "🎵 ${c.name}" else "📄 ${c.name}"
        }

        fun isAudioFile(name: String, mime: String): Boolean {
            if (mime.startsWith("audio/")) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in AUDIO_EXTENSIONS
        }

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

        /** A stable made-up waveform for voice messages that don't carry one. */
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
