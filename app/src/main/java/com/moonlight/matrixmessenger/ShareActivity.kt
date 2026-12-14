package com.moonlight.matrixmessenger

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// "Share" from any other app (WhatsApp, Gallery, Files...): pick who to send it to, and it's sent.
class ShareActivity : AppCompatActivity() {

    private lateinit var me: String
    private var contacts: List<String> = emptyList()
    private var shown: List<String> = emptyList()
    private var uris: List<Uri> = emptyList()
    private var text: String? = null
    private val adapter = PeopleAdapter()
    private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val user = SessionManager.getSession(this)
        if (user == null) {
            Toast.makeText(this, "Log in to Matrix Messenger first, then share again", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        me = user
        readShared(intent)
        if (uris.isEmpty() && text.isNullOrBlank()) {
            Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.activity_share)
        findViewById<View>(R.id.shareBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.shareWhat).text = describe()

        val list = findViewById<RecyclerView>(R.id.shareList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        val search = findViewById<EditText>(R.id.shareSearch)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { filter(s.toString()) }
        })
        search.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) { findSomeone(search.text.toString()); true } else false
        }

        lifecycleScope.launch {
            contacts = try { withContext(Dispatchers.IO) { ContactService(CloudflareKvClient()).listContacts(me) } } catch (e: Exception) { emptyList() }
            filter(search.text.toString())
        }
        cleanOldCopies()
    }

    private fun readShared(i: Intent) {
        @Suppress("DEPRECATION")
        uris = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
            else -> emptyList()
        }
        text = i.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
    }

    private fun describe(): String = when {
        uris.size > 1 -> "${uris.size} files"
        uris.size == 1 -> FileService.describe(this, uris[0]).first
        else -> "\"${text!!.take(60)}\""
    }

    private fun filter(q: String) {
        val t = q.trim().lowercase()
        shown = contacts.filter { t.isEmpty() || it.contains(t) || Avatars.displayName(it).lowercase().contains(t) }
        adapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.shareEmpty).apply {
            visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            text = when {
                contacts.isEmpty() -> "No contacts yet. Type someone's name@subdomain above and press Go."
                else -> "Nobody matches. Type their full name@subdomain and press Go."
            }
        }
    }

    // Someone who isn't a contact yet: name@subdomain or a private subdomain.
    private fun findSomeone(query: String) {
        if (query.isBlank()) return
        lifecycleScope.launch {
            val r = try { withContext(Dispatchers.IO) { PeopleFinder(CloudflareKvClient()).resolve(query) } } catch (e: Exception) {
                Toast.makeText(this@ShareActivity, "Couldn't search - check your connection", Toast.LENGTH_SHORT).show(); return@launch
            }
            when (r) {
                is PeopleFinder.Result.Person -> confirm(r.identity)
                is PeopleFinder.Result.PrivateOwners -> if (r.people.size == 1) confirm(r.people[0]) else
                    AlertDialog.Builder(this@ShareActivity).setTitle("Who on ${r.subdomain}?")
                        .setItems(r.people.toTypedArray()) { _, w -> confirm(r.people[w]) }.show()
                is PeopleFinder.Result.PublicSubdomain -> Toast.makeText(this@ShareActivity,
                    "Type their name too, like name@${r.subdomain}", Toast.LENGTH_LONG).show()
                is PeopleFinder.Result.NotFound -> Toast.makeText(this@ShareActivity, r.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirm(to: String) {
        if (sending) return
        AlertDialog.Builder(this)
            .setTitle("Send to ${Avatars.displayName(to)}?")
            .setMessage(describe())
            .setPositiveButton("Send now") { _, _ -> send(to) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun send(to: String) {
        sending = true
        Toast.makeText(this, "Sending to ${Avatars.displayName(to)}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                // Copy each file now: the other app's permission to read it ends when we close.
                val copies = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        try {
                            val (name, _) = FileService.describe(this@ShareActivity, uri)
                            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                            val dir = File(cacheDir, "shared").apply { mkdirs() }
                            val copy = File(dir, System.nanoTime().toString() + "_" + name.replace('/', '_'))
                            contentResolver.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it) } } ?: return@mapNotNull null
                            if (copy.length() > FileService.MAX_FILE_BYTES) { copy.delete(); return@mapNotNull null }
                            Triple(copy, name, mime)
                        } catch (e: Exception) { null }
                    }
                }
                for ((copy, name, mime) in copies) {
                    Outbox.sendFile(applicationContext, me, to, Uri.fromFile(copy), name, mime, copy.length())
                }
                val caption = text
                if (caption != null) withContext(Dispatchers.IO) { MessageService(CloudflareKvClient()).sendMessage(me, to, caption) }
                if (uris.isNotEmpty() && copies.size < uris.size) {
                    Toast.makeText(this@ShareActivity, "Some files couldn't be read (or are over 2 GB)", Toast.LENGTH_LONG).show()
                }
                // Open the chat so they can watch it send.
                startActivity(Intent(this@ShareActivity, ChatActivity::class.java)
                    .putExtra("username", me).putExtra("otherUsername", to)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            } catch (e: Exception) {
                sending = false
                Toast.makeText(this@ShareActivity, "Couldn't send - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun cleanOldCopies() {
        val dayAgo = System.currentTimeMillis() - 24 * 3600 * 1000L
        File(cacheDir, "shared").listFiles()?.filter { it.lastModified() < dayAgo }?.forEach { it.delete() }
    }

    private inner class PeopleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_admin_user, parent, false)) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val who = shown[position]
            val v = holder.itemView
            v.findViewById<TextView>(R.id.adminName).text = Avatars.displayName(who)
            v.findViewById<TextView>(R.id.adminIdentity).text = who
            v.findViewById<TextView>(R.id.adminTags).text = ""
            Avatars.load(v.findViewById<ImageView>(R.id.adminAvatar), who)
            v.setOnClickListener { confirm(who) }
        }
    }
}
