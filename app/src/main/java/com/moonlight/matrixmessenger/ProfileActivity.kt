package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Someone's profile: photo, name, address, about, and quick actions.
class ProfileActivity : AppCompatActivity() {

    private val kv = CloudflareKvClient()
    private lateinit var me: String
    private lateinit var other: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)

        me = intent.getStringExtra("username") ?: SessionManager.getSession(this) ?: run { finish(); return }
        other = intent.getStringExtra("otherUsername") ?: run { finish(); return }
        val fromChat = intent.getBooleanExtra("fromChat", false)

        findViewById<View>(R.id.profileBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.profileName).text = Avatars.displayName(other)
        findViewById<TextView>(R.id.profileIdentity).text = other
        findViewById<TextView>(R.id.profileAbout).text = "Loading…"
        Avatars.load(findViewById<ImageView>(R.id.profilePhoto), other)

        findViewById<View>(R.id.actionMessage).setOnClickListener {
            if (!fromChat) {
                startActivity(Intent(this, ChatActivity::class.java).apply {
                    putExtra("username", me)
                    putExtra("otherUsername", other)
                })
            }
            finish()
        }
        findViewById<View>(R.id.actionVoiceCall).setOnClickListener { call(isVideo = false) }
        findViewById<View>(R.id.actionVideoCall).setOnClickListener { call(isVideo = true) }

        lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { try { ProfileService(kv).get(other) } catch (e: Exception) { null } }
            val verified = withContext(Dispatchers.IO) { try { AuthService(kv).getUserRecord(other)?.verified == true } catch (e: Exception) { false } }
            val name = profile?.name?.ifBlank { null } ?: Identity.parse(other)?.username ?: other
            findViewById<TextView>(R.id.profileName).text = if (verified) "$name ✓" else name
            findViewById<TextView>(R.id.profileAbout).text = profile?.about?.ifBlank { null } ?: "Hey there! I'm using Matrix Messenger."
            profile?.avatar?.let { findViewById<ImageView>(R.id.profilePhoto).setImageBitmap(it) }
        }
    }

    private fun call(isVideo: Boolean) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { CallService(kv).startCall(me, other) }
                startActivity(Intent(this@ProfileActivity, CallActivity::class.java).apply {
                    putExtra("username", me)
                    putExtra("otherUsername", other)
                    putExtra("startAsVideo", isVideo)
                    putExtra("isIncoming", false)
                })
            } catch (e: Exception) {
                Toast.makeText(this@ProfileActivity, "Couldn't start the call - check your connection", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
