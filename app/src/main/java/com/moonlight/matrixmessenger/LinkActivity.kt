package com.moonlight.matrixmessenger

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

// Matrix links opened on the phone: Matrix Shared logins (#join=…) and meetings (#meet=…).
class LinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent?.dataString ?: ""
        val meetId = Meet.idIn(url)
        when {
            meetId != null -> { Meet.join(this, meetId); finish() }
            SharedLogin.tokenIn(url) != null -> SharedLogin.join(this, url) // logs in, then opens the app
            else -> {
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
        }
    }
}
