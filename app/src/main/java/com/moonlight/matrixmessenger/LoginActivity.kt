package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Start screen and login.
 *
 *  1. Start: "Log in with subdomain", "I'm new", or an email link.
 *  2. Type your subdomain (any subdomain, including ones people made themselves).
 *  3. Type your username and password.
 *
 * After logging in, settings and (if needed) your save file are restored,
 * and anyone without a profile yet goes through the welcome screens.
 */
class LoginActivity : AppCompatActivity() {

    private val kv = CloudflareKvClient()
    private val authService = AuthService(kv)
    private val subdomainService = SubdomainService(kv)

    private lateinit var flipper: ViewFlipper
    private var chosenSubdomain = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val savedSession = SessionManager.getSession(this)
        if (savedSession != null) {
            startActivity(Intent(this, HomeActivity::class.java).putExtra("username", savedSession))
            finish()
            return
        }

        setContentView(R.layout.activity_login)
        flipper = findViewById(R.id.flipper)

        // Silently provision the official account the first time any
        // device runs the app, so it's always there to log into/message.
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { authService.ensureOfficialAccountExists() }
            } catch (e: Exception) { /* not worth bothering the person about */ }
        }

        findViewById<View>(R.id.logo).apply {
            scaleX = 0.6f; scaleY = 0.6f; alpha = 0f
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(600)
                .setInterpolator(android.view.animation.OvershootInterpolator()).start()
        }

        findViewById<Button>(R.id.loginWithSubdomainButton).setOnClickListener { goTo(1) }
        findViewById<View>(R.id.goToSignUpText).setOnClickListener {
            startActivity(Intent(this, SignUpActivity::class.java))
        }
        findViewById<View>(R.id.emailLoginLink).setOnClickListener { showEmailLoginDialog() }
        findViewById<View>(R.id.emailLoginLink2).setOnClickListener { showEmailLoginDialog() }
        findViewById<View>(R.id.backFromSubdomain).setOnClickListener { goTo(0) }
        findViewById<View>(R.id.backFromCredentials).setOnClickListener { goTo(1) }

        setUpSubdomainStep()
        setUpCredentialsStep()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (flipper.displayedChild > 0) goTo(flipper.displayedChild - 1) else finish()
            }
        })
    }

    private fun goTo(page: Int) {
        if (page == flipper.displayedChild) return
        if (page > flipper.displayedChild) {
            flipper.setInAnimation(this, R.anim.slide_in_right)
            flipper.setOutAnimation(this, R.anim.slide_out_left)
        } else {
            flipper.setInAnimation(this, R.anim.slide_in_left)
            flipper.setOutAnimation(this, R.anim.slide_out_right)
        }
        flipper.displayedChild = page
    }

    // ---------------- step 2: subdomain ----------------

    private fun setUpSubdomainStep() {
        val input = findViewById<EditText>(R.id.subdomainInput)
        val chips = findViewById<LinearLayout>(R.id.presetChips)
        val presets = listOf(SubdomainService.OFFICIAL_SUBDOMAIN) + SubdomainService.PRESET_SUBDOMAINS
        val pad = (12 * resources.displayMetrics.density).toInt()
        for (p in presets) {
            chips.addView(TextView(this).apply {
                text = p
                setPadding(pad, pad / 2, pad, pad / 2)
                setBackgroundResource(R.drawable.bg_input_pill)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(this@LoginActivity, R.color.wa_chip))
                setTextColor(androidx.core.content.ContextCompat.getColor(this@LoginActivity, R.color.wa_text))
                setOnClickListener { input.setText(p); input.setSelection(p.length) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = pad / 2 })
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT || actionId == EditorInfo.IME_ACTION_DONE) {
                checkSubdomain(); true
            } else false
        }
        findViewById<Button>(R.id.subdomainNextButton).setOnClickListener { checkSubdomain() }
    }

    private fun checkSubdomain() {
        val input = findViewById<EditText>(R.id.subdomainInput)
        val status = findViewById<TextView>(R.id.subdomainStatus)
        val next = findViewById<Button>(R.id.subdomainNextButton)
        val name = input.text.toString().trim().lowercase().removePrefix("@")
        if (name.isBlank()) {
            status.text = "Type your subdomain first."
            return
        }
        status.text = ""
        next.isEnabled = false
        lifecycleScope.launch {
            val known = name == SubdomainService.OFFICIAL_SUBDOMAIN ||
                name in SubdomainService.PRESET_SUBDOMAINS ||
                try { withContext(Dispatchers.IO) { subdomainService.exists(name) } } catch (e: Exception) {
                    status.text = "Couldn't reach the server. Check your connection."
                    next.isEnabled = true
                    return@launch
                }
            next.isEnabled = true
            if (!known) {
                status.text = "There's no subdomain called \"$name\". Check the spelling."
                return@launch
            }
            chosenSubdomain = name
            findViewById<TextView>(R.id.subdomainSuffix).text = "@$name"
            findViewById<TextView>(R.id.credentialsTitle).text = "Log in to $name"
            findViewById<TextView>(R.id.statusText).text = ""
            goTo(2)
            findViewById<EditText>(R.id.usernameInput).requestFocus()
        }
    }

    // ---------------- step 3: username + password ----------------

    private fun setUpCredentialsStep() {
        val password = findViewById<EditText>(R.id.passwordInput)
        password.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { logIn(); true } else false
        }
        findViewById<Button>(R.id.loginButton).setOnClickListener { logIn() }
    }

    private fun logIn() {
        val username = findViewById<EditText>(R.id.usernameInput).text.toString().trim().substringBefore("@")
        val password = findViewById<EditText>(R.id.passwordInput).text.toString()
        val status = findViewById<TextView>(R.id.statusText)
        val button = findViewById<Button>(R.id.loginButton)
        if (username.isEmpty()) {
            status.text = "Enter your username."
            return
        }
        status.text = ""
        button.isEnabled = false
        button.text = "Logging in…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { authService.login(username, chosenSubdomain, password) }
                if (result.success) {
                    finishLogin(this@LoginActivity, result.username!!, isNewAccount = false)
                    finish()
                } else {
                    status.text = result.errorMessage
                }
            } catch (e: Exception) {
                status.text = "Something went wrong: ${e.message}"
            } finally {
                button.isEnabled = true
                button.text = "Log in"
            }
        }
    }

    private fun showEmailLoginDialog() {
        val input = EditText(this).apply { hint = "your email" }
        AlertDialog.Builder(this)
            .setTitle("Get a login link")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val email = input.text.toString().trim()
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) { authService.requestMagicLink(email) }
                    val msg = if (result.success) "If that email has an account, a login link was sent to it."
                        else result.errorMessage
                    Toast.makeText(this@LoginActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        /**
         * Shared by login and sign-up: remembers the session, restores settings
         * and the save file, then opens the welcome screens (new or no profile
         * yet) or the chat list.
         */
        suspend fun finishLogin(activity: AppCompatActivity, identity: String, isNewAccount: Boolean) {
            SessionManager.saveSession(activity, identity)
            val note = if (isNewAccount) null else AccountSync.restoreOnLogin(activity, identity)
            val hasProfile = !isNewAccount && try {
                withContext(Dispatchers.IO) { ProfileService(CloudflareKvClient()).get(identity) } != null
            } catch (e: Exception) { true } // offline: don't force the setup screens
            val next = if (hasProfile) HomeActivity::class.java else WelcomeActivity::class.java
            activity.startActivity(Intent(activity, next).apply {
                putExtra("username", identity)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            })
            if (note != null) Toast.makeText(activity.applicationContext, note, Toast.LENGTH_LONG).show()
        }
    }
}
