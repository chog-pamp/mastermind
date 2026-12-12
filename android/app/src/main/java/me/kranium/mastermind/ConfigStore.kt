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
}
