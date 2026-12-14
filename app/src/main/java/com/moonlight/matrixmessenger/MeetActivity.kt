package com.moonlight.matrixmessenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// Matrix Meet inside the app: the same meeting page as the web, with camera and mic.
class MeetActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var pendingPermission: PermissionRequest? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val id = intent.getStringExtra("meetId") ?: run { finish(); return }
        val hostKey = intent.getStringExtra("hostKey")
        val me = SessionManager.getSession(this)

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "MatrixAndroid")
        web.webViewClient = object : WebViewClient() {
            // Other links (not the meeting) open in the browser.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith(Meet.WEB_URL)) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (e: Exception) { }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val needed = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) needed += Manifest.permission.RECORD_AUDIO
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) needed += Manifest.permission.CAMERA
                    val missing = needed.filter { ContextCompat.checkSelfPermission(this@MeetActivity, it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) {
                        request.grant(request.resources)
                    } else {
                        pendingPermission = request
                        ActivityCompat.requestPermissions(this@MeetActivity, missing.toTypedArray(), 31)
                    }
                }
            }
        }

        var url = Meet.link(id)
        if (hostKey != null) url += "&key=" + URLEncoder.encode(hostKey, "UTF-8")
        if (me != null) {
            url += "&as=" + URLEncoder.encode(me, "UTF-8") + "&name=" + URLEncoder.encode(Avatars.displayName(me), "UTF-8")
        }
        web.loadUrl(url)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                AlertDialog.Builder(this@MeetActivity)
                    .setTitle("Leave the meeting?")
                    .setPositiveButton("Leave") { _, _ -> web.evaluateJavascript("leaveMeet(true)", null); finish() }
                    .setNegativeButton("Stay", null)
                    .show()
            }
        })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val req = pendingPermission ?: return
        pendingPermission = null
        val granted = req.resources.filter {
            when (it) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }
        if (granted.isEmpty()) req.deny() else req.grant(granted.toTypedArray())
    }

    private inner class Bridge {
        @JavascriptInterface
        fun leftMeeting() = runOnUiThread { finish() }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}

// Making meetings and sharing their links.
object Meet {
    const val WEB_URL = "https://moonhpro4.github.io/matrix-messenger/web/"
    private val LINK_RE = Regex("""https://moonhpro4\.github\.io/matrix-messenger/web/#meet=([a-z]{3}-[a-z]{4}-[a-z]{3})""")

    fun link(id: String) = "$WEB_URL#meet=$id"
    fun idIn(text: String): String? = LINK_RE.find(text)?.groupValues?.get(1)

    data class Room(val id: String, val hostKey: String)

    // Blocking.
    fun create(me: String?): Room {
        val conn = URL(CloudflareKvClient.SERVER_BASE + "/meet/create").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            conn.setRequestProperty("Content-Type", "application/json")
            val title = if (me != null) "${Avatars.displayName(me)}'s meeting" else "Matrix meeting"
            conn.outputStream.use { it.write(JSONObject().put("title", title).put("identity", me ?: "").toString().toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            val j = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
            if (code !in 200..299) throw IllegalStateException(j.optString("error", "Couldn't make a meeting ($code)"))
            return Room(j.getString("id"), j.getString("hostKey"))
        } finally {
            conn.disconnect()
        }
    }

    fun join(context: Context, id: String, hostKey: String? = null) {
        context.startActivity(Intent(context, MeetActivity::class.java).putExtra("meetId", id).putExtra("hostKey", hostKey))
    }

    // Makes a meeting; sends its link to [sendTo] if given; then offers Join / Copy / Share.
    suspend fun start(activity: Activity, me: String, sendTo: String? = null) {
        Toast.makeText(activity, "Making your meeting…", Toast.LENGTH_SHORT).show()
        val room = try {
            withContext(Dispatchers.IO) { create(me) }
        } catch (e: Exception) {
            Toast.makeText(activity, e.message ?: "Couldn't make a meeting - check your connection", Toast.LENGTH_LONG).show()
            return
        }
        val url = link(room.id)
        if (sendTo != null) {
            try {
                withContext(Dispatchers.IO) { MessageService(CloudflareKvClient()).sendMessage(me, sendTo, "📹 Join my Matrix meeting: $url") }
            } catch (e: Exception) { }
            join(activity, room.id, room.hostKey)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("Your meeting is ready")
            .setMessage("Send this link to the people you want to meet with:\n\n$url")
            .setPositiveButton("Join now") { _, _ -> join(activity, room.id, room.hostKey) }
            .setNeutralButton("Copy link") { _, _ ->
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Meeting link", url))
                Toast.makeText(activity, "Link copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Share…") { _, _ ->
                activity.startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "📹 Join my Matrix meeting: $url"),
                    "Send the meeting link"
                ))
            }
            .show()
    }

    // "Join a meeting": paste a link or the code (abc-defg-hij).
    fun askToJoin(activity: Activity) {
        val field = android.widget.EditText(activity).apply { hint = "Meeting link or code" ; isSingleLine = true }
        val box = android.widget.FrameLayout(activity).apply {
            val pad = (20 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(field)
        }
        AlertDialog.Builder(activity)
            .setTitle("Join a meeting")
            .setView(box)
            .setPositiveButton("Join") { _, _ ->
                val t = field.text.toString().trim().lowercase()
                val id = idIn(t) ?: Regex("""^[a-z]{3}-[a-z]{4}-[a-z]{3}$""").find(t)?.value
                if (id == null) Toast.makeText(activity, "That isn't a meeting link or code", Toast.LENGTH_SHORT).show()
                else join(activity, id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("unused")
    fun open(context: Context, uri: Uri) = idIn(uri.toString())?.let { join(context, it) }
}
