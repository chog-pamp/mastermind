package me.kranium.mastermind

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import okio.source

// Task 2.0b — hub-hosted folders drive. Thin REST client over the same
// identity mechanism as Trust.kt (mTLS via CertAuth when a cert bundle is
// present, legacy x-client-cn header otherwise). Every endpoint enforces the
// grant server-side: no grant row = 403, so this client just surfaces the
// hub's answers (rw flag decides which actions render).
object Shares {

    data class ShareInfo(val name: String, val rw: String?, val createdAt: String?)
    data class Entry(val name: String, val size: Long, val mtime: Long, val isDir: Boolean)

    class HttpError(val code: Int, message: String) : Exception(message)

    private fun buildHttp(ctx: Context): Pair<OkHttpClient, Request.Builder.() -> Request.Builder> {
        val cfg = ConfigStore.load(ctx)
        val mtls = CertAuth.build(ctx)
        val http = mtls ?: OkHttpClient()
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

    private fun url(ctx: Context, path: String): String = ConfigStore.load(ctx).httpBase() + path

    /** GET /shares → this device's grants (admin view adds the grant map). */
    fun list(ctx: Context): List<ShareInfo> {
        val o = JSONObject(call(ctx, Request.Builder().url(url(ctx, "/shares")).get().build()))
        val arr = o.optJSONArray("shares") ?: JSONArray()
        val out = ArrayList<ShareInfo>()
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val name = s.optString("name")
            if (name.isNotEmpty()) out.add(ShareInfo(name, s.optString("rw").ifEmpty { null }, s.optString("created_at")))
        }
        return out
    }

    /** GET /shares/:name/list?path= → folder entries. */
    fun listFiles(ctx: Context, share: String, path: String): List<Entry> {
        val q = if (path.isEmpty()) "" else "?path=" + java.net.URLEncoder.encode(path, "UTF-8")
        val body = call(ctx, Request.Builder().url(url(ctx, "/shares/$share/list$q")).get().build())
        val arr = JSONObject(body).optJSONArray("entries") ?: JSONArray()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(Entry(e.optString("name"), e.optLong("size"), e.optLong("mtime"), e.optBoolean("isDir")))
        }
        return out
    }

    /** GET /shares/:name/file?path= → streamed download into [out]. */
    fun download(ctx: Context, share: String, path: String, out: File) {
        val (http, auth) = buildHttp(ctx)
        val q = "?path=" + java.net.URLEncoder.encode(path, "UTF-8")
        http.newCall(Request.Builder().url(url(ctx, "/shares/$share/file$q")).get().build())
            .execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw HttpError(resp.code, "download failed: HTTP ${resp.code}")
                }
                resp.body!!.byteStream().use { src -> out.outputStream().use { src.copyTo(it) } }
            }
    }

    /** PUT /shares/:name/file?path= — raw streamed upload from [file]. */
    fun upload(ctx: Context, share: String, path: String, file: File) {
        val (http, auth) = buildHttp(ctx)
        val q = "?path=" + java.net.URLEncoder.encode(path, "UTF-8")
        val body: RequestBody = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = file.length()
            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { src -> sink.writeAll(src.source()) }
            }
        }
        http.newCall(Request.Builder().url(url(ctx, "/shares/$share/file$q")).put(body).build())
            .execute().use { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code, "upload failed: HTTP ${resp.code}")
            }
    }

    /** DELETE /shares/:name/file?path=. */
    fun deleteFile(ctx: Context, share: String, path: String) {
        val q = "?path=" + java.net.URLEncoder.encode(path, "UTF-8")
        call(ctx, Request.Builder().url(url(ctx, "/shares/$share/file$q")).delete().build())
    }

    /**
     * Share-sheet target (Task 2.0b): copy a received ACTION_SEND EXTRA_STREAM
     * Uri into a cache file the upload path can PUT. Returns null when the
     * intent carries no readable stream.
     */
    fun copyStreamToCache(ctx: Context, uri: Uri, name: String = "share-in"): File? {
        return try {
            val f = File(ctx.cacheDir, name)
            ctx.contentResolver.openInputStream(uri)?.use { src ->
                f.outputStream().use { src.copyTo(it) }
            } ?: return null
            f
        } catch (_: Exception) {
            null
        }
    }
}
