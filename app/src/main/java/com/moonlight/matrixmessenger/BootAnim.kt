package com.moonlight.matrixmessenger

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebView

// Plays a short boot animation (an assets/*.html page) full-screen over an activity, then
// fades it out and runs [done]. Used by Matrix Shared on the phone.
object BootAnim {
    @SuppressLint("SetJavaScriptEnabled")
    fun play(activity: Activity, asset: String = "anim_profile.html", holdMs: Long = 2600, done: () -> Unit = {}) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: run { done(); return }
        val web = try {
            WebView(activity).apply {
                setBackgroundColor(Color.BLACK)
                settings.javaScriptEnabled = true
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                loadUrl("file:///android_asset/$asset")
            }
        } catch (e: Exception) { done(); return }
        root.addView(web, ViewGroup.LayoutParams(-1, -1))
        var finished = false
        web.postDelayed({
            if (finished) return@postDelayed
            finished = true
            web.animate().alpha(0f).setDuration(300).withEndAction {
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
                done()
            }.start()
        }, holdMs)
    }
}
