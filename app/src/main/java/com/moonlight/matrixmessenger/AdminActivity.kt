package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Only for the official Matrix account: everyone on Matrix, with ban / verify / add.
class AdminActivity : AppCompatActivity() {

    private lateinit var me: String
    private lateinit var search: EditText
    private lateinit var empty: TextView
    private lateinit var stats: TextView
    private val users = ArrayList<AdminService.User>()
    private var total = 0
    private var loading = false
    private var searchJob: Job? = null
    private val adapter = UsersAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        me = intent.getStringExtra("username") ?: ""
        if (!AuthService.isOfficialAccount(me)) { finish(); return }
        setContentView(R.layout.activity_admin)

        search = findViewById(R.id.adminSearch)
        empty = findViewById(R.id.adminEmpty)
        stats = findViewById(R.id.statsText)
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.adminLogout).setOnClickListener {
            AdminService.forget(this)
            Toast.makeText(this, "Admin panel locked", Toast.LENGTH_SHORT).show()
            finish()
        }

        val list = findViewById<RecyclerView>(R.id.adminList)
        val lm = LinearLayoutManager(this)
        list.layoutManager = lm
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!loading && users.size < total && lm.findLastVisibleItemPosition() >= users.size - 5) load(more = true)
            }
        })
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchJob?.cancel()
                searchJob = lifecycleScope.launch { delay(350); load(more = false) }
            }
        })

        if (AdminService.hasToken(this)) load(more = false) else askPassword()
    }

    private fun askPassword() {
        val field = EditText(this).apply {
            hint = "Admin password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Admin panel")
            .setMessage("Enter the admin password (the one set on the server).")
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("Open") { _, _ ->
                lifecycleScope.launch {
                    val error = withContext(Dispatchers.IO) { AdminService.login(this@AdminActivity, field.text.toString()) }
                    if (error == null) load(more = false)
                    else {
                        Toast.makeText(this@AdminActivity, error, Toast.LENGTH_LONG).show()
                        askPassword()
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .show()
    }

    private fun load(more: Boolean) {
        if (loading && more) return
        loading = true
        val query = search.text.toString().trim().lowercase()
        val offset = if (more) users.size else 0
        lifecycleScope.launch {
            try {
                val page = withContext(Dispatchers.IO) { AdminService.users(this@AdminActivity, query, offset) }
                if (query != search.text.toString().trim().lowercase()) return@launch // typed meanwhile
                if (!more) users.clear()
                users.addAll(page.users)
                total = page.total
                stats.text = "${page.total} ${if (query.isBlank()) "accounts" else "found"} · ${page.banned} banned"
                adapter.notifyDataSetChanged()
                empty.visibility = if (users.isEmpty()) View.VISIBLE else View.GONE
                empty.text = if (query.isBlank()) "No accounts yet." else "Nobody matches \"$query\"."
            } catch (e: AdminService.NeedLogin) {
                askPassword()
            } catch (e: Exception) {
                Toast.makeText(this@AdminActivity, e.message ?: "Couldn't load accounts", Toast.LENGTH_SHORT).show()
            } finally {
                loading = false
            }
        }
    }

    private fun userMenu(u: AdminService.User) {
        val options = ArrayList<Pair<String, () -> Unit>>()
        if (!u.official) {
            options.add("Message" to { openChat(u.identity) })
            options.add("Add as contact" to { addContact(u.identity) })
            options.add((if (u.verified) "Remove verified badge" else "Verify") to { setVerified(u, !u.verified) })
            options.add((if (u.banned) "Unban" else "Ban") to { if (u.banned) setBanned(u, false, "") else confirmBan(u) })
            options.add("Set a new password" to { setPassword(u) })
        options.add("Delete account permanently" to { confirmDelete(u) })
        }
        options.add("Info" to { showInfo(u) })
        AlertDialog.Builder(this)
            .setTitle(u.name.ifBlank { u.identity })
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show()
    }

    private fun showInfo(u: AdminService.User) {
        val id = Identity.parse(u.identity)
        val joined = u.createdAt?.let { java.text.DateFormat.getDateInstance().format(java.util.Date(it * 1000)) } ?: "unknown"
        AlertDialog.Builder(this)
            .setTitle("Info")
            .setMessage(
                "Name: ${u.name.ifBlank { "-" }}\nUsername: ${id?.username ?: u.identity}\nSubdomain: ${id?.subdomain ?: "-"}\n" +
                    "Joined: $joined\nVerified: ${if (u.verified) "yes" else "no"}\nBanned: ${if (u.banned) "yes" else "no"}"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun openChat(identity: String) {
        startActivity(Intent(this, ChatActivity::class.java).apply {
            putExtra("username", me)
            putExtra("otherUsername", identity)
        })
    }

    private fun addContact(identity: String) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { ContactService(CloudflareKvClient()).addContact(me, identity) }
                Toast.makeText(this@AdminActivity, "Added $identity to your contacts", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this@AdminActivity, "Couldn't add - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmBan(u: AdminService.User) {
        val reason = EditText(this).apply { hint = "Reason (they will see this)" }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(reason)
        }
        AlertDialog.Builder(this)
            .setTitle("Ban ${u.identity}?")
            .setMessage("They'll be logged out and won't be able to log in. You can unban them any time.")
            .setView(box)
            .setPositiveButton("Ban") { _, _ -> setBanned(u, true, reason.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setPassword(u: AdminService.User) {
        val input = EditText(this).apply { hint = "New password (6+ characters)"; inputType = InputType.TYPE_CLASS_TEXT }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("New password for ${u.identity}")
            .setMessage("They can log in with this right away. You won't see their old password — nobody can.")
            .setView(box)
            .setPositiveButton("Set password") { _, _ ->
                val pw = input.text.toString().trim()
                if (pw.length < 6) { Toast.makeText(this, "Password must be at least 6 characters", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { AdminService.setPassword(this@AdminActivity, u.identity, pw) }
                        Toast.makeText(this@AdminActivity, "New password set for ${u.identity}", Toast.LENGTH_LONG).show()
                    } catch (e: AdminService.NeedLogin) {
                        askPassword()
                    } catch (e: Exception) {
                        Toast.makeText(this@AdminActivity, e.message ?: "Couldn't set the password", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(u: AdminService.User) {
        val typed = EditText(this).apply { hint = u.identity; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(typed)
        }
        AlertDialog.Builder(this)
            .setTitle("Delete ${u.identity} for good?")
            .setMessage("Their account, profile, chats and files are erased, and they disappear from everyone's contacts. This can't be undone.\n\nType ${u.identity} to confirm.")
            .setView(box)
            .setPositiveButton("Delete") { _, _ ->
                if (typed.text.toString().trim().lowercase() != u.identity) {
                    Toast.makeText(this, "That didn't match, nothing was deleted", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { AdminService.deleteAccount(this@AdminActivity, u.identity) }
                        val i = users.indexOfFirst { it.identity == u.identity }
                        if (i >= 0) { users.removeAt(i); adapter.notifyItemRemoved(i) }
                        total = maxOf(0, total - 1)
                        Toast.makeText(this@AdminActivity, "Deleted ${u.identity}", Toast.LENGTH_SHORT).show()
                    } catch (e: AdminService.NeedLogin) {
                        askPassword()
                    } catch (e: Exception) {
                        Toast.makeText(this@AdminActivity, e.message ?: "Couldn't delete", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setBanned(u: AdminService.User, on: Boolean, reason: String) = change(u, if (on) "Banned" else "Unbanned") {
        AdminService.setBanned(this, u.identity, on, reason)
        u.copy(banned = on)
    }

    private fun setVerified(u: AdminService.User, on: Boolean) = change(u, if (on) "Verified" else "Badge removed") {
        AdminService.setVerified(this, u.identity, on)
        u.copy(verified = on)
    }

    private fun change(u: AdminService.User, done: String, action: () -> AdminService.User) {
        lifecycleScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { action() }
                val i = users.indexOfFirst { it.identity == u.identity }
                if (i >= 0) { users[i] = updated; adapter.notifyItemChanged(i) }
                Toast.makeText(this@AdminActivity, "$done: ${u.identity}", Toast.LENGTH_SHORT).show()
            } catch (e: AdminService.NeedLogin) {
                askPassword()
            } catch (e: Exception) {
                Toast.makeText(this@AdminActivity, e.message ?: "Couldn't change that", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class UsersAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = users.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(
                LayoutInflater.from(parent.context).inflate(R.layout.item_admin_user, parent, false)
            ) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val u = users[position]
            val v = holder.itemView
            v.findViewById<TextView>(R.id.adminName).text = u.name.ifBlank { Identity.parse(u.identity)?.username ?: u.identity }
            v.findViewById<TextView>(R.id.adminIdentity).text = u.identity
            Avatars.load(v.findViewById<ImageView>(R.id.adminAvatar), u.identity)
            val tags = SpannableStringBuilder()
            fun tag(text: String, color: Int) {
                if (tags.isNotEmpty()) tags.append("  ")
                val start = tags.length
                tags.append(text)
                tags.setSpan(ForegroundColorSpan(ContextCompat.getColor(this@AdminActivity, color)), start, tags.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (u.official) tag("OFFICIAL", R.color.wa_header)
            if (u.verified) tag("✓ VERIFIED", R.color.wa_send)
            if (u.banned) tag("BANNED", R.color.wa_danger)
            v.findViewById<TextView>(R.id.adminTags).text = tags
            v.setOnClickListener { userMenu(u) }
        }
    }
}
