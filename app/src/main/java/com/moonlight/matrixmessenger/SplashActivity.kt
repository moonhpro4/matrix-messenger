package com.moonlight.matrixmessenger

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity

// The boot animation (assets/boot.html) plays once when the app is opened from its icon,
// then it hands off to the normal start screen (Home if signed in, otherwise Login).
class SplashActivity : AppCompatActivity() {

    // How long the animation shows before the app opens. The logo locks in at ~2.3s.
    private val SPLASH_MS = 2800L
    private var routed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // The animation is a small self-contained web page, so it needs no internet.
        val web = try {
            WebView(this).apply {
                setBackgroundColor(Color.BLACK)
                settings.javaScriptEnabled = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                loadUrl("file:///android_asset/boot.html")
            }
        } catch (e: Exception) {
            // Some devices have no WebView: skip straight to the app.
            null
        }
        if (web != null) {
            root.addView(web, FrameLayout.LayoutParams(-1, -1))
            setContentView(root)
            Handler(Looper.getMainLooper()).postDelayed({ goOn(root) }, SPLASH_MS)
        } else {
            goOn(null)
            return
        }
    }

    private fun goOn(root: View?) {
        if (routed) return
        routed = true
        val next = SessionManager.getSession(this)?.let {
            Intent(this, HomeActivity::class.java).putExtra("username", it)
        } ?: Intent(this, LoginActivity::class.java)

        if (root == null) {
            startActivity(next)
            finish()
            return
        }
        // A quick fade so the logo melts into the app instead of cutting.
        root.animate().alpha(0f).setDuration(260).withEndAction {
            startActivity(next)
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            finish()
        }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Don't let a back-press drop out of the boot screen into nothing.
    }
}
