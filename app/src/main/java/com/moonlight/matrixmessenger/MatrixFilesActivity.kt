package com.moonlight.matrixmessenger

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MatrixFilesActivity : AppCompatActivity() {
    private lateinit var me: String
    private lateinit var state: TextView
    private lateinit var main: Button
    private lateinit var unpair: Button
    private lateinit var list: LinearLayout
    private val dp by lazy { resources.displayMetrics.density }
    private var poll: Job? = null
    private var paired: Boolean? = null
    private var asking = false
    private var room: Long? = null
    private var toldAboutReset = false

    private val pick = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> if (uris.isNotEmpty()) askWhere(uris) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        me = SessionManager.getSession(this) ?: run {
            startActivity(Intent(this, LoginActivity::class.java)); finish(); return
        }
        val p = (20 * dp).toInt()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(p, p, p, p) }
        body.addView(text("Matrix Files", 24f, true))
        body.addView(text("Send files to your USB drive, wherever it is."))
        state = text("Checking…", 16f).also { body.addView(it) }
        main = Button(this).also { body.addView(it) }
        unpair = Button(this, null, android.R.attr.borderlessButtonStyle).apply { text = "Unpair the drive"; setOnClickListener { askUnpair() } }.also { body.addView(it) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { body.addView(it) }
        setContentView(ScrollView(this).apply { addView(body) })
        draw()
    }

    override fun onResume() {
        super.onResume()
        MatrixFiles.listener = { draw() }
        poll = lifecycleScope.launch { while (true) { check(); delay(3000) } }
    }
    override fun onPause() { super.onPause(); poll?.cancel(); MatrixFiles.listener = null }

    private suspend fun check() {
        if (MatrixFiles.secret(this, me) == null) {
            val at = MatrixFiles.takeOverAt(this, me)
            if (at != null && System.currentTimeMillis() >= at) try {
                if (withContext(Dispatchers.IO) { MatrixFiles.tryTakeOver(this@MatrixFilesActivity, me) }) say("This phone now has Matrix Files. Pair your drive again.")
            } catch (e: CancellationException) { throw e
            } catch (e: MatrixFiles.Refused) { if (e.code == 410) say("The request was stopped. If that wasn't you, change your password.")
            } catch (e: Exception) { /* no connection: next time */ }
            return draw()
        }
        try {
            val before = MatrixFiles.sends.filter { it.stage == MatrixFiles.Stage.WAITING }
            val (s, login) = withContext(Dispatchers.IO) { MatrixFiles.status(this@MatrixFilesActivity, me) to MatrixFiles.waitingLogin(this@MatrixFilesActivity, me) }
            paired = s.paired
            room = s.room
            if (s.paired) MatrixFiles.markSaved(me, s.queued, before)
            draw()
            if (login != null && !asking) askIfYou(login)
            else if (s.resetIn != null && !asking && !toldAboutReset) askAboutReset(s.resetIn)
        } catch (e: CancellationException) { throw e
        } catch (e: MatrixFiles.Refused) {
            if (e.code != 401) return
            MatrixFiles.forget(this, me)
            paired = null
            say("Matrix Files moved to another phone.")
            draw()
        } catch (e: Exception) { if (paired == null) state.text = "Couldn't reach the server. Trying again…" }
    }

    private fun draw() {
        val on = MatrixFiles.secret(this, me) != null
        unpair.visibility = if (on && paired == true) View.VISIBLE else View.GONE
        main.visibility = if (!on || paired == true) View.VISIBLE else View.GONE
        val takeOver = MatrixFiles.takeOverAt(this, me)
        if (!on && takeOver != null) {
            state.text = "⏳ This phone can take over " + android.text.format.DateUtils.getRelativeDateTimeString(this, takeOver, 60_000L, 7 * 86_400_000L, 0) +
                ". Open this screen then to finish.\n\nThe wait is there so someone who stole your password can't do this without you noticing."
            main.visibility = View.GONE
        } else if (!on) {
            state.text = "Turn it on here first. This phone will then be the only one that can approve a drive."
            main.text = "Turn on Matrix Files"
            main.setOnClickListener { askPassword() }
        } else if (paired == true) {
            state.text = "✅ Your drive is paired. Files arrive when it's plugged in, open and online." +
                (room?.let { "\n\nBiggest file that fits now: ${MessageContent.formatSize(it)}" } ?: "")
            main.text = "Send files"
            main.setOnClickListener { pick.launch("*/*") }
        } else if (paired == false) {
            state.text = "No drive yet. On your computer, run the Matrix Files setup, pick your USB drive and log in. Keep this screen open: it will ask if it's you.\n\nGet the setup at ${DOWNLOAD_URL}"
        }
        list.removeAllViews()
        for (s in MatrixFiles.sends.filter { it.account == me }) {
            list.addView(text(s.name, 16f, true))
            list.addView(text(when (s.stage) {
                MatrixFiles.Stage.UPLOADING -> "Uploading… ${s.percent}%" + (if (s.speed > 0) " · ${MessageContent.formatSize(s.speed)}/s" else "") + (if (s.wifi) " · straight to the drive" else "")
                MatrixFiles.Stage.WAITING -> "Uploaded. Waiting for the drive to save it…"
                MatrixFiles.Stage.DONE -> "✅ Uploaded to drive" + if (s.dest.isEmpty()) "" else " (${s.dest})"
                MatrixFiles.Stage.FAILED -> "❌ ${s.error}"
            }, 14f))
        }
    }

    // ---- "is this you?" and the number on the drive's screen ----
    private fun askIfYou(login: MatrixFiles.Login) {
        asking = true
        MatrixFiles.clearLoginNotice(this)
        AlertDialog.Builder(this)
            .setTitle("Someone is logging in to your USB drive")
            .setMessage("Is this you?")
            .setPositiveButton("Yes") { _, _ -> askNumber(login) }
            .setNegativeButton("No") { _, _ -> work("Login refused") { MatrixFiles.deny(this, me, login); null } }
            .setCancelable(false).show()
    }
    private fun askNumber(login: MatrixFiles.Login) {
        AlertDialog.Builder(this)
            .setTitle("Which number is on the drive's screen?")
            .setItems(login.choices.map { it.toString() }.toTypedArray()) { _, i ->
                work("Your drive is paired") { MatrixFiles.approve(this, me, login, login.choices[i]) }
            }
            .setNegativeButton("Cancel login") { _, _ -> work("Login refused") { MatrixFiles.deny(this, me, login); null } }
            .setCancelable(false).show()
    }

    private fun askAboutReset(inMs: Long) {
        toldAboutReset = true
        val hours = (inMs / 3_600_000L + 1).coerceAtMost(24)
        AlertDialog.Builder(this)
            .setTitle("Another phone wants to take over Matrix Files")
            .setMessage("It can do that in about $hours hour${if (hours == 1L) "" else "s"}. Is this you?\n\nIf not, stop it, then change your password.")
            .setPositiveButton("Yes, it's me", null)
            .setNegativeButton("No, stop it") { _, _ -> withPassword("Stop the other phone", "Stop it") { work("Stopped. Now change your password.") { MatrixFiles.stopTakeOver(this, me, it); null } } }
            .show()
    }
    private fun offerTakeOver() {
        AlertDialog.Builder(this).setTitle("Matrix Files is on another phone")
            .setMessage("Lost that phone, or reinstalled the app? This phone can take over after 24 hours. The other phone is told and can stop it. You'll need to pair your drive again.")
            .setPositiveButton("Take over") { _, _ -> withPassword("Take over Matrix Files", "Ask") { work("Asked. Come back in 24 hours.") { MatrixFiles.askTakeOver(this, me, it); null } } }
            .setNegativeButton("Cancel", null).show()
    }
    private fun withPassword(title: String, button: String, then: (String) -> Unit) {
        val pw = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; hint = "Password" }
        AlertDialog.Builder(this).setTitle(title).setMessage("Type the password for $me.").setView(boxed(pw))
            .setPositiveButton(button) { _, _ -> then(pw.text.toString()) }.setNegativeButton("Cancel", null).show()
    }
    private fun say(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun askPassword() = withPassword("Turn on Matrix Files", "Turn on") { pw ->
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { MatrixFiles.turnOn(this@MatrixFilesActivity, me, pw) }
                say("Matrix Files is on")
                check()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { if (e is MatrixFiles.Refused && e.code == 409) offerTakeOver() else say(e.message ?: "Something went wrong") }
        }
    }
    private fun askUnpair() {
        AlertDialog.Builder(this).setTitle("Unpair the drive?").setMessage("It stops getting your files. Files already saved on it stay there.")
            .setPositiveButton("Unpair") { _, _ -> work("Drive unpaired") { MatrixFiles.unpair(this, me); null } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun askWhere(uris: List<Uri>) {
        AlertDialog.Builder(this).setTitle("Where on the drive?")
            .setItems(arrayOf("Add at root", "Put in a folder…")) { _, i -> if (i == 0) send(uris, "") else askFolder(uris) }
            .setNegativeButton("Cancel", null).show()
    }
    private fun askFolder(uris: List<Uri>) {
        val f = EditText(this).apply { hint = "Photos or Work/2026"; isSingleLine = true }
        AlertDialog.Builder(this).setTitle("Folder name").setMessage("It's made on the drive if it isn't there yet.").setView(boxed(f))
            .setPositiveButton("Send") { _, _ -> send(uris, f.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
    }
    private fun send(uris: List<Uri>, dest: String) = uris.forEach { MatrixFiles.send(this, me, it, dest) }

    // Runs [job] in the background; it returns null when it worked, or what went wrong.
    private fun work(done: String, job: () -> String?) {
        lifecycleScope.launch {
            val problem = try { withContext(Dispatchers.IO) { job() } } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "Something went wrong" }
            asking = false
            Toast.makeText(this@MatrixFilesActivity, problem ?: done, Toast.LENGTH_LONG).show()
            check()
        }
    }

    private fun boxed(v: View) = FrameLayout(this).apply { val p = (20 * dp).toInt(); setPadding(p, 0, p, 0); addView(v) }
    private fun text(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; if (bold) setTypeface(null, Typeface.BOLD)
        setTextColor(ContextCompat.getColor(context, R.color.wa_text))
        setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
    }

    companion object { const val DOWNLOAD_URL = "https://moonhpro4.github.io/matrix-messenger/download/" }
}
