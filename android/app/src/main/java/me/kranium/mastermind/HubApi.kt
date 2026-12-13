package me.kranium.mastermind

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

// Task 2.3 (v0.12.0) — REST clients for the new hub surfaces: WG peer
// management (can_enroll gated) and clip history. Same mTLS/header identity
// pattern as Trust.kt: when a cert bundle is present the cert IS the identity,
// legacy builds send x-client-cn. Errors surface as nullable results /
// message strings — every section renders its own loading/empty/error state.

// --- WG peer management (GET never carries key material; DELETE is guarded
// hub-side against inventory-mapped and reserved addresses; the `removable`
// flag the hub computes drives the UI's remove buttons) ----------------------
object Wg {

    data class Peer(
        val id: String,
        val name: String,
        val address: String?,
        val enabled: Boolean,
        val lastHandshake: String?,
        val removable: Boolean,
    )

    class HttpError(val code: Int, message: String) : Exception(message)

    private fun call(ctx: Context, req: Request): String {
        val cfg = ConfigStore.load(ctx)
        val mtls = CertAuth.build(ctx)
        val http = mtls ?: OkHttpClient()
        val b = if (mtls == null) req.newBuilder().header("x-client-cn", cfg.deviceId) else req.newBuilder()
        http.newCall(b.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw HttpError(resp.code, "hub said HTTP ${resp.code}: ${body.take(200)}")
            return body
        }
    }

    /** GET /wg/peers → list; null on any failure (UI shows its error state). */
    fun list(ctx: Context): List<Peer>? = try {
        val cfg = ConfigStore.load(ctx)
        val body = call(ctx, Request.Builder().url(cfg.httpBase() + "/wg/peers").get().build())
        val arr = JSONObject(body).optJSONArray("peers") ?: JSONArray()
        val rows = ArrayList<Peer>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optString("id")
            if (id.isNotEmpty()) {
                rows.add(
                    Peer(
                        id = id,
                        name = o.optString("name"),
                        address = if (o.isNull("address")) null else o.optString("address"),
                        enabled = o.optBoolean("enabled"),
                        lastHandshake = if (o.isNull("lastHandshake")) null else o.optString("lastHandshake"),
                        removable = o.optBoolean("removable"),
                    )
                )
            }
        }
        rows
    } catch (_: Exception) {
        null
    }

    /** DELETE /wg/peers/:id. Returns null on success, error text otherwise. */
    fun delete(ctx: Context, id: String): String? = try {
        val cfg = ConfigStore.load(ctx)
        call(ctx, Request.Builder().url(cfg.httpBase() + "/wg/peers/$id").delete().build())
        null
    } catch (e: Exception) {
        e.message
    }
}

// --- clip history (fleet data: every device reads; pin/unpin/delete) ---------
object Clips {

    data class Clip(
        val id: String,
        val from: String,
        val text: String,
        val pinned: Boolean,
        val createdAt: String,
    )

    private fun call(ctx: Context, req: Request): String {
        val cfg = ConfigStore.load(ctx)
        val mtls = CertAuth.build(ctx)
        val http = mtls ?: OkHttpClient()
        val b = if (mtls == null) req.newBuilder().header("x-client-cn", cfg.deviceId) else req.newBuilder()
        http.newCall(b.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw Exception("hub said HTTP ${resp.code}: ${body.take(200)}")
            return body
        }
    }

    /** GET /clips → the 50-row window (pinned first, newest first). */
    fun list(ctx: Context): List<Clip>? = try {
        val cfg = ConfigStore.load(ctx)
        val body = call(ctx, Request.Builder().url(cfg.httpBase() + "/clips").get().build())
        val arr = JSONObject(body).optJSONArray("clips") ?: JSONArray()
        val rows = ArrayList<Clip>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optString("id")
            if (id.isNotEmpty()) {
                rows.add(
                    Clip(
                        id = id,
                        from = o.optString("from_device"),
                        text = o.optString("text"),
                        pinned = o.optBoolean("pinned"),
                        createdAt = o.optString("created_at"),
                    )
                )
            }
        }
        rows
    } catch (_: Exception) {
        null
    }

    /** POST /clips/:id/pin or /unpin. Returns null on success, error text otherwise. */
    fun setPinned(ctx: Context, id: String, pin: Boolean): String? = try {
        val cfg = ConfigStore.load(ctx)
        call(
            ctx,
            Request.Builder()
                .url(cfg.httpBase() + "/clips/$id/${if (pin) "pin" else "unpin"}")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
        )
        null
    } catch (e: Exception) {
        e.message
    }

    /** DELETE /clips/:id. Returns null on success, error text otherwise. */
    fun delete(ctx: Context, id: String): String? = try {
        val cfg = ConfigStore.load(ctx)
        call(ctx, Request.Builder().url(cfg.httpBase() + "/clips/$id").delete().build())
        null
    } catch (e: Exception) {
        e.message
    }
}
