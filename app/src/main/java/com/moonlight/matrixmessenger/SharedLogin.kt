package com.moonlight.matrixmessenger

import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Matrix Shared on the phone: members log in (by name, or with their link), and the
// host manages people. Members' usernames are name+host@hostsubdomain.
object SharedLogin {

    // Blocking. Returns the JSON reply, or throws with the server's message.
    fun call(method: String, path: String, body: JSONObject?, token: String? = null): JSONObject {
        val conn = URL(CloudflareKvClient.SERVER_BASE + "/shared" + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (code !in 200..299) throw SharedError(code, json.optString("error", "Server error ($code)"))
            return json
        } finally {
            conn.disconnect()
        }
    }

    class SharedError(val code: Int, message: String) : Exception(message)

    private fun form(activity: AppCompatActivity, vararg hints: Pair<String, Boolean>): Pair<LinearLayout, List<EditText>> {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val fields = hints.map { (hint, secret) ->
            EditText(activity).apply {
                this.hint = hint
                isSingleLine = true
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            }.also { box.addView(it) }
        }
        return box to fields
    }

    fun choose(activity: AppCompatActivity) {
        // The Matrix Shared profile logo plays before the login choices.
        BootAnim.play(activity) { chooseMenu(activity) }
    }
    private fun chooseMenu(activity: AppCompatActivity) {
        AlertDialog.Builder(activity)
            .setTitle("Matrix Shared")
            .setItems(arrayOf("Log in with my name and password", "I have a link from my host", "Lost my login? Email the host")) { _, which ->
                when (which) {
                    0 -> logIn(activity)
                    1 -> pasteLink(activity)
                    else -> lost(activity)
                }
            }
            .show()
    }

    // The host can be name@subdomain, or just their private subdomain.
    private fun resolveHost(text: String): Identity {
        val t = text.trim().lowercase().removePrefix("@")
        if ("@" in t) return Identity.parse(t) ?: throw IllegalArgumentException("Type the host as name@subdomain.")
        val owner = SubdomainService(CloudflareKvClient()).get(t)?.createdBy
            ?: throw IllegalArgumentException("There's no host on $t.")
        return Identity.parse(owner) ?: throw IllegalArgumentException("There's no host on $t.")
    }

    private fun logIn(activity: AppCompatActivity) {
        val (box, f) = form(activity, "Host (name@subdomain, or a private subdomain)" to false, "Your name (from the host)" to false, "Password" to true)
        AlertDialog.Builder(activity)
            .setTitle("Log in with Matrix Shared")
            .setView(box)
            .setPositiveButton("Log in") { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        val identity = withContext(Dispatchers.IO) {
                            val host = resolveHost(f[0].text.toString())
                            val name = f[1].text.toString().trim().lowercase()
                            require(name.isNotEmpty()) { "Type your name." }
                            val r = AuthService().login(name + "+" + host.username, host.subdomain, f[2].text.toString())
                            if (!r.success) throw IllegalArgumentException(r.errorMessage?.takeIf { !it.startsWith("Incorrect") } ?: "That name or password isn't right for this host's Matrix Shared.")
                            r.username!!
                        }
                        LoginActivity.finishLogin(activity, identity, isNewAccount = false)
                    } catch (e: Exception) {
                        Toast.makeText(activity, e.message ?: "Couldn't log in", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pasteLink(activity: AppCompatActivity) {
        val (box, f) = form(activity, "Paste the link from your host" to false)
        AlertDialog.Builder(activity)
            .setTitle("Matrix Shared link")
            .setView(box)
            .setPositiveButton("Log in") { _, _ -> join(activity, f[0].text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun tokenIn(text: String): String? = Regex("""join=([A-Za-z0-9_-]+)""").find(text)?.groupValues?.get(1)

    // Logs in with a member's link (or just its code).
    fun join(activity: AppCompatActivity, linkOrCode: String) {
        val token = tokenIn(linkOrCode) ?: linkOrCode.trim().takeIf { it.matches(Regex("[A-Za-z0-9_-]{16,}")) }
        if (token == null) {
            Toast.makeText(activity, "That isn't a Matrix Shared link", Toast.LENGTH_SHORT).show()
            return
        }
        activity.lifecycleScope.launch {
            try {
                val identity = withContext(Dispatchers.IO) { call("POST", "/join", JSONObject().put("token", token)).let { Session.save(it.getString("session")); it.getString("identity") } }
                Toast.makeText(activity, "Welcome to Matrix Shared!", Toast.LENGTH_SHORT).show()
                LoginActivity.finishLogin(activity, identity, isNewAccount = false)
            } catch (e: Exception) {
                Toast.makeText(activity, e.message ?: "That link didn't work", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun lost(activity: AppCompatActivity) {
        val (box, f) = form(activity, "Host (name@subdomain, or a private subdomain)" to false, "Your name (the one the host gave you)" to false, "Your email" to false)
        AlertDialog.Builder(activity)
            .setTitle("Lost your Matrix Shared login?")
            .setMessage("We'll email your host so they can give you a new password. It's sent to the email you type here.")
            .setView(box)
            .setPositiveButton("Email the host") { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            call("POST", "/recover", JSONObject().put("host", f[0].text.toString()).put("name", f[1].text.toString()).put("email", f[2].text.toString()))
                        }
                        AlertDialog.Builder(activity).setTitle("Sent to your host")
                            .setMessage("Your host got an email. When they give you a new password, it's emailed to ${f[2].text.toString().trim()}.")
                            .setPositiveButton("OK", null).show()
                    } catch (e: Exception) {
                        AlertDialog.Builder(activity).setTitle("Couldn't send it")
                            .setMessage(e.message ?: "Check your connection").setPositiveButton("OK", null).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
