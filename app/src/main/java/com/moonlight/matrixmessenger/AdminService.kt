package com.moonlight.matrixmessenger

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// The official account's admin tools. All calls are blocking.
object AdminService {

    class NeedLogin(message: String) : IOException(message)

    data class User(
        val identity: String,
        val name: String,
        val verified: Boolean,
        val banned: Boolean,
        val createdAt: Long?,
        val official: Boolean
    )

    data class Page(val users: List<User>, val total: Int, val banned: Int)

    private const val PREFS = "admin"
    private val base get() = CloudflareKvClient.SERVER_BASE + "/admin"

    private fun token(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)

    fun hasToken(context: Context) = token(context) != null

    fun forget(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("token").apply()
    }

    // Returns null when logged in, or the error to show.
    fun login(context: Context, password: String): String? {
        return try {
            val r = call(null, "POST", "/login", JSONObject().put("password", password))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("token", r.getString("token")).apply()
            null
        } catch (e: NeedLogin) {
            e.message
        } catch (e: Exception) {
            e.message ?: "Couldn't reach the server."
        }
    }

    fun users(context: Context, query: String, offset: Int): Page {
        val q = URLEncoder.encode(query, "UTF-8")
        val r = call(context, "GET", "/users?q=$q&offset=$offset", null)
        val arr = r.getJSONArray("users")
        val users = (0 until arr.length()).map { i ->
            val u = arr.getJSONObject(i)
            User(
                identity = u.getString("identity"),
                name = u.optString("name", ""),
                verified = u.optBoolean("verified"),
                banned = u.optBoolean("banned"),
                createdAt = if (u.isNull("createdAt")) null else u.optLong("createdAt"),
                official = u.optBoolean("official")
            )
        }
        return Page(users, r.optInt("total"), r.optInt("banned"))
    }

    fun setVerified(context: Context, identity: String, on: Boolean) {
        call(context, "POST", "/verify", JSONObject().put("identity", identity).put("verified", on))
    }

    fun setBanned(context: Context, identity: String, on: Boolean, reason: String = "") {
        call(context, "POST", "/ban", JSONObject().put("identity", identity).put("banned", on).put("reason", reason))
    }

    // Sets a new password for an account (reset, never shown). Its other sessions stop.
    fun setPassword(context: Context, identity: String, newPassword: String) {
        call(context, "POST", "/setpassword", JSONObject().put("identity", identity).put("newPassword", newPassword))
    }

    // Deletes the account and everything it owns, for good.
    fun deleteAccount(context: Context, identity: String) {
        call(context, "POST", "/delete", JSONObject().put("identity", identity))
    }

    private fun call(context: Context?, method: String, path: String, body: JSONObject?): JSONObject {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            if (context != null) {
                val t = token(context) ?: throw NeedLogin("Log in to the admin panel.")
                conn.setRequestProperty("Authorization", "Bearer $t")
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (code == 401) {
                if (context != null) forget(context)
                throw NeedLogin(json.optString("error", "Log in to the admin panel again."))
            }
            if (code !in 200..299) throw IOException(json.optString("error", "Server error ($code)"))
            return json
        } finally {
            conn.disconnect()
        }
    }
}
