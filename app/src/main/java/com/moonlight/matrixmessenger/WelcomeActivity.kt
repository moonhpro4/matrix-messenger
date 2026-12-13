package com.moonlight.matrixmessenger

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First thing new people see: an animated "Welcome to Matrix Messenger,
 * let's help you set up your account", then a page to add a profile picture
 * and a name. Also used later from the menu to edit your profile
 * ("editOnly"), which skips the welcome page.
 */
class WelcomeActivity : AppCompatActivity() {

    private val profiles = ProfileService(CloudflareKvClient())
    private lateinit var identity: String
    private var editOnly = false
    private var pickedAvatar: Bitmap? = null
    private var existingAvatar: Bitmap? = null

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try { ProfileService.loadAvatarFromUri(this@WelcomeActivity, uri) } catch (e: Exception) { null }
            }
            if (bmp == null) {
                findViewById<TextView>(R.id.profileStatus).text = "Couldn't open that picture."
            } else {
                pickedAvatar = bmp
                findViewById<ImageView>(R.id.avatarPreview).setImageBitmap(bmp)
                pop(findViewById(R.id.avatarPicker))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_MatrixMessenger_Welcome)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_welcome)

        identity = intent.getStringExtra("username") ?: SessionManager.getSession(this) ?: run { finish(); return }
        editOnly = intent.getBooleanExtra("editOnly", false)

        findViewById<Button>(R.id.welcomeNext).setOnClickListener { showProfilePage() }
        findViewById<View>(R.id.avatarPicker).setOnClickListener { pickImage.launch("image/*") }
        findViewById<Button>(R.id.profileDone).setOnClickListener { saveProfile() }
        findViewById<View>(R.id.profileSkip).setOnClickListener { goHome() }

        loadExistingProfile()

        if (editOnly) {
            findViewById<View>(R.id.welcomePage).visibility = View.GONE
            findViewById<View>(R.id.profilePage).visibility = View.VISIBLE
            findViewById<TextView>(R.id.profileSkip).text = "Cancel"
        }
    }

    private fun loadExistingProfile() {
        val nameInput = findViewById<EditText>(R.id.displayNameInput)
        nameInput.setText(Identity.parse(identity)?.username ?: "")
        lifecycleScope.launch {
            val p = withContext(Dispatchers.IO) { try { profiles.get(identity) } catch (e: Exception) { null } }
            if (p != null) {
                if (p.name.isNotBlank()) nameInput.setText(p.name)
                existingAvatar = p.avatar
                if (pickedAvatar == null && p.avatar != null) {
                    findViewById<ImageView>(R.id.avatarPreview).setImageBitmap(p.avatar)
                }
            }
        }
    }

    // ---------------- animation ----------------

    private fun pop(v: View) {
        AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(v, View.SCALE_X, 0.85f, 1.08f, 1f),
                ObjectAnimator.ofFloat(v, View.SCALE_Y, 0.85f, 1.08f, 1f)
            )
            duration = 350
            start()
        }
    }

    private fun showProfilePage() {
        val welcome = findViewById<View>(R.id.welcomePage)
        val profile = findViewById<View>(R.id.profilePage)
        val d = resources.displayMetrics.density
        welcome.animate().alpha(0f).translationY(-60 * d).setDuration(350).withEndAction {
            welcome.visibility = View.GONE
        }.start()
        profile.visibility = View.VISIBLE
        profile.alpha = 0f
        profile.translationY = 80 * d
        profile.animate().alpha(1f).translationY(0f).setDuration(450).setStartDelay(200)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    // ---------------- save ----------------

    private fun saveProfile() {
        val name = findViewById<EditText>(R.id.displayNameInput).text.toString().trim()
        val status = findViewById<TextView>(R.id.profileStatus)
        val done = findViewById<Button>(R.id.profileDone)
        if (name.isBlank()) {
            status.text = "Please type your name."
            return
        }
        done.isEnabled = false
        done.text = "Saving…"
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { profiles.save(identity, name, pickedAvatar ?: existingAvatar) }
                goHome()
            } catch (e: Exception) {
                status.text = "Couldn't save — check your connection."
                done.isEnabled = true
                done.text = "Done"
            }
        }
    }

    private fun goHome() {
        if (editOnly) {
            finish()
            return
        }
        startActivity(Intent(this, HomeActivity::class.java).apply {
            putExtra("username", identity)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }
}
