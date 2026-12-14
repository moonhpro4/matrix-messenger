package com.moonlight.matrixmessenger

import android.content.Context

// Sends a copy of a message to someone else. Files aren't kept on the
// server, so they're uploaded again from this phone's copy.
object Forwarder {

    class NotOnPhoneException : Exception("That file isn't on this phone, so it can't be forwarded.")

    // Blocking: call from a background thread.
    fun forward(context: Context, me: String, to: String, message: ChatMessage) {
        val messages = MessageService(CloudflareKvClient())
        val body = MessageContent.withoutReply(message.text)
        val (fileId, name, mime) = when (val c = MessageContent.parse(body)) {
            is MessageContent.Voice -> Triple(c.fileId, "voice.m4a", "audio/mp4")
            is MessageContent.File -> Triple(c.fileId, c.name, c.mime)
            is MessageContent.Image -> Triple(c.fileId, "", c.mime)
            else -> {
                messages.sendMessage(me, to, body)
                return
            }
        }
        val local = LocalMedia.find(context, fileId) ?: throw NotOnPhoneException()
        val localName = local.name.substringAfter("${fileId}_").ifBlank { name.ifBlank { "file" } }
        val copy = LocalMedia.newTempFile(context, ".tmp")
        local.copyTo(copy, overwrite = true)
        val newId = FileService.upload(copy, name.ifBlank { localName }, mime)
        LocalMedia.adoptSent(context, copy, newId, localName)
        messages.sendMessage(me, to, body.replace(fileId, newId))
    }
}
