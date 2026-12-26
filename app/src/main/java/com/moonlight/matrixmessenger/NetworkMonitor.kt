package com.moonlight.matrixmessenger

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

// Knows whether the phone is online, and tells anyone who cares the moment it comes back, so
// anything waiting to send can go out in the background.
object NetworkMonitor {
    @Volatile var online: Boolean = true
        private set

    private val onBackOnline = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun whenBackOnline(run: () -> Unit) { onBackOnline.add(run) }

    fun install(context: Context) {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try { online = cm.activeNetwork != null } catch (e: Exception) { }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { set(true) }
            override fun onLost(network: Network) {
                // Another network might still be up.
                set(try { cm.activeNetwork != null } catch (e: Exception) { false })
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
                cm.registerNetworkCallback(req, callback)
            }
        } catch (e: Exception) { /* without this we just rely on retries */ }
    }

    private fun set(nowOnline: Boolean) {
        val wasOffline = !online
        online = nowOnline
        if (nowOnline && wasOffline) for (r in onBackOnline) try { r() } catch (e: Exception) { }
    }
}
