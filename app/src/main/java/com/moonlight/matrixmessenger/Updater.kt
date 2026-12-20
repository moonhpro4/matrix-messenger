package com.moonlight.matrixmessenger

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// "New update available": downloads the newest APK and hands it to Android to install over
// this one. Installing over keeps everything (login, chats, settings); nothing is reinstalled.
object Updater {
    private const val VERSION_URL = "https://raw.githubusercontent.com/moonhpro4/matrix-messenger/android/version.json"
    private const val PREFS = "updates"

    data class Update(val code: Int, val name: String, val notes: String, val apk: String)

    private fun fetch(): Update? = try {
        val conn = URL("$VERSION_URL?t=${System.currentTimeMillis() / 60000}").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val j = try { JSONObject(conn.inputStream.bufferedReader().readText()) } finally { conn.disconnect() }
        Update(j.getInt("versionCode"), j.optString("versionName"), j.optString("notes"), j.getString("apk"))
    } catch (e: Exception) { null }

    // On app start: asks at most once a day per version (unless [manual]).
    fun check(activity: AppCompatActivity, manual: Boolean = false) {
        activity.lifecycleScope.launch {
            val u = withContext(Dispatchers.IO) { fetch() }
            if (activity.isFinishing) return@launch
            if (u == null) {
                if (manual) Toast.makeText(activity, "Couldn't check for updates - try again later", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (u.code <= BuildConfig.VERSION_CODE) {
                if (manual) Toast.makeText(activity, "You have the latest version (${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val laterUntil = prefs.getLong("later:${u.code}", 0)
            if (!manual && System.currentTimeMillis() < laterUntil) return@launch
            AlertDialog.Builder(activity)
                .setTitle("New update available")
                .setMessage("Version ${u.name} is ready.${if (u.notes.isNotBlank()) "\n\nWhat's new: ${u.notes}" else ""}\n\nUpdating keeps your account, chats and settings.")
                .setPositiveButton("Download") { _, _ -> download(activity, u) }
                .setNegativeButton("Later") { _, _ ->
                    prefs.edit().putLong("later:${u.code}", System.currentTimeMillis() + 24 * 3600 * 1000L).apply()
                }
                .show()
        }
    }

    private fun download(activity: AppCompatActivity, u: Update) {
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(activity).apply { text = "Starting…" }
        val box = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (20 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(bar)
            addView(label)
        }
        var cancelled = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Downloading update")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancelled = true }
            .show()
        activity.lifecycleScope.launch {
            val file = File(activity.cacheDir, "updates/matrix-messenger-${u.code}.apk")
            val ok = withContext(Dispatchers.IO) {
                try {
                    file.parentFile?.mkdirs()
                    file.parentFile?.listFiles()?.filter { it != file }?.forEach { it.delete() }
                    val conn = URL(u.apk).openConnection() as HttpURLConnection
                    conn.connectTimeout = 20000
                    conn.readTimeout = 30000
                    val total = conn.contentLengthLong
                    var got = 0L
                    var lastShown = 0L
                    conn.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (!cancelled) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                if (System.currentTimeMillis() - lastShown > 200) {
                                    lastShown = System.currentTimeMillis()
                                    val pct = if (total > 0) (got * 100 / total).toInt() else 0
                                    withContext(Dispatchers.Main) {
                                        bar.progress = pct
                                        label.text = "${MessageContent.formatSize(got)}${if (total > 0) " of " + MessageContent.formatSize(total) else ""}"
                                    }
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    !cancelled && (total <= 0 || got == total)
                } catch (e: Exception) { false }
            }
            dialog.dismiss()
            if (cancelled) { file.delete(); return@launch }
            if (!ok) {
                file.delete()
                Toast.makeText(activity, "The download didn't finish - check your connection and try again", Toast.LENGTH_LONG).show()
                return@launch
            }
            install(activity, file)
        }
    }

    // Android shows its own "Install" button: installing over this app keeps all its data.
    fun install(activity: Activity, file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            pending = file
            AlertDialog.Builder(activity)
                .setTitle("One more step")
                .setMessage("Allow Matrix Messenger to install updates. Turn on \"Allow from this source\", then come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        pending = null
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", file)
        activity.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // Back from the "install unknown apps" setting: carry on with the downloaded update.
    private var pending: File? = null
    fun resume(activity: Activity) {
        val f = pending ?: return
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) return
        if (f.exists()) install(activity, f) else pending = null
    }
}
