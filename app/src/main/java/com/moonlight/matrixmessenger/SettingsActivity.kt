package com.moonlight.matrixmessenger

import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.media.MediaPlayer
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    // ---- Call sounds theme: Normal, Toy mode, or your own sounds ----
    private var pickingSound = "calling"
    private var preview: MediaPlayer? = null
    private val pickSound = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { customCallSounds(); return@registerForActivityResult }
        val name = FileService.describe(this, uri).first
        if (CallSounds.saveCustom(this, pickingSound, uri, name)) {
            CallSounds.setTheme(this, CallSounds.Theme.CUSTOM)
            showCallSoundsLabel()
        } else {
            Toast.makeText(this, "Couldn't use that file (max 25 MB)", Toast.LENGTH_SHORT).show()
        }
        customCallSounds()
    }

    private fun showCallSoundsLabel() {
        findViewById<TextView>(R.id.callSoundsRow).text = "Call sounds theme: ${CallSounds.theme(this).label}"
    }

    private fun stopPreview() { preview?.release(); preview = null }

    private fun playPreview(p: MediaPlayer?) {
        stopPreview()
        preview = p?.apply { setOnCompletionListener { stopPreview() }; start() }
    }

    private fun chooseCallSounds() {
        val themes = CallSounds.Theme.values()
        AlertDialog.Builder(this)
            .setTitle("Call sounds theme")
            .setSingleChoiceItems(
                arrayOf(
                    "Normal\nThe usual calling sound and your chosen ringtone",
                    "Toy mode\nPlayful calling sound and ringtone",
                    "Custom\nPick your own calling sound and ringtone"
                ),
                themes.indexOf(CallSounds.theme(this))
            ) { dialog, which ->
                dialog.dismiss()
                if (themes[which] == CallSounds.Theme.CUSTOM) {
                    customCallSounds()
                } else {
                    CallSounds.setTheme(this, themes[which])
                    showCallSoundsLabel()
                    playPreview(if (themes[which] == CallSounds.Theme.TOY) MediaPlayer.create(this, R.raw.toy_ringtone) else null)
                    Toast.makeText(this, "Call sounds: ${themes[which].label}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close") { _, _ -> stopPreview() }
            .show()
    }

    private fun customCallSounds() {
        val calling = CallSounds.customName(this, "calling")
        val ringtone = CallSounds.customName(this, "ringtone")
        if (calling != null || ringtone != null) {
            CallSounds.setTheme(this, CallSounds.Theme.CUSTOM)
            showCallSoundsLabel()
        }
        AlertDialog.Builder(this)
            .setTitle("Custom call sounds")
            .setMessage(
                "Calling sound (while you call someone):\n${calling ?: "not set, the usual one plays"}\n\n" +
                    "Ringtone (when someone calls you):\n${ringtone ?: "not set, your Ringtones choice plays"}"
            )
            .setPositiveButton("Ringtone…") { _, _ -> pickingSound = "ringtone"; pickSound.launch(arrayOf("audio/*")) }
            .setNeutralButton("Calling sound…") { _, _ -> pickingSound = "calling"; pickSound.launch(arrayOf("audio/*")) }
            .setNegativeButton("Done") { _, _ -> stopPreview() }
            .show()
    }

    override fun onDestroy() {
        stopPreview()
        super.onDestroy()
    }

    companion object {
        // Update this if the repo is ever renamed/moved.
        const val GITHUB_ISSUES_URL = "https://github.com/moonhpro4/matrix-messenger/issues/new"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val username = intent.getStringExtra("username") ?: "unknown"

        val identity = Identity.parse(username)
        findViewById<TextView>(R.id.identityText).text = if (identity != null) {
            "Username: ${identity.username}   ·   Subdomain: ${identity.subdomain}"
        } else {
            username
        }

        // "More stuff" is this same screen showing its other group of options.
        if (intent.getBooleanExtra("more", false)) {
            findViewById<TextView>(R.id.settingsTitle).text = "More stuff"
            findViewById<android.view.View>(R.id.mainRows).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.moreRows).visibility = android.view.View.VISIBLE
        }
        val who = username ?: SessionManager.getSession(this) ?: ""
        findViewById<TextView>(R.id.moreRow).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java).putExtra("username", who).putExtra("more", true))
        }
        findViewById<TextView>(R.id.editProfileRow).setOnClickListener {
            startActivity(Intent(this, WelcomeActivity::class.java).putExtra("username", who).putExtra("editOnly", true))
        }
        findViewById<TextView>(R.id.meetRow).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Matrix Meet")
                .setItems(arrayOf("New meeting", "Join a meeting")) { _, which ->
                    if (which == 0) lifecycleScope.launch { Meet.start(this@SettingsActivity, who) } else Meet.askToJoin(this)
                }
                .show()
        }

        findViewById<TextView>(R.id.accountRow).setOnClickListener {
            startActivity(Intent(this, AccountSettingsActivity::class.java).apply {
                putExtra("username", username)
            })
        }

        findViewById<TextView>(R.id.languageRow).setOnClickListener {
            startActivity(Intent(this, LanguageActivity::class.java))
        }

        findViewById<TextView>(R.id.themeRow).setOnClickListener {
            showThemePicker()
        }

        findViewById<TextView>(R.id.backupsRow).setOnClickListener {
            startActivity(Intent(this, BackupsActivity::class.java).apply {
                putExtra("username", username)
            })
        }

        findViewById<TextView>(R.id.ringtonesRow).setOnClickListener {
            startActivity(Intent(this, RingtoneSettingsActivity::class.java).apply {
                putExtra("username", username)
            })
        }

        findViewById<TextView>(R.id.callSoundsRow).setOnClickListener { chooseCallSounds() }
        findViewById<TextView>(R.id.updatesRow).apply {
            text = "Check for updates (version ${BuildConfig.VERSION_NAME})"
            setOnClickListener { Updater.check(this@SettingsActivity, manual = true) }
        }
        findViewById<TextView>(R.id.sharedRow).setOnClickListener {
            startActivity(Intent(this, SharedActivity::class.java).putExtra("username", username))
        }
        findViewById<TextView>(R.id.hideBackgroundRow).setOnClickListener {
            Toast.makeText(this, "Turn this off to hide it. Messages and calls still arrive.", Toast.LENGTH_LONG).show()
            try { startActivity(NotificationChannels.hideServiceIntent(this)) } catch (e: Exception) { }
        }
        showCallSoundsLabel()

        findViewById<TextView>(R.id.reportMatrixRow).setOnClickListener {
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_ISSUES_URL))
            startActivity(browserIntent)
        }

        findViewById<TextView>(R.id.contactSupportRow).setOnClickListener {
            startActivity(Intent(this, ContactSupportActivity::class.java))
        }
    }

    private fun showThemePicker() {
        val options = arrayOf("Auto (match device)", "Light", "Dark")
        val modes = arrayOf(ThemeMode.AUTO, ThemeMode.LIGHT, ThemeMode.DARK)
        val current = ThemeManager.getThemeMode(this)
        val currentIndex = modes.indexOf(current).coerceAtLeast(0)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Theme")
            .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                ThemeManager.saveThemeMode(this, modes[which])
                dialog.dismiss()
                recreate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
