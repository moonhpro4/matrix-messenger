package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeActivity : AppCompatActivity() {

    private val kv = CloudflareKvClient()
    private val contactService = ContactService(kv)
    private val messageService = MessageService(kv)
    private val authService = AuthService(kv)
    private val finder = PeopleFinder(kv)

    private lateinit var currentUsername: String
    private lateinit var list: RecyclerView
    private val adapter = RowsAdapter()

    data class Row(
        val identity: String,
        val preview: String,
        val time: Long,
        val kind: Kind = Kind.CHAT
    ) {
        enum class Kind { CHAT, NEW_PERSON, PUBLIC_SUBDOMAIN, INFO }
    }

    private var chats: List<Row> = emptyList()
    private var searchJob: Job? = null
    private var pollJob: Job? = null

    private val playerListener: () -> Unit = { updateMiniPlayer() }

    override fun onCreate(savedInstanceState: Bundle?) {
        AccountSync.applyRestoredTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        AccountSync.applyRestoredLanguage()

        currentUsername = intent.getStringExtra("username") ?: SessionManager.getSession(this) ?: "unknown"

        findViewById<TextView>(R.id.welcomeText).text = "Welcome, $currentUsername"
        setUpNotifications()
        announceShared()
        TurnConfig.prefetch()
        Updater.check(this)
        MediaCleanup.maybeCheck(this)

        list = findViewById(R.id.contactsList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<View>(R.id.settingsButton).setOnClickListener { showMenu(it) }
        findViewById<View>(R.id.newChatButton).setOnClickListener { showNewChatDialog() }

        val searchInput = findViewById<EditText>(R.id.searchInput)
        findViewById<View>(R.id.searchButton).setOnClickListener {
            if (searchInput.visibility == View.VISIBLE) {
                searchInput.setText("")
                searchInput.visibility = View.GONE
                hideKeyboard(searchInput)
            } else {
                searchInput.visibility = View.VISIBLE
                searchInput.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { onSearch(s.toString()) }
        })

        findViewById<View>(R.id.miniPlayPause).setOnClickListener {
            if (VoicePlayer.isPlaying) VoicePlayer.pause() else VoicePlayer.resume()
        }
        findViewById<View>(R.id.miniClose).setOnClickListener { VoicePlayer.stop() }
        findViewById<View>(R.id.miniSpeed).setOnClickListener { VoicePlayer.cycleSpeed(this) }

        Avatars.prefetch(currentUsername) {}
        AccountSync.autoSaveIfDue(this, currentUsername)
    }

    // The server no longer knows this phone's key: back to the login screen.
    private fun sessionEnded(): Boolean {
        if (Session.key != null || isFinishing) return false
        startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (sessionEnded()) return
        Updater.resume(this)
        VoicePlayer.addListener(playerListener)
        updateMiniPlayer()
        LocalMedia.listener = null
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (true) {
                if (sessionEnded()) return@launch
                checkBanned()
                loadChats()
                delay(10_000)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
        VoicePlayer.removeListener(playerListener)
    }

    override fun onStop() {
        super.onStop()
        AccountSync.pushSettings(this, currentUsername)
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 6, 0, "📹 Meet")
        menu.menu.add(0, 1, 0, "Edit profile")
        menu.menu.add(0, 2, 1, "Backups")
        menu.menu.add(0, 3, 2, "Settings")
        menu.menu.add(0, 4, 3, "Log out")
        if (AuthService.isOfficialAccount(currentUsername)) menu.menu.add(0, 5, 0, "Admin panel")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> startActivity(Intent(this, WelcomeActivity::class.java).apply {
                    putExtra("username", currentUsername)
                    putExtra("editOnly", true)
                })
                2 -> startActivity(Intent(this, BackupsActivity::class.java).putExtra("username", currentUsername))
                5 -> startActivity(Intent(this, AdminActivity::class.java).putExtra("username", currentUsername))
                6 -> AlertDialog.Builder(this)
                    .setTitle("Matrix Meet")
                    .setItems(arrayOf("New meeting", "Join a meeting")) { _, which ->
                        if (which == 0) lifecycleScope.launch { Meet.start(this@HomeActivity, currentUsername) }
                        else Meet.askToJoin(this)
                    }
                    .show()
                3 -> startActivity(Intent(this, SettingsActivity::class.java).putExtra("username", currentUsername))
                4 -> AlertDialog.Builder(this)
                    .setTitle("Log out?")
                    .setMessage("Your chats stay saved on your account. Log back in any time to get them.")
                    .setPositiveButton("Log out") { _, _ ->
                        AccountSync.pushSettings(this, currentUsername)
                        SessionManager.logOut(this)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            true
        }
        menu.show()
    }

    // Calls and messages arrive through a background service; Android 13+ also asks
    // for notification permission, and Android 14+ for showing calls full screen.
    private val askNotifications = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        startBackgroundDelivery()
        askFullScreenCalls()
    }

    private fun setUpNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startBackgroundDelivery()
            askFullScreenCalls()
        }
    }

    // Push when this phone has Google's push service; otherwise the background service.
    private fun startBackgroundDelivery() {
        if (!Push.working(this)) NotificationService.start(this, currentUsername)
        Push.setUp(this)
    }

    private fun askFullScreenCalls() {
        if (android.os.Build.VERSION.SDK_INT < 34) return
        val nm = getSystemService(android.app.NotificationManager::class.java)
        val prefs = getSharedPreferences("call_sounds", MODE_PRIVATE)
        if (nm.canUseFullScreenIntent() || prefs.getBoolean("asked_full_screen", false)) return
        prefs.edit().putBoolean("asked_full_screen", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Show calls on your screen")
            .setMessage("So incoming calls can ring full screen like a phone call, allow Matrix Messenger to show full screen notifications.")
            .setPositiveButton("Allow") { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                        .setData(android.net.Uri.parse("package:$packageName")))
                } catch (e: Exception) { }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    // A one-time announcement of Matrix Shared.
    private fun announceShared() {
        val prefs = getSharedPreferences("announcements", MODE_PRIVATE)
        if (prefs.getBoolean("matrix_shared", false) || currentUsername.substringBefore("@").contains("+")) return
        prefs.edit().putBoolean("matrix_shared", true).apply()
        AlertDialog.Builder(this)
            .setTitle("📢 Introducing Matrix Shared")
            .setMessage("Make private Matrix accounts for many people (100+): your team, class or family. Each person gets their own link and QR code that logs them straight in. If someone loses their login, they can email you for a new password.\n\nFind it in Settings → Matrix Shared.")
            .setPositiveButton("Try it") { _, _ -> startActivity(Intent(this, SharedActivity::class.java).putExtra("username", currentUsername)) }
            .setNegativeButton("Later", null)
            .show()
    }

    private var lastBanCheck = 0L

    // A banned account gets logged out (checked at most once a minute).
    private suspend fun checkBanned() {
        if (System.currentTimeMillis() - lastBanCheck < 60_000) return
        lastBanCheck = System.currentTimeMillis()
        val reason = withContext(Dispatchers.IO) { BanCheck.reason(currentUsername) } ?: return
        pollJob?.cancel()
        BanCheck.show(this, reason) { SessionManager.logOut(this) }
    }

    private suspend fun loadChats() {
        FileResend.handleRequests(this, currentUsername)
        FileResend.refresh()
        try {
            val contacts = withContext(Dispatchers.IO) { contactService.listContacts(currentUsername) }
            val rows = withContext(Dispatchers.IO) {
                contacts.map { contact ->
                    async {
                        val msgs = try {
                            HiddenMessages.load(currentUsername)
                            val hidden = HiddenMessages.all()
                            messageService.getAllMessages(currentUsername, contact).filter { it.id !in hidden }
                        } catch (e: Exception) { emptyList() }
                        // Files are delivered straight away: start downloading
                        // anything new even before the chat is opened.
                        msgs.takeLast(20).filter { it.from != currentUsername }.forEach { m ->
                            when (val c = MessageContent.parse(m.text)) {
                                is MessageContent.Voice -> LocalMedia.autoDownload(this@HomeActivity, c.fileId, "voice.m4a", c.size, currentUsername, contact)
                                is MessageContent.File -> LocalMedia.autoDownload(this@HomeActivity, c.fileId, c.name, c.size, currentUsername, contact)
                                is MessageContent.Image -> LocalMedia.autoDownload(this@HomeActivity, c.fileId,
                                    "image." + (if (c.mime.contains("gif")) "gif" else c.mime.substringAfter("/", "png")), c.size, currentUsername, contact)
                                else -> {}
                            }
                        }
                        val last = msgs.lastOrNull()
                        val preview = when {
                            last == null -> "Tap to start chatting"
                            last.from == currentUsername -> "You: " + MessageContent.preview(last.text)
                            else -> MessageContent.preview(last.text)
                        }
                        Row(contact, preview, last?.timestamp ?: 0L)
                    }
                }.awaitAll()
            }
            chats = rows.sortedByDescending { it.time }
            if (findViewById<EditText>(R.id.searchInput).text.isBlank()) showRows(chats)
            chats.forEach { r -> Avatars.prefetch(r.identity) { adapter.notifyDataSetChanged() } }
        } catch (e: Exception) {
            if (chats.isEmpty()) Toast.makeText(this, "Couldn't load chats - check your connection", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRows(rows: List<Row>) {
        adapter.rows = rows
        adapter.notifyDataSetChanged()
        findViewById<View>(R.id.emptyText).visibility =
            if (rows.isEmpty() && findViewById<EditText>(R.id.searchInput).text.isBlank()) View.VISIBLE else View.GONE
    }

    private fun onSearch(raw: String) {
        val q = raw.trim().lowercase()
        searchJob?.cancel()
        if (q.isBlank()) {
            showRows(chats)
            return
        }
        val local = chats.filter {
            it.identity.contains(q) || Avatars.displayName(it.identity).lowercase().contains(q)
        }
        showRows(local)
        searchJob = lifecycleScope.launch {
            delay(350) // wait until they stop typing
            val extra = ArrayList<Row>()
            try {
                if (q.contains("@") || finder.looksLikeSubdomain(q)) {
                    when (val r = withContext(Dispatchers.IO) { finder.resolve(q) }) {
                        is PeopleFinder.Result.Person ->
                            if (chats.none { it.identity == r.identity }) extra.add(Row(r.identity, "Tap to start chatting", 0, Row.Kind.NEW_PERSON))
                        is PeopleFinder.Result.PrivateOwners -> r.people.filter { p -> chats.none { it.identity == p } }
                            .forEach { extra.add(Row(it, "Owner of private subdomain ${r.subdomain}", 0, Row.Kind.NEW_PERSON)) }
                        is PeopleFinder.Result.PublicSubdomain ->
                            extra.add(Row(r.subdomain, "Public subdomain - tap to specify the person", 0, Row.Kind.PUBLIC_SUBDOMAIN))
                        is PeopleFinder.Result.NotFound -> extra.add(Row(q, r.message, 0, Row.Kind.INFO))
                    }
                } else {
                    val found = withContext(Dispatchers.IO) { kv.searchAccounts(q) }
                    found.filter { f -> f != currentUsername && chats.none { it.identity == f } }
                        .forEach { extra.add(Row(it, "Tap to start chatting", 0, Row.Kind.NEW_PERSON)) }
                }
            } catch (e: Exception) { /* offline: show local matches only */ }
            showRows(local + extra)
        }
    }

    private fun showNewChatDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val hint = TextView(this).apply {
            text = "Type someone's subdomain (if it's private, that's all you need) or their full address, like bob@matrix.fun."
            textSize = 14f
        }
        val field = EditText(this).apply { this.hint = "subdomain or username@subdomain"; isSingleLine = true }
        box.addView(hint)
        box.addView(field)
        AlertDialog.Builder(this)
            .setTitle("New chat")
            .setView(box)
            .setPositiveButton("Next") { _, _ -> startChatWith(field.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startChatWith(query: String) {
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { finder.resolve(query) }
            } catch (e: Exception) {
                PeopleFinder.Result.NotFound("Couldn't search - check your connection.")
            }
            when (result) {
                is PeopleFinder.Result.Person -> openOrAdd(result.identity)
                is PeopleFinder.Result.PrivateOwners ->
                    if (result.people.size == 1) openOrAdd(result.people[0])
                    else pickFrom(result.subdomain, result.people)
                is PeopleFinder.Result.PublicSubdomain -> askWhichPerson(result.subdomain)
                is PeopleFinder.Result.NotFound -> AlertDialog.Builder(this@HomeActivity)
                    .setMessage(result.message).setPositiveButton("OK", null).show()
            }
        }
    }

    // Public subdomains are shared by many people, so ask who.
    private fun askWhichPerson(subdomain: String) {
        val field = EditText(this).apply { hint = "username"; isSingleLine = true }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { setPadding(pad, 0, pad, 0); addView(field, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this)
            .setTitle("This is a public subdomain")
            .setMessage("Lots of people can have an account on $subdomain. Please specify this person:")
            .setView(box)
            .setPositiveButton("Chat") { _, _ ->
                val name = field.text.toString().trim().removeSuffix("@$subdomain")
                if (name.isNotBlank()) startChatWith("$name@$subdomain")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickFrom(subdomain: String, people: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("People on $subdomain")
            .setItems(people.toTypedArray()) { _, i -> openOrAdd(people[i]) }
            .show()
    }

    private fun openOrAdd(identity: String) {
        if (identity == currentUsername) {
            Toast.makeText(this, "That's you!", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { contactService.addContact(currentUsername, identity) } catch (e: Exception) { AuthResult.fail("Couldn't reach the server.") }
            }
            if (result.success || result.errorMessage == "Already in your contacts.") {
                openChat(identity)
            } else {
                Toast.makeText(this@HomeActivity, result.errorMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openProfile(identity: String) {
        startActivity(Intent(this, ProfileActivity::class.java).apply {
            putExtra("username", currentUsername)
            putExtra("otherUsername", identity)
        })
    }

    // Holding someone's photo: see who they are, or remove them.
    private fun contactMenu(identity: String) {
        AlertDialog.Builder(this)
            .setTitle(Avatars.displayName(identity))
            .setItems(arrayOf("Info", "📹 Meet", "Delete contact")) { _, which ->
                when (which) {
                    0 -> showContactInfo(identity)
                    1 -> lifecycleScope.launch { Meet.start(this@HomeActivity, currentUsername, sendTo = identity) }
                    else -> confirmDeleteContact(identity)
                }
            }
            .show()
    }

    private fun showContactInfo(identity: String) {
        val id = Identity.parse(identity)
        AlertDialog.Builder(this)
            .setTitle("Info")
            .setMessage("Name: ${Avatars.displayName(identity)}\nUsername: ${id?.username ?: identity}\nSubdomain: ${id?.subdomain ?: "-"}")
            .setPositiveButton("OK", null)
            .setNeutralButton("View profile") { _, _ -> openProfile(identity) }
            .show()
    }

    private fun confirmDeleteContact(identity: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${Avatars.displayName(identity)}?")
            .setMessage("They're removed from your contacts and your chat with them is deleted for good, with its photos, videos and files, for both of you. This can't be undone.")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val files = messageService.deleteConversation(currentUsername, identity)
                            files.forEach { LocalMedia.deleteFromPhone(this@HomeActivity, it) }
                            contactService.removeContact(currentUsername, identity)
                        }
                        MessageNotifications.cancel(this@HomeActivity, identity)
                        Toast.makeText(this@HomeActivity, "Deleted ${Avatars.displayName(identity)} and your chat", Toast.LENGTH_SHORT).show()
                        loadChats()
                    } catch (e: Exception) {
                        Toast.makeText(this@HomeActivity, "Couldn't delete - check your connection", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openChat(contactIdentity: String) {
        startActivity(Intent(this, ChatActivity::class.java).apply {
            putExtra("username", currentUsername)
            putExtra("otherUsername", contactIdentity)
        })
    }

    private fun updateMiniPlayer() {
        val bar = findViewById<View>(R.id.miniPlayer)
        val id = VoicePlayer.currentId
        if (id == null || id.startsWith("__")) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        findViewById<ImageButton>(R.id.miniPlayPause)
            .setImageResource(if (VoicePlayer.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        findViewById<TextView>(R.id.miniLabel).text = "🎤 ${VoicePlayer.currentLabel} · " +
            MessageContent.formatDuration(VoicePlayer.positionMs(id).toLong())
        findViewById<TextView>(R.id.miniSpeed).apply {
            text = VoicePlayer.speedLabel()
            visibility = if (VoicePlayer.speedSupported) View.VISIBLE else View.GONE
        }
    }

    private fun hideKeyboard(v: View) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
    }

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("dd/MM/yy", Locale.getDefault())

    private fun timeLabel(epochSec: Long): String {
        if (epochSec <= 0) return ""
        val day = ChatAdapter.dayLabel(epochSec)
        return when (day) {
            "Today" -> timeFormat.format(Date(epochSec * 1000))
            "Yesterday" -> "Yesterday"
            else -> dateFormat.format(Date(epochSec * 1000))
        }
    }

    inner class RowsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Row> = emptyList()

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_chat, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            val v = holder.itemView
            val avatar = v.findViewById<ImageView>(R.id.avatar)
            val name = v.findViewById<TextView>(R.id.nameText)
            v.findViewById<TextView>(R.id.previewText).text = row.preview
            v.findViewById<TextView>(R.id.timeText).text = timeLabel(row.time)
            avatar.setOnClickListener(null)
            avatar.setOnLongClickListener(null)
            v.setOnLongClickListener(null)
            when (row.kind) {
                Row.Kind.CHAT, Row.Kind.NEW_PERSON -> {
                    Avatars.load(avatar, row.identity)
                    val badge = when {
                        AuthService.isOfficialAccount(row.identity) -> " ✓"
                        else -> ""
                    }
                    name.text = Avatars.displayName(row.identity) + badge
                    v.setOnClickListener { if (row.kind == Row.Kind.CHAT) openChat(row.identity) else openOrAdd(row.identity) }
                    avatar.setOnClickListener { openProfile(row.identity) }
                    if (row.kind == Row.Kind.CHAT) {
                        avatar.setOnLongClickListener { contactMenu(row.identity); true }
                        v.setOnLongClickListener { contactMenu(row.identity); true }
                    }
                }
                Row.Kind.PUBLIC_SUBDOMAIN -> {
                    avatar.setImageResource(R.drawable.avatar_placeholder)
                    name.text = row.identity
                    v.setOnClickListener { askWhichPerson(row.identity) }
                }
                Row.Kind.INFO -> {
                    avatar.setImageResource(R.drawable.avatar_placeholder)
                    name.text = row.identity
                    v.setOnClickListener(null)
                }
            }
        }
    }
}
