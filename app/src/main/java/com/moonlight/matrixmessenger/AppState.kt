package com.moonlight.matrixmessenger

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle

// Whether the app is on screen, and which chat is open (no notifications for that one).
object AppState : Application.ActivityLifecycleCallbacks {
    @Volatile private var started = 0
    @Volatile var openChat: String? = null

    val inForeground: Boolean get() = started > 0

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    override fun onActivityStarted(a: Activity) { started++ }
    override fun onActivityStopped(a: Activity) { started = maxOf(0, started - 1) }
    override fun onActivityCreated(a: Activity, b: Bundle?) {}
    override fun onActivityResumed(a: Activity) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) {}
}

// The newest message seen per chat on this phone, so notifications only show new ones.
object ReadState {
    private const val PREFS = "read_state"

    private fun key(contact: String) = Identity.parse(contact)?.full() ?: contact

    fun lastRead(context: Context, contact: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("read:" + key(contact), 0)

    fun markRead(context: Context, contact: String, upTo: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (upTo > prefs.getLong("read:" + key(contact), 0)) prefs.edit().putLong("read:" + key(contact), upTo).apply()
        MessageNotifications.cancel(context, contact)
    }

    // Newest message we've already shown a notification for.
    fun lastNotified(context: Context, contact: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("notified:" + key(contact), -1)

    fun setNotified(context: Context, contact: String, upTo: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("notified:" + key(contact), upTo).apply()
    }
}
