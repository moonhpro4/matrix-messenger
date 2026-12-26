package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AccountSettingsActivity : AppCompatActivity() {

    private val authService = AuthService()
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var currentUsername: String
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_account_settings)
        for (id in intArrayOf(R.id.usernameChangePasswordInput, R.id.oldPasswordInput, R.id.newPasswordInput, R.id.deletePasswordInput))
            PasswordEye.attach(findViewById(id))

        currentUsername = intent.getStringExtra("username") ?: "unknown"
        statusText = findViewById(R.id.statusText)

        setUpChangeUsername()
        setUpChangePassword()
        setUpPasskey()
        setUpLogOut()
        setUpDeleteAccount()
    }

    private fun setUpChangeUsername() {
        val newUsernameInput = findViewById<EditText>(R.id.newUsernameInput)
        val passwordInput = findViewById<EditText>(R.id.usernameChangePasswordInput)

        findViewById<Button>(R.id.changeUsernameButton).setOnClickListener {
            val newUsername = newUsernameInput.text.toString().trim()
            val password = passwordInput.text.toString()

            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    authService.changeUsername(currentUsername, newUsername, password)
                }
                if (result.success) {
                    currentUsername = result.username ?: currentUsername
                    SessionManager.saveSession(this@AccountSettingsActivity, currentUsername)
                    Toast.makeText(this@AccountSettingsActivity, "Username changed to $currentUsername", Toast.LENGTH_LONG).show()
                    startActivity(Intent(this@AccountSettingsActivity, HomeActivity::class.java).apply {
                        putExtra("username", currentUsername)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    })
                    finish()
                } else {
                    statusText.text = result.errorMessage
                }
            }
        }
    }

    private fun setUpChangePassword() {
        val oldPasswordInput = findViewById<EditText>(R.id.oldPasswordInput)
        val newPasswordInput = findViewById<EditText>(R.id.newPasswordInput)

        findViewById<Button>(R.id.changePasswordButton).setOnClickListener {
            val oldPassword = oldPasswordInput.text.toString()
            val newPassword = newPasswordInput.text.toString()

            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    authService.changePassword(currentUsername, oldPassword, newPassword)
                }
                statusText.text = if (result.success) "Password changed successfully" else result.errorMessage
            }
        }
    }

    private fun setUpPasskey() {
        findViewById<Button>(R.id.addPasskeyButton).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Passkeys are coming soon")
                .setMessage("You'll be able to log in with your fingerprint or face instead of a password. For now, keep using your password.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun setUpLogOut() {
        findViewById<Button>(R.id.logOutButton).setOnClickListener {
            SessionManager.logOut(this)
        }
    }

    private fun setUpDeleteAccount() {
        val deletePasswordInput = findViewById<EditText>(R.id.deletePasswordInput)

        val deleteButton = findViewById<Button>(R.id.deleteAccountButton)
        deleteButton.setOnClickListener {
            val password = deletePasswordInput.text.toString()
            if (password.isEmpty()) {
                deletePasswordInput.error = "Type your password first"
                deletePasswordInput.requestFocus()
                return@setOnClickListener
            }

            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Delete account?")
                .setMessage("This permanently deletes your account, profile, chats and files, for you and the people you talked to. This cannot be undone.")
                .setPositiveButton("Delete") { _, _ ->
                    deleteButton.isEnabled = false
                    deleteButton.text = "Deleting…"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            authService.deleteAccount(currentUsername, password)
                        }
                        if (result.success) {
                            Toast.makeText(this@AccountSettingsActivity, "Your account was deleted", Toast.LENGTH_LONG).show()
                            SessionManager.logOut(this@AccountSettingsActivity)
                        } else {
                            deleteButton.isEnabled = true
                            deleteButton.text = "Delete Account"
                            statusText.text = result.errorMessage
                            Toast.makeText(this@AccountSettingsActivity, result.errorMessage, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
