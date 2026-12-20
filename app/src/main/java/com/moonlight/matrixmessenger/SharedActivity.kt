package com.moonlight.matrixmessenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// The host's Matrix Shared screen: people, their links and QR codes, and lost-login requests.
class SharedActivity : AppCompatActivity() {

    private lateinit var me: String
    private lateinit var body: LinearLayout
    private val dp by lazy { resources.displayMetrics.density }
    private var token: String?
        get() = getSharedPreferences("shared", MODE_PRIVATE).getString("token:$me", null)
        set(v) = getSharedPreferences("shared", MODE_PRIVATE).edit().putString("token:$me", v).apply()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        me = intent.getStringExtra("username") ?: SessionManager.getSession(this) ?: run { finish(); return }
        if (me.substringBefore("@").contains("+")) {
            Toast.makeText(this, "Matrix Shared members can't host their own Matrix Shared", Toast.LENGTH_LONG).show()
            finish(); return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(ContextCompat.getColor(context, R.color.wa_chat_bg)) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.wa_header))
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            minimumHeight = (56 * dp).toInt()
            addView(TextView(context).apply { text = "👥 Matrix Shared"; setTextColor(Color.WHITE); textSize = 19f; setTypeface(null, Typeface.BOLD) })
        }
        root.addView(bar)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt()) }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        // The Matrix Shared profile logo plays before the host screen appears.
        BootAnim.play(this) { if (token == null) askPassword() else load() }
    }

    private fun field(hint: String, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint
        isSingleLine = true
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
    }
    private fun boxed(v: View) = FrameLayout(this).apply { setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0); addView(v) }
    private fun text(s: String, size: Float = 15f, bold: Boolean = false, color: Int? = null) = TextView(this).apply {
        text = s; textSize = size; if (bold) setTypeface(null, Typeface.BOLD)
        setTextColor(color ?: ContextCompat.getColor(context, R.color.wa_text))
        setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
    }

    private fun askPassword() {
        val pw = field("Your password", secret = true)
        AlertDialog.Builder(this)
            .setTitle("Matrix Shared")
            .setMessage("Type your password to manage Matrix Shared.")
            .setView(boxed(pw))
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val r = withContext(Dispatchers.IO) { SharedLogin.call("POST", "/login", JSONObject().put("host", me).put("password", pw.text.toString())) }
                        token = r.getString("token")
                        if (r.optBoolean("enabled")) load() else turnOn(r.optString("email").takeIf { it.isNotBlank() && it != "null" })
                    } catch (e: Exception) {
                        Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show()
                        askPassword()
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .show()
    }

    private fun turnOn(existingEmail: String?) {
        val email = field("Your email").apply { setText(existingEmail ?: "") }
        AlertDialog.Builder(this)
            .setTitle("📢 Introducing Matrix Shared")
            .setMessage("Make private Matrix accounts for many people (100+): your team, class or family. Each person gets their own link and QR code that logs them straight in.\n\nYour members can email you if they lose their login, so Matrix Shared needs your email.")
            .setView(boxed(email))
            .setCancelable(false)
            .setPositiveButton("Turn on") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { SharedLogin.call("POST", "/enable", JSONObject().put("email", email.text.toString().trim()), token) }
                        load()
                    } catch (e: Exception) {
                        Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show()
                        turnOn(existingEmail)
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .show()
    }

    private fun load() {
        lifecycleScope.launch {
            val data = try {
                withContext(Dispatchers.IO) { SharedLogin.call("GET", "/members", null, token) }
            } catch (e: SharedLogin.SharedError) {
                if (e.code == 401) { token = null; askPassword(); return@launch }
                if (e.code == 404) { turnOn(null); return@launch }
                Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show(); return@launch
            } catch (e: Exception) {
                Toast.makeText(this@SharedActivity, "Couldn't load - check your connection", Toast.LENGTH_LONG).show(); return@launch
            }
            draw(data)
        }
    }

    private fun draw(data: JSONObject) {
        body.removeAllViews()
        val members = data.getJSONArray("members")
        val requests = data.optJSONArray("requests")
        body.addView(text("${members.length()} ${if (members.length() == 1) "person" else "people"}. Each one gets their own private account and a link or QR code to log in.", 14f, color = ContextCompat.getColor(this, R.color.wa_text_secondary)))

        // Lost-login requests from members.
        for (i in 0 until (requests?.length() ?: 0)) {
            val r = requests!!.getJSONObject(i)
            val name = r.getString("name")
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#FFF8E1"))
                setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            }
            card.addView(text("🔑 $name lost their login and asked for a new password (it's emailed to ${r.getString("email")}).", 14f, color = Color.parseColor("#5D4037")))
            val pw = field("New password for $name")
            card.addView(pw)
            card.addView(Button(this).apply {
                text = "Submit"
                setOnClickListener { reset(name, pw.text.toString()) }
            })
            body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        }

        // Add a person.
        body.addView(text("Add a person", 16f, bold = true))
        val newName = field("Name (e.g. sara)")
        val newPw = field("Password for them")
        body.addView(newName)
        body.addView(newPw)
        body.addView(Button(this).apply {
            text = "Add person"
            setOnClickListener { add(newName.text.toString().trim().lowercase(), newPw.text.toString()) }
        })

        body.addView(text("People", 16f, bold = true))
        if (members.length() == 0) body.addView(text("No one yet. Add your first person above.", 14f, color = ContextCompat.getColor(this, R.color.wa_text_secondary)))
        for (i in 0 until members.length()) {
            val m = members.getJSONObject(i)
            val name = m.getString("name")
            val identity = m.getString("identity")
            body.addView(TextView(this).apply {
                text = "$name\n$identity"
                textSize = 15f
                setTextColor(ContextCompat.getColor(context, R.color.wa_text))
                setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener { memberMenu(name, identity) }
            })
        }
    }

    private fun memberMenu(name: String, identity: String) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("Show link & QR code", "New password", "Remove")) { _, which ->
                when (which) {
                    0 -> lifecycleScope.launch {
                        try {
                            val r = withContext(Dispatchers.IO) { SharedLogin.call("POST", "/members/${Uri.encode(name)}/link", null, token) }
                            showLink(name, identity, r.getString("link"), null)
                        } catch (e: Exception) { Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show() }
                    }
                    1 -> {
                        val pw = field("At least 6 characters")
                        AlertDialog.Builder(this).setTitle("New password for $name").setView(boxed(pw))
                            .setPositiveButton("Save") { _, _ -> reset(name, pw.text.toString()) }
                            .setNegativeButton("Cancel", null).show()
                    }
                    else -> AlertDialog.Builder(this).setTitle("Remove $name?")
                        .setMessage("Their account, chats and files are deleted. This can't be undone.")
                        .setPositiveButton("Remove") { _, _ ->
                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) { SharedLogin.call("DELETE", "/members/${Uri.encode(name)}", null, token) }
                                    Toast.makeText(this@SharedActivity, "Removed $name", Toast.LENGTH_SHORT).show()
                                    load()
                                } catch (e: Exception) { Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show() }
                            }
                        }
                        .setNegativeButton("Cancel", null).show()
                }
            }
            .show()
    }

    private fun add(name: String, password: String) {
        lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { SharedLogin.call("POST", "/members", JSONObject().put("name", name).put("password", password), token) }
                load()
                showLink(r.getString("name"), r.getString("identity"), r.getString("link"), password)
            } catch (e: Exception) { Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun reset(name: String, password: String) {
        lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { SharedLogin.call("POST", "/reset", JSONObject().put("name", name).put("password", password), token) }
                val emailed = r.optString("emailed").takeIf { it.isNotBlank() && it != "null" }
                Toast.makeText(this@SharedActivity, if (emailed != null) "New login emailed to $emailed" else "Password changed", Toast.LENGTH_LONG).show()
                load()
            } catch (e: Exception) { Toast.makeText(this@SharedActivity, e.message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun showLink(name: String, identity: String, link: String, password: String?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0) }
        val qr = ImageView(this)
        box.addView(qr, LinearLayout.LayoutParams((220 * dp).toInt(), (220 * dp).toInt()))
        Glide.with(this).load(CloudflareKvClient.SERVER_BASE + "/qr.png?text=" + Uri.encode(link)).into(qr)
        box.addView(text(
            "Scan the QR code or open the link to log straight in as $identity" +
                (if (password != null) ", or log in with Matrix Shared using name $name and password $password" else "") +
                ".\n\n$link\n\nThis link works for 30 days.", 13f
        ))
        AlertDialog.Builder(this)
            .setTitle("$name's Matrix Shared login")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Share…") { _, _ ->
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "Your Matrix Messenger account is ready. Open this link to log in: $link"),
                    "Send $name their login"))
            }
            .setNeutralButton("Copy link") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Matrix Shared link", link))
                Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Done", null)
            .show()
    }
}
