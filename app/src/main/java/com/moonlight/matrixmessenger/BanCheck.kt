package com.moonlight.matrixmessenger

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

// Accounts banned by the Matrix admin can't log in or keep using the app.
object BanCheck {

    // Blocking. Null if not banned (or the check couldn't be made); otherwise the reason, maybe blank.
    fun reason(identity: String): String? {
        val id = Identity.parse(identity) ?: return null
        val value = try { CloudflareKvClient().get("banned:${id.keyPrefix()}") } catch (e: Exception) { null } ?: return null
        return try { JSONObject(value).optString("reason", "") } catch (e: Exception) { "" }
    }

    fun show(activity: AppCompatActivity, reason: String, onOk: () -> Unit = {}) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle("This account has been banned")
            .setMessage(
                (if (reason.isNotBlank()) "Reason: $reason\n\n" else "") +
                    "If you think this is a mistake, contact the official Matrix account from another account."
            )
            .setCancelable(false)
            .setPositiveButton("OK") { _, _ -> onOk() }
            .show()
    }
}
