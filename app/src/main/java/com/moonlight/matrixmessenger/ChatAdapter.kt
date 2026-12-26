package com.moonlight.matrixmessenger

import android.content.Context
import android.util.Base64
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class ChatItem {
    data class Day(val label: String) : ChatItem()
    data class Msg(val message: ChatMessage, val content: MessageContent, val pending: Boolean = false) : ChatItem()
    data class Sending(val pending: Outbox.Pending) : ChatItem()
}

class ChatAdapter(
    private val context: Context,
    private val me: String,
    private val other: String
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    // What the chat screen does when a message action is picked.
    interface Actions {
        fun reply(m: ChatMessage)
        fun forward(m: ChatMessage)
        fun edit(m: ChatMessage)
        fun deleteForMe(m: ChatMessage)
        fun deleteForEveryone(m: ChatMessage)
        fun scrollTo(messageId: String)
        fun openChatWith(identity: String)
    }

    var actions: Actions? = null

    private var items: List<ChatItem> = emptyList()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    // Old-style voice messages decoded to a playable file, by message id.
    private val legacyFiles = HashMap<String, File>()

    companion object {
        private const val T_DAY = 0
        private const val T_TEXT = 1
        private const val T_VOICE = 2
        private const val T_AUDIO = 3
        private const val T_FILE = 4
        private const val T_IMAGE = 5
        private const val T_VIDEO = 6
        private const val T_PHOTO = 7
        private const val T_CONTACT = 8

        private fun fileType(name: String, mime: String): Int = when {
            MessageContent.isVideoFile(name, mime) -> T_VIDEO
            MessageContent.isAudioFile(name, mime) -> T_AUDIO
            MessageContent.isPhotoFile(name, mime) -> T_PHOTO
            else -> T_FILE
        }

        fun buildItems(messages: List<ChatMessage>, sending: List<Outbox.Pending>, hidden: Set<String> = emptySet()): List<ChatItem> {
            val out = ArrayList<ChatItem>()
            var lastDay = ""
            fun addDay(ts: Long) {
                val label = dayLabel(ts)
                if (label != lastDay) {
                    out.add(ChatItem.Day(label))
                    lastDay = label
                }
            }
            for (m in messages) {
                if (m.id in hidden) continue
                addDay(m.timestamp)
                out.add(ChatItem.Msg(m, MessageContent.parse(m.text)))
            }
            for (p in sending) {
                addDay(p.createdAt)
                if (p.kind == Outbox.Kind.TEXT) {
                    val synthetic = ChatMessage(p.localId, p.from, p.text, p.createdAt)
                    out.add(ChatItem.Msg(synthetic, MessageContent.parse(p.text), pending = true))
                } else {
                    out.add(ChatItem.Sending(p))
                }
            }
            return out
        }

        fun dayLabel(epochSec: Long): String {
            val then = Calendar.getInstance().apply { timeInMillis = epochSec * 1000 }
            val now = Calendar.getInstance()
            fun sameDay(a: Calendar, b: Calendar) =
                a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
            if (sameDay(then, now)) return "Today"
            now.add(Calendar.DAY_OF_YEAR, -1)
            if (sameDay(then, now)) return "Yesterday"
            return SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date(epochSec * 1000))
        }
    }

    fun submit(newItems: List<ChatItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    // Row position of the message with this id (or a sending item), or -1.
    fun positionOf(id: String?): Int {
        if (id == null) return -1
        return items.indexOfFirst {
            (it is ChatItem.Msg && it.message.id == id) || (it is ChatItem.Sending && it.pending.localId == id)
        }
    }

    override fun getItemViewType(position: Int): Int = when (val item = items[position]) {
        is ChatItem.Day -> T_DAY
        is ChatItem.Sending -> when (item.pending.kind) {
            Outbox.Kind.TEXT -> T_TEXT
            Outbox.Kind.VOICE -> T_VOICE
            Outbox.Kind.GIF, Outbox.Kind.STICKER -> T_IMAGE
            Outbox.Kind.FILE -> fileType(item.pending.name, item.pending.mime)
        }
        is ChatItem.Msg -> when (val c = item.content) {
            is MessageContent.Text -> T_TEXT
            is MessageContent.Voice, is MessageContent.LegacyVoice -> T_VOICE
            is MessageContent.File -> fileType(c.name, c.mime)
            is MessageContent.Image -> T_IMAGE
            is MessageContent.Contact -> T_CONTACT
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        val layout = when (viewType) {
            T_DAY -> R.layout.item_date
            T_TEXT -> R.layout.item_message_text
            T_VOICE -> R.layout.item_message_voice
            T_AUDIO -> R.layout.item_message_audio
            T_IMAGE, T_PHOTO -> R.layout.item_message_gif
            T_VIDEO -> R.layout.item_message_video
            T_CONTACT -> R.layout.item_message_contact
            else -> R.layout.item_message_file
        }
        return object : RecyclerView.ViewHolder(inf.inflate(layout, parent, false)) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val v = holder.itemView
        // Rows are reused: clear anything a previous message attached.
        v.setOnClickListener(null)
        v.setOnLongClickListener(null)
        v.isClickable = false
        val reusedWave: WaveformView? = v.findViewById(R.id.waveform)
        reusedWave?.onSeek = null
        v.findViewById<View?>(R.id.cancelSend)?.visibility = View.GONE
        when (val item = items[position]) {
            is ChatItem.Day -> v.findViewById<TextView>(R.id.dateText).text = item.label
            is ChatItem.Msg -> bindMessage(v, item)
            is ChatItem.Sending -> bindSending(v, item.pending)
        }
    }

    private fun placeBubble(v: View, outgoing: Boolean) {
        val bubble = v.findViewById<LinearLayout>(R.id.bubble)
        (bubble.layoutParams as FrameLayout.LayoutParams).gravity = if (outgoing) Gravity.END else Gravity.START
        bubble.setBackgroundResource(if (outgoing) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
        val maxW = (context.resources.displayMetrics.widthPixels * 0.8).toInt()
        if (bubble.layoutParams.width > maxW) bubble.layoutParams.width = maxW
        bubble.requestLayout()
    }

    private fun bindMeta(v: View, epochSec: Long, outgoing: Boolean, sending: Boolean = false, edited: Boolean = false) {
        val time = timeFormat.format(Date(epochSec * 1000))
        v.findViewById<TextView>(R.id.timeText).text = if (edited) "edited  $time" else time
        val tick = v.findViewById<ImageView>(R.id.tickIcon)
        tick.visibility = if (outgoing) View.VISIBLE else View.GONE
        tick.alpha = if (sending) 0.35f else 1f
    }

    private fun otherName() = Avatars.displayName(other)

    private fun setStatus(v: View, text: String?) {
        val s = v.findViewById<TextView>(R.id.statusText)
        s.text = text ?: ""
        s.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    // What to say when a file isn't on this phone.
    private fun missingText(state: LocalMedia.State, outgoing: Boolean, fileId: String): String? = when (state) {
        LocalMedia.State.DELETED_BY_ME ->
            if (outgoing) "You deleted this from your phone."
            else "You deleted this. Please tell ${otherName()} to resend it."
        LocalMedia.State.UNAVAILABLE -> when {
            outgoing -> "Not on this phone."
            FileResend.state(fileId) == FileResend.State.MISSING ->
                "This file is no longer available. Please ask ${otherName()} to resend it."
            else -> "Getting this again from ${otherName()}. It downloads as soon as they open Matrix Messenger."
        }
        LocalMedia.State.WAITING ->
            if (outgoing) "Not on this phone (sent from another device)." else null
        else -> null
    }

    private fun explainMissing(state: LocalMedia.State, outgoing: Boolean, fileId: String) {
        val text = missingText(state, outgoing, fileId) ?: return
        AlertDialog.Builder(context)
            .setMessage(text)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun bindMessage(v: View, item: ChatItem.Msg) {
        val m = item.message
        val outgoing = m.from == me
        placeBubble(v, outgoing)
        bindMeta(v, m.timestamp, outgoing, sending = item.pending, edited = m.edited)
        when (val c = item.content) {
            is MessageContent.Text -> {
                val deleted = MessageContent.isDeleted(m.text)
                v.findViewById<TextView>(R.id.messageText).apply {
                    text = if (deleted) "🚫 ${c.text}" else c.text
                    maxWidth = (context.resources.displayMetrics.widthPixels * 0.72).toInt()
                    setTypeface(null, if (deleted) android.graphics.Typeface.ITALIC else android.graphics.Typeface.NORMAL)
                    setTextColor(ContextCompat.getColor(context, if (deleted) R.color.wa_text_secondary else R.color.wa_text))
                }
                bindReplyQuote(v, m)
                // A meeting link: tap to join right here in the app.
                val meetId = if (deleted) null else Meet.idIn(c.text)
                val tv = v.findViewById<TextView>(R.id.messageText)
                if (meetId != null) {
                    // Not the browser: the meeting opens in the app.
                    tv.autoLinkMask = 0
                    tv.movementMethod = null
                    tv.text = c.text
                    v.setOnClickListener { Meet.join(context, meetId) }
                    tv.setOnClickListener { Meet.join(context, meetId) }
                    tv.setOnLongClickListener { showMenu(item, null); true }
                } else {
                    tv.setOnClickListener(null)
                    tv.setOnLongClickListener(null)
                    if (tv.autoLinkMask == 0) {
                        tv.autoLinkMask = android.text.util.Linkify.WEB_URLS
                        tv.movementMethod = android.text.method.LinkMovementMethod.getInstance()
                        tv.text = if (deleted) "🚫 ${c.text}" else c.text
                    }
                }
                v.setOnLongClickListener { showMenu(item, null); true }
            }
            is MessageContent.Voice -> bindVoice(v, m, outgoing, c.fileId, c.durationMs, c.waveform, c.size)
            is MessageContent.LegacyVoice -> bindLegacyVoice(v, m, outgoing, c)
            is MessageContent.File -> when (fileType(c.name, c.mime)) {
                T_AUDIO -> bindAudioFile(v, m, outgoing, c)
                T_VIDEO -> bindVideo(v, m, outgoing, c)
                T_PHOTO -> bindPhoto(v, m, outgoing, c)
                else -> bindFile(v, m, outgoing, c)
            }
            is MessageContent.Image -> bindImage(v, m, outgoing, c)
            is MessageContent.Contact -> bindContact(v, m, c)
        }
        if (item.pending) bindPendingText(v, item)
    }

    // A text still in the outbox (offline, or sending): show it as "sending", let it be retried
    // or cancelled, and don't offer server actions (edit/delete) that haven't happened yet.
    private fun bindPendingText(v: View, item: ChatItem.Msg) {
        val p = Outbox.find(item.message.id)
        if (p != null && p.failed) v.findViewById<TextView>(R.id.timeText).text = "Not sent · tap to retry"
        val tv = v.findViewById<TextView>(R.id.messageText)
        tv.autoLinkMask = 0
        tv.movementMethod = null
        val tap = { if (p != null && p.failed) Outbox.retry(context, p) }
        v.setOnClickListener { tap() }
        tv.setOnClickListener { tap() }
        val menu = {
            if (p != null) AlertDialog.Builder(context)
                .setItems(if (p.failed) arrayOf("Retry", "Cancel sending") else arrayOf("Cancel sending")) { _, which ->
                    if (p.failed && which == 0) Outbox.retry(context, p) else Outbox.discard(p)
                }.show()
            true
        }
        v.setOnLongClickListener { menu() }
        tv.setOnLongClickListener { menu() }
    }

    private fun bindDownloadProgress(v: View, state: LocalMedia.State, fileId: String) {
        val progress = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        progress.visibility = if (state == LocalMedia.State.DOWNLOADING) View.VISIBLE else View.GONE
        if (state == LocalMedia.State.DOWNLOADING) {
            progress.setProgressCompat(((LocalMedia.downloading[fileId] ?: 0f) * 100).toInt(), true)
        }
    }

    private fun showThumb(image: ImageView, file: File?, video: Boolean) {
        if (file != null) {
            if (image.tag != file.path) {
                image.tag = file.path
                val req = Glide.with(image).load(file)
                if (video) req.apply(RequestOptions.frameOf(1_000_000L)).into(image) else req.into(image)
            }
        } else {
            image.tag = null
            Glide.with(image).clear(image)
            image.setImageDrawable(null)
        }
    }

    private fun bindVideo(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.File) {
        val image = v.findViewById<ImageView>(R.id.image)
        v.findViewById<TextView>(R.id.videoInfo).text = "🎬 " + MessageContent.formatSize(c.size)
        if (!outgoing) LocalMedia.autoDownload(context, c.fileId, c.name, c.size, me, other)
        val state = LocalMedia.state(context, c.fileId)
        val file = LocalMedia.find(context, c.fileId)
        bindDownloadProgress(v, state, c.fileId)
        v.findViewById<View>(R.id.playIcon).visibility = if (file != null) View.VISIBLE else View.GONE
        showThumb(image, file, video = true)
        setStatus(v, if (file == null) missingText(state, outgoing, c.fileId) else null)
        v.setOnClickListener {
            when {
                file != null -> VideoPlayerActivity.open(context, file, c.name, c.mime)
                state == LocalMedia.State.WAITING && !outgoing -> LocalMedia.retry(context, c.fileId, c.name, c.size)
                else -> explainMissing(state, outgoing, c.fileId)
            }
        }
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), file); true }
    }

    private fun stylePhoto(v: View) {
        val image = v.findViewById<ImageView>(R.id.image)
        val d = context.resources.displayMetrics.density
        image.scaleType = ImageView.ScaleType.CENTER_CROP
        image.layoutParams.width = (240 * d).toInt()
        image.layoutParams.height = (240 * d).toInt()
        image.requestLayout()
        v.findViewById<View>(R.id.gifLabel).visibility = View.GONE
    }

    private fun bindPhoto(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.File) {
        stylePhoto(v)
        val image = v.findViewById<ImageView>(R.id.image)
        if (!outgoing) LocalMedia.autoDownload(context, c.fileId, c.name, c.size, me, other)
        val state = LocalMedia.state(context, c.fileId)
        val file = LocalMedia.find(context, c.fileId)
        bindDownloadProgress(v, state, c.fileId)
        showThumb(image, file, video = false)
        setStatus(v, if (file == null) missingText(state, outgoing, c.fileId) else null)
        v.setOnClickListener {
            when {
                file != null -> if (!LocalMedia.open(context, file, c.mime)) {
                    Toast.makeText(context, "No app on this phone can show this picture", Toast.LENGTH_SHORT).show()
                }
                state == LocalMedia.State.WAITING && !outgoing -> LocalMedia.retry(context, c.fileId, c.name, c.size)
                else -> explainMissing(state, outgoing, c.fileId)
            }
        }
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), file); true }
    }

    private fun bindContact(v: View, m: ChatMessage, c: MessageContent.Contact) {
        val name = c.name.ifBlank { Avatars.displayName(c.identity) }
        v.findViewById<TextView>(R.id.contactCardName).text = name
        v.findViewById<TextView>(R.id.contactCardId).text = c.identity
        Avatars.load(v.findViewById(R.id.contactCardAvatar), c.identity)
        val action = v.findViewById<TextView>(R.id.contactCardAction)
        val isMe = Identity.parse(c.identity)?.full() == Identity.parse(me)?.full()
        action.text = if (isMe) "This is you" else "Message"
        val open = View.OnClickListener { if (!isMe) actions?.openChatWith(c.identity) }
        action.setOnClickListener(open)
        v.setOnClickListener(open)
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), null); true }
    }

    // The quoted message above a reply.
    private fun bindReplyQuote(v: View, m: ChatMessage) {
        val box = v.findViewById<View>(R.id.replyBox) ?: return
        val targetId = MessageContent.replyTo(m.text)
        if (targetId == null) {
            box.visibility = View.GONE
            box.setOnClickListener(null)
            return
        }
        val original = items.firstNotNullOfOrNull { (it as? ChatItem.Msg)?.message?.takeIf { msg -> msg.id == targetId } }
        box.visibility = View.VISIBLE
        v.findViewById<TextView>(R.id.replyName).text = when {
            original == null -> ""
            original.from == me -> "You"
            else -> otherName()
        }
        v.findViewById<TextView>(R.id.replyText).text =
            if (original == null) "Original message not available" else MessageContent.preview(original.text)
        box.setOnClickListener { actions?.scrollTo(targetId) }
    }

    private fun bindAvatars(v: View, outgoing: Boolean, playKey: String, listened: Boolean) {
        val startSlot = v.findViewById<View>(R.id.avatarSlotStart)
        val endSlot = v.findViewById<View>(R.id.avatarSlotEnd)
        // Like the reference: your own voice notes show your picture on the
        // left, the other person's show theirs on the right.
        startSlot.visibility = if (outgoing) View.VISIBLE else View.GONE
        endSlot.visibility = if (outgoing) View.GONE else View.VISIBLE
        val avatar = v.findViewById<ImageView>(if (outgoing) R.id.avatarStart else R.id.avatarEnd)
        val badge = v.findViewById<ImageView>(if (outgoing) R.id.micBadgeStart else R.id.micBadgeEnd)
        val chip = v.findViewById<TextView>(if (outgoing) R.id.speedChipStart else R.id.speedChipEnd)
        Avatars.load(avatar, if (outgoing) me else other)
        badge.setColorFilter(ContextCompat.getColor(context, if (listened) R.color.wa_tick_read else R.color.wa_send))

        // While this message is playing, the picture turns into the speed button.
        val active = VoicePlayer.currentId == playKey && VoicePlayer.speedSupported
        chip.visibility = if (active) View.VISIBLE else View.GONE
        avatar.visibility = if (active) View.INVISIBLE else View.VISIBLE
        badge.visibility = if (active) View.GONE else View.VISIBLE
        chip.text = VoicePlayer.speedLabel()
        chip.setOnClickListener { VoicePlayer.cycleSpeed(context) }
    }

    private fun bindVoice(
        v: View, m: ChatMessage, outgoing: Boolean,
        fileId: String, durationMs: Long, waveform: ByteArray, size: Long
    ) {
        val playKey = m.id
        val play = v.findViewById<ImageButton>(R.id.playButton)
        val progress = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        val wave = v.findViewById<WaveformView>(R.id.waveform)
        val duration = v.findViewById<TextView>(R.id.durationText)

        if (!outgoing) LocalMedia.autoDownload(context, fileId, "voice.m4a", size, me, other)
        val state = LocalMedia.state(context, fileId)
        val file = LocalMedia.find(context, fileId)

        wave.setBars(if (waveform.isNotEmpty()) waveform else MessageContent.fakeWaveform(fileId))
        bindAvatars(v, outgoing, playKey, listened = VoicePlayer.hasProgress(playKey))
        bindPlayback(play, wave, duration, playKey, durationMs)

        progress.visibility = if (state == LocalMedia.State.DOWNLOADING) View.VISIBLE else View.GONE
        if (state == LocalMedia.State.DOWNLOADING) {
            progress.setProgressCompat(((LocalMedia.downloading[fileId] ?: 0f) * 100).toInt(), true)
        }
        play.visibility = if (state == LocalMedia.State.DOWNLOADING) View.INVISIBLE else View.VISIBLE
        play.alpha = if (file != null) 1f else 0.4f
        setStatus(v, if (file == null) missingText(state, outgoing, fileId) else null)

        val label = if (outgoing) "You" else otherName()
        play.setOnClickListener {
            if (file == null) {
                if (state == LocalMedia.State.WAITING && !outgoing) {
                    LocalMedia.retry(context, fileId, "voice.m4a", size)
                } else explainMissing(state, outgoing, fileId)
                return@setOnClickListener
            }
            startOrToggle(playKey, file, label)
        }
        wave.onSeek = { f -> VoicePlayer.seek(playKey, f, durationMs) }
        v.setOnLongClickListener {
            showMenu(ChatItem.Msg(m, MessageContent.Voice(fileId, durationMs, waveform, size)), file)
            true
        }
    }

    private fun startOrToggle(playKey: String, file: File, label: String) {
        try {
            VoicePlayer.toggle(context, playKey, file, label)
        } catch (e: Exception) {
            Toast.makeText(context, "Couldn't play this", Toast.LENGTH_SHORT).show()
        }
    }

    // Play/pause icon, waveform progress and the time label.
    private fun bindPlayback(play: ImageButton, wave: WaveformView?, duration: TextView, playKey: String, durationMs: Long) {
        val isCurrent = VoicePlayer.currentId == playKey
        val playing = isCurrent && VoicePlayer.isPlaying
        play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        val total = if (isCurrent && VoicePlayer.durationMs(playKey) > 0) VoicePlayer.durationMs(playKey).toLong() else durationMs
        val pos = VoicePlayer.positionMs(playKey).toLong()
        wave?.progress = if (total > 0) pos.toFloat() / total else 0f
        duration.text = if (isCurrent || pos > 0) MessageContent.formatDuration(pos) else MessageContent.formatDuration(total)
    }

    private fun bindLegacyVoice(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.LegacyVoice) {
        val playKey = m.id
        val play = v.findViewById<ImageButton>(R.id.playButton)
        val wave = v.findViewById<WaveformView>(R.id.waveform)
        val duration = v.findViewById<TextView>(R.id.durationText)
        v.findViewById<View>(R.id.progressCircle).visibility = View.GONE
        play.visibility = View.VISIBLE
        play.alpha = 1f
        setStatus(v, null)
        wave.setBars(MessageContent.fakeWaveform(m.id))
        bindAvatars(v, outgoing, playKey, listened = VoicePlayer.hasProgress(playKey))
        bindPlayback(play, wave, duration, playKey, 0)
        if (VoicePlayer.currentId != playKey && VoicePlayer.positionMs(playKey) == 0) duration.text = "🎤"
        val label = if (outgoing) "You" else otherName()
        play.setOnClickListener {
            val file = legacyFiles[m.id] ?: try {
                File(context.cacheDir, "legacy_${m.id.hashCode()}.m4a").also {
                    if (!it.exists()) it.writeBytes(Base64.decode(c.base64Audio, Base64.NO_WRAP))
                    legacyFiles[m.id] = it
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Couldn't play this voice message", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startOrToggle(playKey, file, label)
        }
        wave.onSeek = { f -> VoicePlayer.seek(playKey, f, 0) }
        v.setOnLongClickListener { true }
    }

    private fun bindAudioFile(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.File) {
        val playKey = m.id
        val play = v.findViewById<ImageButton>(R.id.playButton)
        val progress = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        val seek = v.findViewById<SeekBar>(R.id.seekBar)
        val duration = v.findViewById<TextView>(R.id.durationText)
        v.findViewById<TextView>(R.id.fileNameText).text = c.name

        if (!outgoing) LocalMedia.autoDownload(context, c.fileId, c.name, c.size, me, other)
        val state = LocalMedia.state(context, c.fileId)
        val file = LocalMedia.find(context, c.fileId)

        val isCurrent = VoicePlayer.currentId == playKey
        play.setImageResource(if (isCurrent && VoicePlayer.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val total = VoicePlayer.durationMs(playKey)
        val pos = VoicePlayer.positionMs(playKey)
        seek.progress = if (total > 0) (pos * 1000L / total).toInt() else 0
        duration.text = when {
            isCurrent -> MessageContent.formatDuration(pos.toLong()) + " / " + MessageContent.formatDuration(total.toLong())
            else -> MessageContent.formatSize(c.size)
        }

        progress.visibility = if (state == LocalMedia.State.DOWNLOADING) View.VISIBLE else View.GONE
        if (state == LocalMedia.State.DOWNLOADING) {
            progress.setProgressCompat(((LocalMedia.downloading[c.fileId] ?: 0f) * 100).toInt(), true)
        }
        play.visibility = if (state == LocalMedia.State.DOWNLOADING) View.INVISIBLE else View.VISIBLE
        play.alpha = if (file != null) 1f else 0.4f

        // While it plays: a moving waveform and the time inside the orange circle.
        val pulse = v.findViewById<AudioPulseView>(R.id.audioPulse)
        val pulseTime = v.findViewById<TextView>(R.id.audioPulseTime)
        val playing = isCurrent && VoicePlayer.isPlaying
        v.findViewById<View>(R.id.audioIcon).visibility = if (playing) View.GONE else View.VISIBLE
        pulse.visibility = if (playing) View.VISIBLE else View.GONE
        pulseTime.visibility = if (playing) View.VISIBLE else View.GONE
        if (playing) {
            pulse.start(playKey)
            pulseTime.text = MessageContent.formatDuration(pos.toLong())
        } else {
            pulse.stop()
        }
        setStatus(v, if (file == null) missingText(state, outgoing, c.fileId) else null)

        val label = if (outgoing) "You" else otherName()
        play.setOnClickListener {
            if (file == null) {
                if (state == LocalMedia.State.WAITING && !outgoing) LocalMedia.retry(context, c.fileId, c.name, c.size)
                else explainMissing(state, outgoing, c.fileId)
                return@setOnClickListener
            }
            startOrToggle(playKey, file, label)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (VoicePlayer.currentId == playKey) VoicePlayer.seek(playKey, seek.progress / 1000f, 0)
            }
        })
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), file); true }
    }

    private fun bindFile(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.File) {
        val icon = v.findViewById<ImageView>(R.id.fileStateIcon)
        val progress = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        v.findViewById<TextView>(R.id.fileNameText).text = c.name
        val ext = c.name.substringAfterLast('.', "").uppercase().take(6)
        v.findViewById<TextView>(R.id.fileInfoText).text =
            MessageContent.formatSize(c.size) + if (ext.isNotBlank()) " · $ext" else ""

        if (!outgoing) LocalMedia.autoDownload(context, c.fileId, c.name, c.size, me, other)
        val state = LocalMedia.state(context, c.fileId)
        val file = LocalMedia.find(context, c.fileId)

        progress.visibility = if (state == LocalMedia.State.DOWNLOADING) View.VISIBLE else View.GONE
        if (state == LocalMedia.State.DOWNLOADING) {
            progress.setProgressCompat(((LocalMedia.downloading[c.fileId] ?: 0f) * 100).toInt(), true)
        }
        icon.visibility = if (state == LocalMedia.State.DOWNLOADING || file != null) View.GONE else View.VISIBLE
        setStatus(v, if (file == null) missingText(state, outgoing, c.fileId) else null)

        v.setOnClickListener {
            when {
                file != null -> if (!LocalMedia.open(context, file, c.mime)) {
                    Toast.makeText(context, "No app on this phone can open this file", Toast.LENGTH_SHORT).show()
                }
                state == LocalMedia.State.WAITING && !outgoing -> LocalMedia.retry(context, c.fileId, c.name, c.size)
                else -> explainMissing(state, outgoing, c.fileId)
            }
        }
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), file); true }
    }

    private fun styleImage(v: View, sticker: Boolean, outgoing: Boolean) {
        val bubble = v.findViewById<LinearLayout>(R.id.bubble)
        val image = v.findViewById<ImageView>(R.id.image)
        val d = context.resources.displayMetrics.density
        if (sticker) {
            bubble.background = null
            bubble.elevation = 0f
        } else {
            bubble.setBackgroundResource(if (outgoing) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
            bubble.elevation = d
        }
        val size = ((if (sticker) 150 else 220) * d).toInt()
        image.layoutParams.width = size
        image.layoutParams.height = size
        image.requestLayout()
        v.findViewById<View>(R.id.gifLabel).visibility = if (sticker) View.GONE else View.VISIBLE
    }

    private fun bindImage(v: View, m: ChatMessage, outgoing: Boolean, c: MessageContent.Image) {
        styleImage(v, c.sticker, outgoing)
        val image = v.findViewById<ImageView>(R.id.image)
        val progress = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        val name = "image." + (if (c.mime.contains("gif")) "gif" else c.mime.substringAfter("/", "png"))

        if (!outgoing) LocalMedia.autoDownload(context, c.fileId, name, c.size, me, other)
        val state = LocalMedia.state(context, c.fileId)
        val file = LocalMedia.find(context, c.fileId)

        progress.visibility = if (state == LocalMedia.State.DOWNLOADING) View.VISIBLE else View.GONE
        if (state == LocalMedia.State.DOWNLOADING) {
            progress.setProgressCompat(((LocalMedia.downloading[c.fileId] ?: 0f) * 100).toInt(), true)
        }
        if (file != null) {
            if (image.tag != file.path) {
                image.tag = file.path
                Glide.with(image).load(file).into(image)
            }
        } else {
            image.tag = null
            Glide.with(image).clear(image)
            image.setImageDrawable(null)
        }
        setStatus(v, if (file == null) missingText(state, outgoing, c.fileId) else null)
        v.setOnClickListener {
            when {
                file != null -> {}
                state == LocalMedia.State.WAITING && !outgoing -> LocalMedia.retry(context, c.fileId, name, c.size)
                else -> explainMissing(state, outgoing, c.fileId)
            }
        }
        v.setOnLongClickListener { showMenu(ChatItem.Msg(m, c), file); true }
    }

    private fun bindSending(v: View, p: Outbox.Pending) {
        placeBubble(v, true)
        bindMeta(v, p.createdAt, outgoing = true, sending = true)
        setStatus(v, p.status.takeIf { p.failed || p.status.startsWith("Preparing") })
        val circle = v.findViewById<CircularProgressIndicator>(R.id.progressCircle)
        circle.visibility = if (p.failed) View.GONE else View.VISIBLE
        circle.setProgressCompat((p.progress * 100).toInt(), true)
        v.setOnClickListener { if (p.failed) Outbox.retry(context, p) }
        v.findViewById<View?>(R.id.cancelSend)?.apply {
            // Only big uploads are slow enough to need a cancel button.
            visibility = if (p.failed || p.size < Outbox.BIG_UPLOAD_BYTES) View.GONE else View.VISIBLE
            setOnClickListener { Outbox.cancel(p) }
        }
        v.setOnLongClickListener {
            AlertDialog.Builder(context)
                .setItems(arrayOf("Cancel sending")) { _, _ -> Outbox.discard(p) }
                .show()
            true
        }
        when (p.kind) {
            Outbox.Kind.TEXT -> { /* text shows as a normal bubble, not here */ }
            Outbox.Kind.VOICE -> {
                v.findViewById<WaveformView>(R.id.waveform).apply { setBars(p.waveform); progress = 0f; onSeek = null }
                v.findViewById<TextView>(R.id.durationText).text = MessageContent.formatDuration(p.durationMs)
                v.findViewById<View>(R.id.playButton).visibility = View.INVISIBLE
                bindAvatars(v, true, p.localId, listened = false)
            }
            Outbox.Kind.GIF, Outbox.Kind.STICKER -> {
                styleImage(v, p.kind == Outbox.Kind.STICKER, true)
                val image = v.findViewById<ImageView>(R.id.image)
                val src = p.source
                if (src != null && image.tag != src.path) {
                    image.tag = src.path
                    Glide.with(image).load(src).into(image)
                }
            }
            Outbox.Kind.FILE -> {
                val type = fileType(p.name, p.mime)
                if (type == T_PHOTO) stylePhoto(v)
                if (type == T_VIDEO || type == T_PHOTO) {
                    v.findViewById<View?>(R.id.playIcon)?.visibility = View.GONE
                    v.findViewById<TextView?>(R.id.videoInfo)?.text = "🎬 " + MessageContent.formatSize(p.size)
                    showThumb(v.findViewById(R.id.image), p.source, video = type == T_VIDEO)
                }
                v.findViewById<TextView?>(R.id.fileNameText)?.text = p.name
                val playButton: View? = v.findViewById(R.id.playButton)
                val stateIcon: View? = v.findViewById(R.id.fileStateIcon)
                val info: TextView? = v.findViewById(R.id.fileInfoText)
                val dur: TextView? = v.findViewById(R.id.durationText)
                playButton?.visibility = View.INVISIBLE
                stateIcon?.visibility = View.GONE
                info?.text = MessageContent.formatSize(p.size)
                dur?.text = MessageContent.formatSize(p.size)
            }
        }
    }

    private fun showMenu(item: ChatItem.Msg, file: File?) {
        val m = item.message
        val mine = m.from == me
        val deleted = MessageContent.isDeleted(m.text)
        val options = ArrayList<Pair<String, () -> Unit>>()
        if (!deleted) {
            options.add("Reply" to { actions?.reply(m) })
            options.add("Forward" to { actions?.forward(m) })
        }
        when (val c = item.content) {
            is MessageContent.Text -> if (!deleted) {
                options.add("Copy" to {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("message", c.text))
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                })
                if (mine) options.add("Edit" to { actions?.edit(m) })
            }
            is MessageContent.File -> if (file != null) {
                options.add("Open with…" to { LocalMedia.open(context, file, c.mime) })
                options.add("Delete from this phone" to { confirmDelete(c.fileId) })
            }
            is MessageContent.Voice -> if (file != null) {
                options.add("Delete from this phone" to { confirmDelete(c.fileId) })
            }
            is MessageContent.Image -> if (file != null) {
                options.add("Delete from this phone" to { confirmDelete(c.fileId) })
            }
            is MessageContent.LegacyVoice -> {}
            is MessageContent.Contact -> {
                options.add("Copy username" to {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("username", c.identity))
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                })
            }
        }
        options.add("Delete" to { confirmDeleteMessage(m, mine && !deleted) })
        AlertDialog.Builder(context)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show()
    }

    private fun confirmDeleteMessage(m: ChatMessage, canDeleteForEveryone: Boolean) {
        val choices = if (canDeleteForEveryone) arrayOf("Delete for me", "Delete for everyone") else arrayOf("Delete for me")
        AlertDialog.Builder(context)
            .setTitle("Delete message?")
            .setItems(choices) { _, which ->
                if (which == 0) actions?.deleteForMe(m) else actions?.deleteForEveryone(m)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(fileId: String) {
        AlertDialog.Builder(context)
            .setTitle("Delete from this phone?")
            .setMessage("Files aren't kept on the server, so after this the only copy is on ${otherName()}'s phone. They would have to resend it.")
            .setPositiveButton("Delete") { _, _ ->
                LocalMedia.deleteFromPhone(context, fileId)
                notifyDataSetChanged()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
