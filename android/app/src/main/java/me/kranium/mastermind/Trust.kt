package me.kranium.mastermind

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

// Task 2.0a — device trust tiers. Thin REST client over the same identity
// mechanism the app already uses for /devices (mTLS via CertAuth when a cert
// bundle is present, legacy x-client-cn header otherwise). Endpoints are
// can_enroll=1-gated on the hub, so a 403 on GET /trust IS the signal that
// this device holds no enrollment authority (the Trust section + Enroll
// button hide on it). PINs are hashed hub-side; this client sends them once
// over the authenticated channel and never stores the plaintext beyond the
// local device PIN in ConfigStore.
object Trust {

    data class Row(val id: String, val canEnroll: Boolean, val hasPin: Boolean)
    data class State(val devices: List<Row>, val denials: List<Pair<String, String>>)

    class HttpError(val code: Int, message: String) : Exception(message)

    private fun buildHttp(ctx: Context): Pair<OkHttpClient, Request.Builder.() -> Request.Builder> {
        val cfg = ConfigStore.load(ctx)
        val mtls = CertAuth.build(ctx)
        val http = mtls ?: OkHttpClient()
        // Legacy builds identify via header; cert builds are the cert itself.
        return http to { if (mtls == null) header("x-client-cn", cfg.deviceId) else this }
    }

    private fun call(ctx: Context, req: Request): String {
        val (http, auth) = buildHttp(ctx)
        http.newCall(req.newBuilder().auth().build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw HttpError(resp.code, "hub said HTTP ${resp.code}: ${body.take(200)}")
            return body
        }
    }

    /** GET /trust → State; null when this device is NOT an enroller (403). */
    fun get(ctx: Context): State? {
        val cfg = ConfigStore.load(ctx)
        return try {
            val body = call(ctx, Request.Builder().url(cfg.httpBase() + "/trust").get().build())
            val o = JSONObject(body)
            val devices = ArrayList<Row>()
            val arr = o.optJSONArray("devices") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                val id = d.optString("id")
                if (id.isNotEmpty()) devices.add(Row(id, d.optBoolean("can_enroll"), d.optBoolean("has_pin")))
            }
            val denials = ArrayList<Pair<String, String>>()
            val acl = o.optJSONArray("cmd_acl") ?: JSONArray()
            for (i in 0 until acl.length()) {
                val a = acl.getJSONObject(i)
                if (a.optBoolean("allowed")) continue // only denial rows matter in the UI
                denials.add(a.optString("source") to a.optString("target"))
            }
            State(devices, denials)
        } catch (e: HttpError) {
            if (e.code == 403) null else throw e
        }
    }

    private fun post(ctx: Context, path: String, json: String): String {
        val cfg = ConfigStore.load(ctx)
        return call(
            ctx,
            Request.Builder()
                .url(cfg.httpBase() + path)
                .post(json.toRequestBody("application/json".toMediaType()))
                .build()
        )
    }

    /** POST /trust/enroll-flag. Returns null on success, error text otherwise. */
    fun setEnrollFlag(ctx: Context, device: String, canEnroll: Boolean): String? = try {
        post(ctx, "/trust/enroll-flag",
            """{"device":"$device","can_enroll":$canEnroll}""")
        null
    } catch (e: Exception) {
        e.message
    }

    /** POST /trust/acl — deny=true inserts the denial row, deny=false deletes it. */
    fun setDeny(ctx: Context, source: String, target: String, deny: Boolean): String? = try {
        post(ctx, "/trust/acl",
            """{"source":"$source","target":"$target","allowed":${!deny}}""")
        null
    } catch (e: Exception) {
        e.message
    }

    /** POST /trust/pin — hub hashes (scrypt); plaintext rides only this call. */
    fun setPin(ctx: Context, device: String, pin: String): String? = try {
        post(ctx, "/trust/pin", """{"device":"$device","pin":"$pin"}""")
        null
    } catch (e: Exception) {
        e.message
    }

    /** DELETE /trust/pin. */
    fun clearPin(ctx: Context, device: String): String? = try {
        val cfg = ConfigStore.load(ctx)
        call(
            ctx,
            Request.Builder()
                .url(cfg.httpBase() + "/trust/pin")
                .delete("""{"device":"$device"}""".toRequestBody("application/json".toMediaType()))
                .build()
        )
        null
    } catch (e: Exception) {
        e.message
    }

    /**
     * GET /devices → JSONArray of the fleet snapshot (includes the live
     * battery/charging/screen fields the hub overlays from WS heartbeats).
     * The Fleet card on the config screen renders this same endpoint every
     * client UI shares — no new protocol frames, just the existing REST path.
     */
    fun devices(ctx: Context): JSONArray? {
        val cfg = ConfigStore.load(ctx)
        return try {
            JSONArray(call(ctx, Request.Builder().url(cfg.httpBase() + "/devices").get().build()))
        } catch (_: Exception) {
            null // fleet card is best-effort; keeps the last successful data
        }
    }
}
