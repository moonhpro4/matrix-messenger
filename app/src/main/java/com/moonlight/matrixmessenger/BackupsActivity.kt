package com.moonlight.matrixmessenger

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupsActivity : AppCompatActivity() {

    private val kv = CloudflareKvClient()
    private val contactService = ContactService(kv)
    private val messageService = MessageService(kv)
    private val backupService = BackupService(kv, contactService, messageService)

    private lateinit var currentUsername: String
    private lateinit var statusText: TextView

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) writeBackupToUri(uri)
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) readBackupFromUri(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_backups)

        currentUsername = intent.getStringExtra("username") ?: SessionManager.getSession(this) ?: "unknown"
        statusText = findViewById(R.id.statusText)

        findViewById<Button>(R.id.downloadBackupButton).setOnClickListener {
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            createDocumentLauncher.launch("matrix-backup-${currentUsername.replace("@", "-at-")}-$date.mxb")
        }
        findViewById<Button>(R.id.loadBackupButton).setOnClickListener {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.cloudSaveButton).setOnClickListener { saveToCloud() }
        findViewById<Button>(R.id.cloudRestoreButton).setOnClickListener { restoreFromCloud() }
    }

    private fun writeBackupToUri(uri: Uri) {
        statusText.text = "Compressing your backup…"
        lifecycleScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    backupService.exportFile(currentUsername).also { data ->
                        contentResolver.openOutputStream(uri)?.use { it.write(data) }
                    }
                }
                statusText.text = "Backup saved (${MessageContent.formatSize(bytes.size.toLong())})."
            } catch (e: Exception) {
                statusText.text = "Failed to save backup: ${e.message}"
            }
        }
    }

    private fun readBackupFromUri(uri: Uri) {
        statusText.text = "Loading backup…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    backupService.loadBackup(currentUsername, backupService.decompress(bytes))
                }
                statusText.text = if (result.success) result.username else result.errorMessage
            } catch (e: Exception) {
                statusText.text = "Failed to load backup: ${e.message}"
            }
        }
    }

    private fun saveToCloud() {
        statusText.text = "Saving to the Matrix server…"
        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { backupService.saveToCloud(currentUsername) }
                statusText.text = when (saved) {
                    BackupService.Saved.FULL -> "Saved. Logging in on a new phone will bring everything back."
                    BackupService.Saved.CONTACTS_ONLY -> "The server is full, so only your contacts were saved. Export a backup file to keep your messages too."
                }
            } catch (e: Exception) {
                statusText.text = "Couldn't save to the server: ${e.message}"
            }
        }
    }

    private fun restoreFromCloud() {
        statusText.text = "Restoring…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { backupService.restoreFromCloud(currentUsername) }
                statusText.text = if (result.success) result.username else result.errorMessage
            } catch (e: Exception) {
                statusText.text = "Couldn't restore: ${e.message}"
            }
        }
    }
}
