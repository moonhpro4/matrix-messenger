package com.moonlight.matrixmessenger


class AuthService(private val kv: KvStore = CloudflareKvClient()) {

    private fun userKey(identity: Identity): String = "user:${identity.keyPrefix()}"

    private fun ask(path: String, body: org.json.JSONObject): AuthResult = try {
        AuthResult.ok(Session.call(path, body).optString("identity"))
    } catch (e: Session.Refused) { AuthResult.fail(e.message ?: "That didn't work.")
    } catch (e: java.io.IOException) { AuthResult.fail("Couldn't reach the server. Check your connection and try again.") }
    private fun json() = org.json.JSONObject()

    // Passwords are only ever checked by the server. A login gives this phone a session key.
    fun signUp(username: String, subdomain: String, password: String, email: String? = null): AuthResult {
        val identity = Identity(username, subdomain).normalized()
        if (identity.username.isBlank()) return AuthResult.fail("Username cannot be empty.")
        if (identity.subdomain.isBlank()) return AuthResult.fail("Subdomain cannot be empty.")
        return ask("/signup", json().put("username", identity.username).put("subdomain", identity.subdomain).put("password", password).put("email", email ?: ""))
    }

    fun login(username: String, subdomain: String, password: String): AuthResult =
        ask("/login", json().put("account", Identity(username, subdomain).normalized().full()).put("password", password))

    fun getUserRecord(fullIdentity: String): UserRecord? {
        val identity = Identity.parse(fullIdentity) ?: return null
        val json = kv.get(userKey(identity)) ?: return null
        return try { UserRecord.fromJson(json) } catch (e: Exception) { null }
    }

    fun requestMagicLink(email: String): AuthResult {
        if (email.isBlank()) return AuthResult.fail("Email cannot be empty.")
        val error = CloudflareKvClient().requestMagicLink(email.trim())
        return if (error == null) AuthResult.ok(null) else AuthResult.fail(error)
    }

    fun verifyMagicLink(token: String): AuthResult = ask("/magic", json().put("token", token))

    fun changePassword(fullIdentity: String, oldPassword: String, newPassword: String): AuthResult =
        ask("/password", json().put("account", fullIdentity).put("password", oldPassword).put("newPassword", newPassword))

    fun changeUsername(oldFullIdentity: String, newUsername: String, password: String): AuthResult =
        ask("/rename", json().put("account", oldFullIdentity).put("password", password).put("newUsername", newUsername))

    // The server deletes everything: account, profile, chats, files, and its place in others' contacts.
    fun deleteAccount(fullIdentity: String, password: String): AuthResult {
        val identity = Identity.parse(fullIdentity) ?: return AuthResult.fail("Invalid identity.")
        if (password.isEmpty()) return AuthResult.fail("Type your password to delete your account.")
        val conn = java.net.URL(CloudflareKvClient.SERVER_BASE + "/account/delete").openConnection() as java.net.HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 90_000
            conn.readTimeout = 90_000
            conn.setRequestProperty("Content-Type", "application/json")
            val body = org.json.JSONObject().put("identity", identity.full()).put("password", password).toString()
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code in 200..299) AuthResult.ok(null)
            else AuthResult.fail(try { org.json.JSONObject(text).optString("error") } catch (e: Exception) { "" }
                .ifBlank { "Couldn't delete the account ($code)." })
        } catch (e: Exception) {
            AuthResult.fail("Couldn't reach the server. Check your connection and try again.")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val OFFICIAL_USERNAME = "matrix"

        fun isOfficialAccount(username: String, subdomain: String): Boolean =
            username.trim().equals(OFFICIAL_USERNAME, ignoreCase = true) &&
                subdomain.trim().equals(SubdomainService.OFFICIAL_SUBDOMAIN, ignoreCase = true)

        fun isOfficialAccount(fullIdentity: String): Boolean {
            val identity = Identity.parse(fullIdentity) ?: return false
            return isOfficialAccount(identity.username, identity.subdomain)
        }
    }
}
