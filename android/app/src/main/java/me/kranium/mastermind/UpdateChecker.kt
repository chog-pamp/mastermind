package me.kranium.mastermind

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

// Task 1.4b3 — in-app self-updater.
//
// Checks the PUBLIC GitHub Releases (no auth needed), compares the latest
// tag against the installed versionName, downloads app-release.apk via the
// system DownloadManager into the app's own external files dir, then hands
// the APK to the system installer through a FileProvider URI.
//
// One-time setup after installing this build (v0.2.1): Android requires the
// "Install unknown apps" grant for Mastermind before it can install its own
// updates — Settings → Apps → Mastermind → Install unknown apps → Allow.
// We send the user straight to that screen on the first attempt.
object UpdateChecker {
    const val REPO = "chog-pamp/mastermind"
    const val ACTION_START_DOWNLOAD = "me.kranium.mastermind.START_UPDATE"
    const val DOWNLOAD_FILENAME = "mastermind-update.apk"
    const val UPDATE_NOTIF_ID = 2 // NOTIF_ID (foreground) is 1
    // Task 2.3 — 30 s foreground poll (while the app is OPEN); the 6 h
    // background check in MastermindService is unchanged.
    const val FOREGROUND_POLL_MS = 30_000L

    // Latest newer release, stored by whoever checked so the notification /
    // banner tap path can reach the APK URL without re-querying.
    @Volatile var latest: UpdateInfo? = null

    private var receiverRegistered = false
    private var downloadId = -1L

    data class UpdateInfo(val version: String, val apkUrl: String)

    // Task 2.3 — 30s foreground poll state (ETag/If-None-Match): the stored
    // ETag makes GitHub answer 304 without consuming rate-limit budget
    // (conditional requests are explicitly free), and a 403/429 puts the
    // caller on an exponential backoff the caller applies between polls.
    @Volatile var lastEtag: String? = null
    @Volatile var backoffMs: Long = 0L

    fun pollIntervalMs(): Long = if (backoffMs > 0) backoffMs else FOREGROUND_POLL_MS

    /** Max backoff after repeated 403/429: 15 minutes. */
    fun rateLimited(): Unit {
        backoffMs = if (backoffMs <= 0) 60_000L else (backoffMs * 2).coerceAtMost(15 * 60_000L)
    }

    /** A clean (200/304) response resets the backoff. */
    fun rateCleared(): Unit {
        backoffMs = 0L
    }

    data class CondResult(val info: UpdateInfo?, val notModified: Boolean, val rateLimited: Boolean)

    /**
     * Conditional release check: sends If-None-Match with the stored ETag;
     * 304 → notModified (no body parse, no rate-limit cost on GitHub).
     * 403/429 → rateLimited=true (caller backs off). Never throws.
     */
    fun checkLatestConditional(): CondResult = try {
        val http = OkHttpClient.Builder()
            .callTimeout(15_000, TimeUnit.MILLISECONDS)
            .build()
        val rb = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
        lastEtag?.let { rb.header("If-None-Match", it) }
        http.newCall(rb.build()).execute().use { resp ->
            when {
                resp.code == 304 -> { rateCleared(); CondResult(null, true, false) }
                resp.code == 403 || resp.code == 429 -> {
                    rateLimited()
                    CondResult(null, false, true)
                }
                !resp.isSuccessful -> CondResult(null, false, false)
                else -> {
                    rateCleared()
                    resp.header("etag")?.let { lastEtag = it }
                    CondResult(parseRelease(resp.body?.string() ?: ""), false, false)
                }
            }
        }
    } catch (e: Exception) {
        CondResult(null, false, false)
    }

    /** Shared release-JSON → UpdateInfo parsing (also used by the conditional path). */
    private fun parseRelease(body: String): UpdateInfo? = try {
        val json = JSONObject(body)
        var apkUrl: String? = null
        val assets = json.optJSONArray("assets")
        for (i in 0 until (assets?.length() ?: 0)) {
            val a = assets!!.getJSONObject(i)
            if (a.optString("name") == "app-release.apk") {
                apkUrl = a.optString("browser_download_url")
            }
        }
        val tag = json.optString("tag_name").trimStart('v', 'V')
        if (tag.isNotEmpty() && apkUrl != null) UpdateInfo(tag, apkUrl) else null
    } catch (e: Exception) {
        null
    }

    /** Latest release + its app-release.apk download URL, or null on any failure. */
    fun checkLatest(): UpdateInfo? = try {
        val http = OkHttpClient.Builder()
            .callTimeout(15_000, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            parseRelease(resp.body?.string() ?: return null)
        }
    } catch (e: Exception) {
        null
    }

    /** Dotted-numeric compare; true if remote > local. */
    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.trim().toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.trim().toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    fun installedVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    /**
     * Registers the receiver handling both the system download-complete
     * broadcast and our own "tap the update notification" action, and makes
     * sure the notification channel exists (the config screen may show the
     * update banner before the service has ever run). Idempotent.
     */
    fun registerReceiver(ctx: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        val appCtx = ctx.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 &&
            nm.getNotificationChannel(MastermindService.CHANNEL_ID) == null
        ) {
            nm.createNotificationChannel(
                NotificationChannel(
                    MastermindService.CHANNEL_ID,
                    "Mastermind",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val filter = IntentFilter()
        filter.addAction(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        filter.addAction(ACTION_START_DOWNLOAD)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    ACTION_START_DOWNLOAD ->
                        latest?.let { startDownload(c, it.apkUrl) }
                    DownloadManager.ACTION_DOWNLOAD_COMPLETE ->
                        if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) == downloadId) {
                            downloadId = -1
                            promptInstall(c)
                        }
                }
            }
        }
        // NOT_EXPORTED still receives the system-protected
        // ACTION_DOWNLOAD_COMPLETE broadcast and our own app's broadcasts.
        ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun startDownload(ctx: Context, apkUrl: String) {
        val appCtx = ctx.applicationContext
        val req = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("Mastermind update")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(appCtx, Environment.DIRECTORY_DOWNLOADS, DOWNLOAD_FILENAME)
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        downloadId = dm.enqueue(req)
    }

    /** Hand the downloaded APK to the system installer via FileProvider. */
    fun promptInstall(ctx: Context) {
        val appCtx = ctx.applicationContext
        val file = File(appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), DOWNLOAD_FILENAME)
        if (!file.exists()) return
        // One-time grant: without it the install intent is silently dropped.
        if (Build.VERSION.SDK_INT >= 26 && !appCtx.packageManager.canRequestPackageInstalls()) {
            appCtx.startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${appCtx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
        appCtx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                )
        )
    }
}
