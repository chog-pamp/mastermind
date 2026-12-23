package me.kranium.mastermind

import android.content.Context

// Mastermind Android client config (Task 1.4b) — persisted in SharedPreferences.
// Mirrors the Rust daemon's Config: hub URL + device id. Task 1.7: when a cert
// bundle is present, the default hub is the mTLS endpoint and the identity is
// the client cert (no header); legacy builds keep ws://10.8.0.1:7020 (WG) +
// x-client-cn.
data class ClientConfig(val hubUrl: String, val deviceId: String) {

    companion object {
        const val DEFAULT_URL = "ws://10.8.0.1:7020/ws"
        const val CERT_URL = "wss://mind.kranium.me/ws"
    }

    // ws://host:port[/ws] → normalized WS endpoint
    fun wsUrl(): String {
        val base = hubUrl.trim().trimEnd('/')
        return if (base.endsWith("/ws")) base else "$base/ws"
    }

    // HTTP base for the REST surface (device snapshot), derived from the ws URL
    // the same way client/src/main.rs derives http_base() from hub_url.
    fun httpBase(): String = wsUrl()
        .removeSuffix("/ws")
        .replaceFirst("wss://", "https://")
        .replaceFirst("ws://", "http://")
}

object ConfigStore {
    private const val PREFS = "mastermind"
    private const val KEY_URL = "hub_url"
    private const val KEY_DEVICE = "device_id"
    // Task 2.0a — local destructive PIN. Stored as a salted PBKDF2 hash, never
    // the plaintext. The plaintext exists only transiently: typed into the PIN
    // dialog, checked here, and (if matching) attached to the cmd_up payload so
    // the HUB can verify it against the TARGET device's scrypt pin_hash.
    private const val KEY_PIN = "pin_hash"
    private const val PIN_ITERS = 32768

    // Task 2.3 — auto-connect on app start: TRUE only when the user has a
    // saved config (device id explicitly stored at least once). The load()
    // defaults are placeholders, not config — a fresh install must NOT
    // auto-connect; it waits for Connection setup.
    fun hasConfig(ctx: Context): Boolean =
        prefs(ctx).contains(KEY_DEVICE) && !prefs(ctx).getString(KEY_DEVICE, "").isNullOrBlank()

    fun load(ctx: Context): ClientConfig {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var url = p.getString(KEY_URL, ClientConfig.DEFAULT_URL) ?: ClientConfig.DEFAULT_URL
        // Task 1.7: cert bundle present and the user never customized the URL
        // → upgrade the default to the mTLS endpoint automatically.
        if (CertAuth.bundlePresent(ctx) && (url.isBlank() || url == ClientConfig.DEFAULT_URL)) {
            url = ClientConfig.CERT_URL
        }
        return ClientConfig(
            url,
            p.getString(KEY_DEVICE, "pixel") ?: "",
        )
    }

    fun save(ctx: Context, cfg: ClientConfig) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, cfg.hubUrl.trim())
            .putString(KEY_DEVICE, cfg.deviceId.trim())
            .apply()
    }

    // --- Task 2.2 clipboard auto-sync toggle --------------------------------
    // Persisted preference for the ClipboardMonitor poll. Default OFF — the
    // user opts in (the accessibility-service enable is a separate manual
    // grant anyway, so an accidental push of a never-consented clipboard
    // cannot happen out of the box).
    private const val KEY_CLIP_SYNC = "clipboard_auto_sync"

    fun clipboardAutoSync(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_CLIP_SYNC, false)

    fun setClipboardAutoSync(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_CLIP_SYNC, on).apply()
    }

    // --- Task 3.1 notification mirror toggle --------------------------------
    // Default OFF — the NotificationListener grant is a separate manual step
    // anyway; the toggle lets the user pause mirroring without revoking it.
    private const val KEY_NOTIF_MIRROR = "notifications_mirror"

    fun notificationsMirror(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NOTIF_MIRROR, false)

    fun setNotificationsMirror(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_NOTIF_MIRROR, on).apply()
    }

    // --- Task 2.0a local destructive PIN -----------------------------------

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasLocalPin(ctx: Context): Boolean =
        !prefs(ctx).getString(KEY_PIN, null).isNullOrBlank()

    /** Set the local destructive PIN (4-8 digits validated by the caller). */
    fun setLocalPin(ctx: Context, pin: String) {
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val hash = pbkdf2(pin, salt)
        prefs(ctx).edit()
            .putString(KEY_PIN, "pbkdf2$PIN_ITERS$${toHex(salt)}${toHex(hash)}")
            .apply()
    }

    fun clearLocalPin(ctx: Context) {
        prefs(ctx).edit().remove(KEY_PIN).apply()
    }

    /** Constant-time-ish check of a typed PIN against the stored hash. */
    fun verifyLocalPin(ctx: Context, pin: String): Boolean {
        val stored = prefs(ctx).getString(KEY_PIN, null) ?: return false
        val parts = stored.split("$")
        if (parts.size != 4 || parts[0] != "pbkdf2") return false
        val iters = parts[1].toIntOrNull() ?: return false
        return runCatching {
            pbkdf2(pin, fromHex(parts[2]), iters)
                .contentEquals(fromHex(parts[3]))
        }.getOrDefault(false)
    }

    private fun pbkdf2(pin: String, salt: ByteArray, iters: Int = PIN_ITERS): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, iters, 256)
        val f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(spec).encoded
    }

    // Plain hex helpers (stdlib hexToByteArray needs an experimental opt-in).
    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        ((Character.digit(s[i * 2], 16) shl 4) + Character.digit(s[i * 2 + 1], 16)).toByte()
    }
}
