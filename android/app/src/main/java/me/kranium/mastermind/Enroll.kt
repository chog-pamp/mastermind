package me.kranium.mastermind

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.Base64
import java.util.zip.Inflater

// Task 1.5 — QR device onboarding. The hub generates everything (client cert
// signed by the Mastermind CA + WG peer in wg-easy) and returns the bundle in
// the POST /enroll response; the authorizing device shows it as a QR and the
// NEW device scans/pastes it. The bundle never touches an HTTP endpoint.
object Enroll {

    const val PREFIX = "MM1."

    class Bundle(
        val v: Int,
        val hub: String,
        val device: String,
        val cert: String,
        val key: String,
        val ca: String,
        val wgPriv: String,
        val wgPub: String,
        val wgAddr: String,
        val wgDns: String,
        val wgEndpoint: String,
        val wgAllowed: String,
        val wgPsk: String?,
    )

    class BadBundle(message: String) : Exception(message)

    /** Decode "MM1.<base64url(deflate-raw(json))>" (or bare base64url payload). */
    fun decode(text: String): Bundle {
        val t = text.trim().replace("\n", "")
        val payload = if (t.startsWith(PREFIX)) t.removePrefix(PREFIX) else t
        if (payload.isBlank()) throw BadBundle("empty bundle")
        val json = try {
            val deflated = Base64.getUrlDecoder().decode(payload)
            val inflater = Inflater()
            inflater.setInput(deflated)
            val out = ByteArray(64 * 1024)
            val n = inflater.inflate(out)
            inflater.end()
            String(out, 0, n, Charsets.UTF_8)
        } catch (e: Exception) {
            throw BadBundle("not a decodable enrollment bundle: ${e.message}")
        }
        val o = JSONObject(json)
        if (o.optInt("v") != 1) throw BadBundle("unsupported bundle version ${o.optInt("v")}")
        val wg = o.getJSONObject("wg")
        for (f in listOf("hub", "device", "cert", "key", "ca")) {
            if (!o.has(f)) throw BadBundle("bundle missing $f")
        }
        for (f in listOf("priv", "pub", "addr", "dns", "endpoint", "allowed")) {
            if (!wg.has(f)) throw BadBundle("bundle missing wg.$f")
        }
        return Bundle(
            v = 1,
            hub = o.getString("hub"),
            device = o.getString("device"),
            cert = o.getString("cert"),
            key = o.getString("key"),
            ca = o.getString("ca"),
            wgPriv = wg.getString("priv"),
            wgPub = wg.getString("pub"),
            wgAddr = wg.getString("addr"),
            wgDns = wg.getString("dns"),
            wgEndpoint = wg.getString("endpoint"),
            wgAllowed = wg.getString("allowed"),
            wgPsk = wg.optString("psk").ifBlank { null },
        )
    }

    /**
     * POST /enroll {deviceId} as THIS device (initiator must be authorized).
     * Rides the mTLS identity when present; legacy builds send the
     * x-client-cn header (hub transition mode). Returns the QR string.
     */
    fun create(ctx: Context, deviceId: String): String {
        val cfg = ConfigStore.load(ctx)
        // Rides the mTLS identity when present (CertAuth.build); legacy builds
        // send the x-client-cn header (hub transition mode).
        val mtls = CertAuth.build(ctx)
        val http = mtls ?: OkHttpClient()
        val body = """{"deviceId":"$deviceId"}"""
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url(cfg.httpBase() + "/enroll")
            .post(body)
            .apply { if (mtls == null) header("x-client-cn", cfg.deviceId) }
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw Exception("hub said HTTP ${resp.code}: ${text.take(200)}")
            val qr = JSONObject(text).optString("qr")
            if (qr.isBlank()) throw Exception("hub response had no QR bundle")
            return qr
        }
    }

    /** Persist the bundle's identity for CertAuth + save the hub config. */
    fun acceptBundle(ctx: Context, b: Bundle) {
        val d = CertAuth.enrollDir(ctx)
        d.mkdirs()
        File(d, CertAuth.ENROLL_CERT).writeText(b.cert)
        File(d, CertAuth.ENROLL_KEY).writeText(b.key)
        File(d, CertAuth.ENROLL_CA).writeText(b.ca)
        // filesDir is app-private (0700); the PEMs inherit it.
        ConfigStore.save(ctx, ClientConfig(b.hub, b.device))
    }

    /** Standard wg-quick config text for the WireGuard app import. */
    fun wgQuickConfig(b: Bundle): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = ${b.wgPriv}")
        appendLine("Address = ${b.wgAddr}")
        appendLine("DNS = ${b.wgDns}")
        appendLine()
        appendLine("[Peer]")
        appendLine("PublicKey = ${b.wgPub}")
        b.wgPsk?.let { appendLine("PresharedKey = $it") }
        appendLine("AllowedIPs = ${b.wgAllowed}")
        appendLine("Endpoint = ${b.wgEndpoint}")
        appendLine("PersistentKeepalive = 25")
    }

    /**
     * Hand the WG config to the WireGuard app. The current WireGuard app does
     * NOT register an external import intent (only SET_TUNNEL_UP/DOWN), so:
     * try the legacy SET_TUNNEL_IMPORT action (older installs honored it),
     * then copy the config to the clipboard + drop a .conf into Downloads.
     * Returns the human instruction to show.
     */
    fun installWg(ctx: Context, device: String, config: String): String {
        // Best effort for older WireGuard installs that supported the import intent.
        try {
            ctx.startActivity(
                Intent("com.wireguard.android.action.SET_TUNNEL_IMPORT")
                    .setPackage("com.wireguard.android")
                    .putExtra("tunnel", "mastermind-$device")
            )
        } catch (_: Exception) {
            // expected on current WireGuard builds — clipboard/file fallback below
        }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Mastermind WG config", config))
        val saved = saveToDownloads(ctx, device, config)
        return "WG config copied to clipboard" +
            (if (saved != null) " + saved to Downloads/$saved" else "") +
            " — WireGuard app → + → Import, or paste in 'Create from scratch'"
    }

    private fun saveToDownloads(ctx: Context, device: String, config: String): String? = try {
        val name = "mastermind-$device.conf"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = ctx.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            ctx.contentResolver.openOutputStream(uri)?.use { os: OutputStream -> os.write(config.toByteArray()) }
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            File(dir, name).writeText(config)
        }
        name
    } catch (_: Exception) {
        null
    }

    /** QR bitmap (error correction L per spec) for on-screen display. */
    fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L)
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            pixels[y * size + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
}
