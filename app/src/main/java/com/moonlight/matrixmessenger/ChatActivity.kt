package com.moonlight.matrixmessenger

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatActivity : AppCompatActivity(), ChatAdapter.Actions {

    private val RECORD_AUDIO_REQUEST_CODE = 501
    private val DOCUMENT_TYPES = arrayOf(
        "application/pdf", "text/*", "application/msword", "application/rtf", "application/epub+zip",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
        "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation"
    )

    private val kv = CloudflareKvClient()
    private val messageService = MessageService(kv)
    private val authService = AuthService(kv)
    private val callService = CallService(kv)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private lateinit var currentUsername: String
    private lateinit var otherUsername: String
    private lateinit var adapter: ChatAdapter
    private lateinit var list: RecyclerView
    private lateinit var input: EditText
    private var replyingTo: ChatMessage? = null
    private lateinit var micButton: ImageButton

    private var messages: List<ChatMessage> = emptyList()
    private var lastSignature = ""
    private var pollingActive = true

    // Recording state
    private lateinit var recorder: VoiceRecorder
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var holdStartedAt = 0L
    private var locked = false
    private var cancelled = false
    private val density by lazy { resources.displayMetrics.density }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { sendPickedFile(it) }
    }
    private var cameraUri: Uri? = null
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.let { if (ok) sendPickedFile(it, fromCamera = true) }
    }
    private val recordVideo = registerForActivityResult(ActivityResultContracts.CaptureVideo()) { ok ->
        cameraUri?.let { if (ok) sendPickedFile(it, fromCamera = true) }
    }
    private var afterCameraPermission: (() -> Unit)? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) afterCameraPermission?.invoke()
        else Toast.makeText(this, "Matrix Messenger needs the camera for this", Toast.LENGTH_SHORT).show()
        afterCameraPermission = null
    }

    private var lastPlayingId: String? = null
    private val playerListener: () -> Unit = {
        // Called ~20 times a second while playing: only redraw the rows involved.
        val now = VoicePlayer.currentId
        listOf(lastPlayingId, now).distinct().forEach { id ->
            val pos = adapter.positionOf(id)
            if (pos >= 0) adapter.notifyItemChanged(pos)
        }
        lastPlayingId = now
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        currentUsername = intent.getStringExtra("username") ?: "unknown"
        otherUsername = intent.getStringExtra("otherUsername") ?: "unknown"
        recorder = VoiceRecorder(this)

        list = findViewById(R.id.messagesList)
        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.itemAnimator = null
        adapter = ChatAdapter(this, currentUsername, otherUsername)
        adapter.actions = this
        list.adapter = adapter

        val openProfile = View.OnClickListener {
            startActivity(Intent(this, ProfileActivity::class.java).apply {
                putExtra("username", currentUsername)
                putExtra("otherUsername", otherUsername)
                putExtra("fromChat", true)
            })
        }
        findViewById<View>(R.id.contactAvatar).setOnClickListener(openProfile)
        findViewById<View>(R.id.contactNameText).setOnClickListener(openProfile)
        findViewById<View>(R.id.replyBarClose).setOnClickListener { setReply(null) }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { HiddenMessages.load(currentUsername) }
            rebuild()
        }

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.voiceCallButton).setOnClickListener { startCall(isVideo = false) }
        findViewById<View>(R.id.videoCallButton).setOnClickListener { startCall(isVideo = true) }
        findViewById<View>(R.id.attachButton).setOnClickListener { showAttachMenu() }
        cleanOldCameraFiles()

        bindHeader()
        Avatars.prefetch(otherUsername) { bindHeader(); adapter.notifyDataSetChanged() }
        Avatars.prefetch(currentUsername) { adapter.notifyDataSetChanged() }
        loadBadge()

        input = findViewById(R.id.messageInput)
        micButton = findViewById(R.id.micButton)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { updateMicOrSend() }
        })
        updateMicOrSend()
        setUpKeyboardGifs()
        setUpMicButton()
        setUpLockedPanel()

        startPolling()
    }

    override fun onResume() {
        super.onResume()
        VoicePlayer.addListener(playerListener)
        LocalMedia.listener = { refreshVisible() }
        FileResend.listener = { refreshVisible() }
        Outbox.listener = { rebuild() }
        Outbox.onSent = { lastSignature = ""; loadMessages() }
        Outbox.flush(this)
        // Older Android needs permission to put media in the public Matrix Backup folder.
        if (android.os.Build.VERSION.SDK_INT in 23..28 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 991) } catch (e: Exception) { }
        }
        AppState.openChat = Identity.parse(otherUsername)?.full() ?: otherUsername
        markRead()
        rebuild()
    }

    // This chat is on screen: its messages count as read, and its notification goes.
    private fun markRead() {
        ReadState.markRead(this, otherUsername, messages.lastOrNull()?.timestamp ?: 0L)
    }

    override fun onPause() {
        super.onPause()
        AppState.openChat = null
        VoicePlayer.removeListener(playerListener)
        if (recorder.isRecording && !locked) {
            recorder.cancel()
            showRecordingUi(false)
        }
    }

    private fun bindHeader() {
        findViewById<TextView>(R.id.contactNameText).text = Avatars.displayName(otherUsername)
        Avatars.load(findViewById<ImageView>(R.id.contactAvatar), otherUsername) {
            findViewById<TextView>(R.id.contactNameText).text = Avatars.displayName(otherUsername)
        }
    }

    private fun loadBadge() {
        lifecycleScope.launch {
            val badge = findViewById<TextView>(R.id.badgeText)
            badge.text = otherUsername
            try {
                val label = withContext(Dispatchers.IO) {
                    when {
                        AuthService.isOfficialAccount(otherUsername) -> "✓ Official Matrix Account"
                        authService.getUserRecord(otherUsername)?.verified == true -> "✓ Verified · $otherUsername"
                        else -> null
                    }
                }
                if (label != null) badge.text = label
            } catch (e: Exception) {
                // Badge is cosmetic - never worth crashing the chat over.
            }
        }
    }

    private fun startPolling() {
        val poll = object : Runnable {
            override fun run() {
                if (!pollingActive) return
                loadMessages()
                Outbox.flush(this@ChatActivity)
                FileResend.handleRequests(this@ChatActivity, currentUsername)
                FileResend.refresh()
                handler.postDelayed(this, 3000)
            }
        }
        handler.post(poll)
    }

    private fun loadMessages() {
        lifecycleScope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) {
                    messageService.getAllMessages(currentUsername, otherUsername)
                }
                // Include the texts: a resent file changes an existing message.
                val signature = "${fresh.size}:${fresh.lastOrNull()?.id}:${fresh.fold(0) { h, m -> 31 * h + m.text.hashCode() }}"
                if (signature == lastSignature) return@launch
                lastSignature = signature
                messages = fresh
                if (AppState.openChat != null) markRead()
                rebuild()
            } catch (e: Exception) {
                // A failed poll just retries on the next tick.
            }
        }
    }

    private fun rebuild() {
        if (!::adapter.isInitialized) return
        val atBottom = !list.canScrollVertically(1)
        adapter.submit(ChatAdapter.buildItems(messages, Outbox.forChat(currentUsername, otherUsername), HiddenMessages.all()))
        if (atBottom || adapter.itemCount <= 1) list.scrollToPosition(adapter.itemCount - 1)
    }

    private fun refreshVisible() {
        val lm = list.layoutManager as LinearLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first >= 0 && last >= first) adapter.notifyItemRangeChanged(first, last - first + 1)
    }

    private fun sendText(text: String) {
        val replyTo = replyingTo
        setReply(null)
        val full = if (replyTo != null) "${MessageContent.REPLY_PREFIX}${replyTo.id}]]$text" else text
        // Goes into the outbox: it shows at once and sends now if online, or by itself once back online.
        Outbox.sendText(this, currentUsername, otherUsername, full)
        rebuild()
    }

    private fun showAttachMenu() {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_attach, null)
        fun item(id: Int, action: () -> Unit) = view.findViewById<View>(id).setOnClickListener { sheet.dismiss(); action() }
        item(R.id.attachPicture) { pickFiles.launch(arrayOf("image/*")) }
        item(R.id.attachCamera) { chooseCamera() }
        item(R.id.attachDocument) { pickFiles.launch(DOCUMENT_TYPES) }
        item(R.id.attachVideo) { pickFiles.launch(arrayOf("video/*")) }
        item(R.id.attachFile) { pickFiles.launch(arrayOf("*/*")) }
        item(R.id.attachContact) { shareContact() }
        item(R.id.attachMeet) { lifecycleScope.launch { Meet.start(this@ChatActivity, currentUsername, sendTo = otherUsername) } }
        sheet.setContentView(view)
        sheet.show()
    }

    private fun chooseCamera() {
        AlertDialog.Builder(this)
            .setItems(arrayOf("Take a photo", "Record a video")) { _, which ->
                withCamera { openCamera(video = which == 1) }
            }
            .show()
    }

    private fun withCamera(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            afterCameraPermission = action
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun cameraDir() = java.io.File(cacheDir, "camera").apply { mkdirs() }

    private fun openCamera(video: Boolean) {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = java.io.File(cameraDir(), if (video) "VID_$stamp.mp4" else "IMG_$stamp.jpg")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
        cameraUri = uri
        try {
            if (video) recordVideo.launch(uri) else takePhoto.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "No camera app found on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    // Photos and videos taken for a chat are copied when sent, so old ones can go.
    private fun cleanOldCameraFiles() {
        val dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        cameraDir().listFiles()?.filter { it.lastModified() < dayAgo }?.forEach { it.delete() }
    }

    // Share someone's contact: typed in, or picked from my list.
    private fun shareContact() {
        val field = EditText(this).apply {
            hint = "name@subdomain, or a private subdomain"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val box = android.widget.FrameLayout(this).apply {
            val pad = (20 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Share a contact")
            .setMessage("Who do you want to send to ${Avatars.displayName(otherUsername)}?")
            .setView(box)
            .setPositiveButton("Send") { _, _ -> findContactToShare(field.text.toString()) }
            .setNeutralButton("Pick from my contacts") { _, _ -> pickContactToShare() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun findContactToShare(query: String) {
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { PeopleFinder(kv).resolve(query) }
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, "Couldn't search - check your connection", Toast.LENGTH_SHORT).show()
                return@launch
            }
            when (result) {
                is PeopleFinder.Result.Person -> sendContact(result.identity)
                is PeopleFinder.Result.PrivateOwners -> {
                    val people = result.people
                    if (people.size == 1) sendContact(people[0])
                    else AlertDialog.Builder(this@ChatActivity)
                        .setTitle("Who on ${result.subdomain}?")
                        .setItems(people.toTypedArray()) { _, which -> sendContact(people[which]) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                is PeopleFinder.Result.PublicSubdomain -> Toast.makeText(this@ChatActivity,
                    "${result.subdomain} is public, so type their name too, like name@${result.subdomain}", Toast.LENGTH_LONG).show()
                is PeopleFinder.Result.NotFound -> Toast.makeText(this@ChatActivity, result.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun pickContactToShare() {
        lifecycleScope.launch {
            val contacts = try {
                withContext(Dispatchers.IO) { ContactService(kv).listContacts(currentUsername) }
            } catch (e: Exception) { emptyList() }
                .filter { it != Identity.parse(otherUsername)?.full() }
            if (contacts.isEmpty()) {
                Toast.makeText(this@ChatActivity, "You don't have any other contacts yet", Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@ChatActivity)
                .setTitle("Share a contact")
                .setItems(contacts.map { "${Avatars.displayName(it)}  ($it)" }.toTypedArray()) { _, which ->
                    sendContact(contacts[which])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun sendContact(identity: String) {
        val id = Identity.parse(identity)?.full() ?: identity
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) {
                    try { ProfileService(kv).get(id)?.name } catch (e: Exception) { null }
                }?.takeIf { it.isNotBlank() } ?: Identity.parse(id)?.username ?: id
                val text = MessageContent.Contact(id, name).toMessageText()
                withContext(Dispatchers.IO) { messageService.sendMessage(currentUsername, otherUsername, text) }
                Toast.makeText(this@ChatActivity, "Invitation sent", Toast.LENGTH_SHORT).show()
                lastSignature = ""
                loadMessages()
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, "Couldn't send - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun openChatWith(identity: String) {
        val id = Identity.parse(identity)?.full() ?: identity
        if (id == Identity.parse(otherUsername)?.full()) {
            list.scrollToPosition(adapter.itemCount - 1)
            return
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { ContactService(kv).addContact(currentUsername, id) }
            } catch (e: Exception) { /* they get added when a message is sent anyway */ }
            startActivity(Intent(this@ChatActivity, ChatActivity::class.java).apply {
                putExtra("username", currentUsername)
                putExtra("otherUsername", id)
            })
        }
    }

    private fun sendPickedFile(uri: Uri, fromCamera: Boolean = false) {
        if (!fromCamera) try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) { /* not needed for a one-off copy */ }
        val (name, size) = FileService.describe(this, uri)
        if (size > FileService.MAX_FILE_BYTES) {
            Toast.makeText(this, "That file is bigger than 2 GB", Toast.LENGTH_LONG).show()
            return
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        Outbox.sendFile(this, currentUsername, otherUsername, uri, name, mime, size)
        list.scrollToPosition(adapter.itemCount - 1)
    }

    // GIFs and stickers picked in Gboard (or any keyboard that supports it).
    private fun setUpKeyboardGifs() {
        ViewCompat.setOnReceiveContentListener(input, arrayOf("image/*")) { _, payload ->
            val split = payload.partition { it.uri != null }
            val withUri = split.first
            if (withUri != null) {
                val item = withUri.clip.getItemAt(0)
                val mime = withUri.clip.description.getMimeType(0) ?: "image/gif"
                // Copy it right away: the keyboard's permission to read it doesn't last.
                val copy = try {
                    val f = LocalMedia.newTempFile(this, if (mime.contains("gif")) ".gif" else ".img")
                    contentResolver.openInputStream(item.uri)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                    f.takeIf { it.length() > 0 }
                } catch (e: Exception) { null }
                if (copy == null) {
                    Toast.makeText(this, "Couldn't get that GIF", Toast.LENGTH_SHORT).show()
                } else {
                    askHowToSend(copy, mime)
                }
            }
            split.second
        }
    }

    private fun askHowToSend(file: java.io.File, mime: String) {
        var sent = false
        AlertDialog.Builder(this)
            .setTitle("Send this?")
            .setItems(arrayOf("Send as sticker", "Send as GIF", "Cancel")) { _, which ->
                when (which) {
                    0, 1 -> {
                        sent = true
                        Outbox.sendImage(this, currentUsername, otherUsername, file, mime, sticker = which == 0)
                        list.scrollToPosition(adapter.itemCount - 1)
                    }
                }
            }
            .setOnDismissListener { if (!sent) file.delete() }
            .show()
    }

    // ---- message actions (long-press menu) ----

    private fun setReply(m: ChatMessage?) {
        replyingTo = m
        val bar = findViewById<View>(R.id.replyBar)
        if (m == null) {
            bar.visibility = View.GONE
            return
        }
        findViewById<TextView>(R.id.replyBarName).text = if (m.from == currentUsername) "You" else Avatars.displayName(otherUsername)
        findViewById<TextView>(R.id.replyBarText).text = MessageContent.preview(m.text)
        bar.visibility = View.VISIBLE
        input.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    override fun reply(m: ChatMessage) = setReply(m)

    override fun scrollTo(messageId: String) {
        val pos = adapter.positionOf(messageId)
        if (pos >= 0) list.smoothScrollToPosition(pos)
        else Toast.makeText(this, "That message isn't here any more", Toast.LENGTH_SHORT).show()
    }

    override fun edit(m: ChatMessage) {
        val field = EditText(this).apply {
            setText(MessageContent.withoutReply(m.text))
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle("Edit message")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val newBody = field.text.toString().trim()
                if (newBody.isEmpty() || newBody == MessageContent.withoutReply(m.text)) return@setPositiveButton
                val reply = MessageContent.replyTo(m.text)
                val newText = if (reply != null) "${MessageContent.REPLY_PREFIX}$reply]]$newBody" else newBody
                lifecycleScope.launch {
                    val ok = try {
                        withContext(Dispatchers.IO) { messageService.editMessage(currentUsername, otherUsername, m.id, newText) }
                    } catch (e: Exception) { false }
                    if (!ok) Toast.makeText(this@ChatActivity, "Couldn't edit - check your connection", Toast.LENGTH_SHORT).show()
                    lastSignature = ""
                    loadMessages()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun deleteForMe(m: ChatMessage) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { HiddenMessages.hide(currentUsername, m.id) }
                rebuild()
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, "Couldn't delete - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun deleteForEveryone(m: ChatMessage) {
        lifecycleScope.launch {
            try {
                val removed = withContext(Dispatchers.IO) { messageService.deleteForEveryone(currentUsername, otherUsername, m.id) }
                // A file still waiting on the server shouldn't be delivered any more.
                val fileId = when (val c = removed?.let { MessageContent.parse(it.text) }) {
                    is MessageContent.Voice -> c.fileId
                    is MessageContent.File -> c.fileId
                    is MessageContent.Image -> c.fileId
                    else -> null
                }
                if (fileId != null) withContext(Dispatchers.IO) {
                    FileService.delete(fileId)
                    LocalMedia.deleteFromPhone(this@ChatActivity, fileId)
                }
                lastSignature = ""
                loadMessages()
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, "Couldn't delete - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun forward(m: ChatMessage) {
        lifecycleScope.launch {
            val contacts = try {
                withContext(Dispatchers.IO) { ContactService(kv).listContacts(currentUsername) }
            } catch (e: Exception) { emptyList() }
            if (contacts.isEmpty()) {
                Toast.makeText(this@ChatActivity, "You don't have any contacts to forward to yet", Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@ChatActivity)
                .setTitle("Forward to…")
                .setItems(contacts.map { "${Avatars.displayName(it)}  ($it)" }.toTypedArray()) { _, which ->
                    val to = contacts[which]
                    Toast.makeText(this@ChatActivity, "Forwarding…", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { Forwarder.forward(applicationContext, currentUsername, to, m) }
                            Toast.makeText(this@ChatActivity, "Forwarded to ${Avatars.displayName(to)}", Toast.LENGTH_SHORT).show()
                            if (to == otherUsername) { lastSignature = ""; loadMessages() }
                        } catch (e: Forwarder.NotOnPhoneException) {
                            Toast.makeText(this@ChatActivity, e.message, Toast.LENGTH_LONG).show()
                        } catch (e: Exception) {
                            Toast.makeText(this@ChatActivity, "Couldn't forward - check your connection", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun startCall(isVideo: Boolean) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { callService.startCall(currentUsername, otherUsername) }
                startActivity(Intent(this@ChatActivity, CallActivity::class.java).apply {
                    putExtra("username", currentUsername)
                    putExtra("otherUsername", otherUsername)
                    putExtra("startAsVideo", isVideo)
                    putExtra("isIncoming", false)
                })
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, "Couldn't start the call - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun hasText() = input.text.toString().isNotBlank()

    private fun updateMicOrSend() {
        micButton.setImageResource(if (hasText()) R.drawable.ic_send else R.drawable.ic_mic)
        micButton.contentDescription = if (hasText()) "Send" else "Hold to record a voice message"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpMicButton() {
        micButton.setOnTouchListener { view, event ->
            if (hasText()) {
                if (event.action == MotionEvent.ACTION_UP) {
                    val text = input.text.toString().trim()
                    input.text.clear()
                    sendText(text)
                    view.performClick()
                }
                return@setOnTouchListener true
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (!hasMicPermission()) {
                        requestMicPermission()
                        return@setOnTouchListener true
                    }
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    locked = false
                    cancelled = false
                    startRecording()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (recorder.isRecording && !locked && !cancelled) {
                        val dx = event.rawX - touchStartX
                        val dy = touchStartY - event.rawY
                        val slide = findViewById<View>(R.id.slideToCancel)
                        slide.translationX = minOf(0f, dx)
                        slide.alpha = (1f + dx / (160 * density)).coerceIn(0.2f, 1f)
                        findViewById<View>(R.id.lockChevron).translationY = -maxOf(0f, dy) / 3
                        when {
                            -dx > 140 * density -> {
                                cancelled = true
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                recorder.cancel()
                                showRecordingUi(false)
                            }
                            dy > 90 * density -> {
                                locked = true
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                showLockedPanel()
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (recorder.isRecording && !locked && !cancelled) {
                        if (System.currentTimeMillis() - holdStartedAt < 600) {
                            recorder.cancel()
                            showRecordingUi(false)
                            Toast.makeText(this, "Hold to record, release to send", Toast.LENGTH_SHORT).show()
                        } else {
                            finishAndSend()
                        }
                    }
                    view.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun startRecording() {
        try {
            VoicePlayer.stop()
            recorder.onTick = { elapsed, level ->
                val t = MessageContent.formatDuration(elapsed)
                findViewById<TextView>(R.id.recordTimer).text = t
                findViewById<TextView>(R.id.lockedTimer).text = t
                findViewById<WaveformView>(R.id.lockedWave).addLiveLevel(level)
                val dot = findViewById<View>(R.id.recordDot)
                dot.alpha = if ((elapsed / 500) % 2 == 0L) 1f else 0.25f
            }
            recorder.start()
            holdStartedAt = System.currentTimeMillis()
            micButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showRecordingUi(true)
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't start recording: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRecordingUi(on: Boolean) {
        findViewById<View>(R.id.normalInput).visibility = if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.recordingInput).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<View>(R.id.lockHint).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<View>(R.id.slideToCancel).apply { translationX = 0f; alpha = 1f }
        findViewById<TextView>(R.id.recordTimer).text = "0:00"
        micButton.animate().scaleX(if (on) 1.35f else 1f).scaleY(if (on) 1.35f else 1f).setDuration(150).start()
        if (!on) {
            findViewById<View>(R.id.lockedPanel).visibility = View.GONE
            findViewById<View>(R.id.inputBar).visibility = View.VISIBLE
            findViewById<WaveformView>(R.id.lockedWave).clearLive()
        }
    }

    private fun finishAndSend() {
        if (VoicePlayer.currentId == DRAFT_ID) VoicePlayer.stop()
        val result = recorder.finish()
        showRecordingUi(false)
        if (result == null || result.durationMs < 500) {
            result?.file?.delete()
            Toast.makeText(this, "Recording too short", Toast.LENGTH_SHORT).show()
            return
        }
        Outbox.sendVoice(this, currentUsername, otherUsername, result)
        list.scrollToPosition(adapter.itemCount - 1)
    }

    private fun showLockedPanel() {
        findViewById<View>(R.id.lockHint).visibility = View.GONE
        findViewById<View>(R.id.inputBar).visibility = View.GONE
        micButton.scaleX = 1f
        micButton.scaleY = 1f
        val panel = findViewById<View>(R.id.lockedPanel)
        panel.visibility = View.VISIBLE
        panel.translationY = 60 * density
        panel.alpha = 0f
        panel.animate().translationY(0f).alpha(1f).setDuration(180).start()
        showLiveMode(true)
    }

    private fun showLiveMode(live: Boolean) {
        val wave = findViewById<WaveformView>(R.id.lockedWave)
        wave.liveMode = live
        wave.showThumb = !live
        wave.onSeek = if (live) null else { f -> VoicePlayer.seek(DRAFT_ID, f, recorder.elapsedMs()) }
        findViewById<View>(R.id.draftPlayButton).visibility = if (live) View.GONE else View.VISIBLE
        val pr = findViewById<ImageButton>(R.id.lockedPauseResume)
        pr.setImageResource(if (live) R.drawable.ic_pause else R.drawable.ic_mic)
        pr.contentDescription = if (live) "Pause recording" else "Continue recording"
        wave.invalidate()
    }

    private val draftListener: () -> Unit = {
        if (findViewById<View>(R.id.lockedPanel).visibility == View.VISIBLE && recorder.isPaused) {
            val playing = VoicePlayer.currentId == DRAFT_ID && VoicePlayer.isPlaying
            findViewById<ImageButton>(R.id.draftPlayButton)
                .setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            val total = recorder.elapsedMs().coerceAtLeast(1)
            val pos = VoicePlayer.positionMs(DRAFT_ID).toLong()
            findViewById<WaveformView>(R.id.lockedWave).progress = pos.toFloat() / total
            findViewById<TextView>(R.id.lockedTimer).text =
                MessageContent.formatDuration(if (pos > 0) pos else total)
        }
    }

    private fun setUpLockedPanel() {
        VoicePlayer.addListener(draftListener)

        findViewById<View>(R.id.lockedTrash).setOnClickListener {
            if (VoicePlayer.currentId == DRAFT_ID) VoicePlayer.stop()
            recorder.cancel()
            showRecordingUi(false)
            Toast.makeText(this, "Voice message deleted", Toast.LENGTH_SHORT).show()
        }

        findViewById<View>(R.id.lockedSend).setOnClickListener { finishAndSend() }

        findViewById<View>(R.id.lockedPauseResume).setOnClickListener {
            if (!recorder.isPaused) {
                recorder.pause()
                // Show the whole recording so far as a waveform you can play.
                val wave = findViewById<WaveformView>(R.id.lockedWave)
                wave.setBars(barsFrom(recorder.amplitudes))
                wave.progress = 0f
                showLiveMode(false)
                findViewById<TextView>(R.id.lockedTimer).text = MessageContent.formatDuration(recorder.elapsedMs())
            } else {
                if (VoicePlayer.currentId == DRAFT_ID) VoicePlayer.stop()
                try {
                    recorder.resume()
                    showLiveMode(true)
                } catch (e: Exception) {
                    Toast.makeText(this, "Couldn't continue recording", Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<View>(R.id.draftPlayButton).setOnClickListener {
            if (VoicePlayer.currentId == DRAFT_ID) {
                if (VoicePlayer.isPlaying) VoicePlayer.pause() else VoicePlayer.resume()
                return@setOnClickListener
            }
            val draft = recorder.draft()
            if (draft == null) {
                Toast.makeText(this, "Nothing recorded yet", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                VoicePlayer.play(this, DRAFT_ID, draft, "Your draft")
            } catch (e: Exception) {
                Toast.makeText(this, "Couldn't play the draft", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun barsFrom(samples: List<Float>): ByteArray {
        val n = MessageContent.WAVEFORM_BARS
        if (samples.isEmpty()) return ByteArray(n) { 20 }
        return ByteArray(n) { i ->
            val from = (i * samples.size / n).coerceAtMost(samples.size - 1)
            val to = maxOf(from + 1, (i + 1) * samples.size / n).coerceAtMost(samples.size)
            val peak = samples.subList(from, to).maxOrNull() ?: 0f
            (Math.sqrt(peak.toDouble()) * 255).toInt().coerceIn(12, 255).toByte()
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission() {
        if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)) {
            showEnableMicInSettingsDialog()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RECORD_AUDIO_REQUEST_CODE &&
            (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED)
        ) {
            showEnableMicInSettingsDialog()
        }
    }

    private fun showEnableMicInSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle("Microphone access needed")
            .setMessage("Please enable the microphone in the app settings to send voice messages.")
            .setPositiveButton("Open Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                })
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        pollingActive = false
        handler.removeCallbacksAndMessages(null)
        VoicePlayer.removeListener(draftListener)
        if (VoicePlayer.currentId == DRAFT_ID) VoicePlayer.stop()
        if (recorder.isRecording) recorder.cancel()
        if (LocalMedia.listener != null) LocalMedia.listener = null
        FileResend.listener = null
        Outbox.listener = null
        Outbox.onSent = null
        // Voice notes keep playing after leaving the chat; Home shows a player bar.
    }

    companion object {
        private const val DRAFT_ID = "__draft__"
    }
}
