package com.moonlight.matrixmessenger

/**
 * Central place for all credentials and settings.
 *
 * NOTE: Cloudflare credentials are no longer needed here at all — the app
 * talks to our Cloudflare Worker proxy (see CloudflareKvClient.kt), which
 * holds the real KV binding server-side. There's no API token anywhere
 * in this app anymore, which ends the token-leak/revocation loop we kept
 * hitting when a token lived in committed code or public web JS.
 *
 * Email is sent by matrix-server, so this app holds no passwords at all.
 */
object Config {
    // Login-link emails are sent by matrix-server (Gmail SMTP, from
    // moonhpro4@gmail.com). The Gmail app password is only stored on the
    // server, never in this app.

    // --- App behavior ---
    const val MAGIC_LINK_EXPIRY_MINUTES = 20
    const val APP_URI_SCHEME = "myapp://verify?token="
}
