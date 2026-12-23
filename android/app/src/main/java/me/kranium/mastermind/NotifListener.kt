package me.kranium.mastermind

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.UUID

// Task 3.1 (v0.14.0) — notification mirror SOURCE.
// Task 3.4 (v0.17.0) — MEDIA SOURCE + TRANSPORT:
//   * MediaStyle / CATEGORY_TRANSPORT notifications are parsed into a
//     now-playing snapshot (app, title, artist, playing) and pushed as the
//     additive `media_state` frame (hub fans it out + GET /media).
//   * The notification's own transport actions (Play / Pause / Next /
//     Previous PendingIntents) are kept in memory. Another device's
//     `media_cmd_evt` fires the matching PendingIntent; the result goes back
//     as `media_ack`. No MediaSession API tricks, no extra permissions —
//     whatever the media app itself put in its notification is what runs.
//
// A NotificationListenerService the user grants in Settings → Notifications →
// Device & app notifications (Notification access). Non-media notifications
// that pass the filters below are pushed to the hub as a v1.8 `notify_evt`
// frame over the MastermindService WS session.
//
// Filters: own package skipped; ongoing / foreground-service notifications
// skipped; channels below IMPORTANCE_DEFAULT (low/min) skipped; dedupe on
// package+title+text+postTime; at most 10 pushes per rolling minute. Nothing
// is sent while the SETTINGS "Mirror notifications" toggle is off, and nothing
// is queued offline (notifications are ephemeral by nature).
class NotifListener : NotificationListenerService() {

    // v0.17.0: the latest media notification — its transport PendingIntents
    // and the metadata we last reported. In memory only: the notification is
    // the source of truth, it re-posts on every state change.
    data class MediaSnapshot(
        val key: String,
        val pkg: String,
        val app: String,
        val title: String,
        val artist: String,
        val playing: Boolean,
        val ts: Long,
        val actions: Map<String, PendingIntent>,
    )

    companion object {
        private const val RATE_LIMIT_PER_MIN = 10
        private const val MAX_KEYS = 200
        private const val MAX_TITLE = 512
        private const val MAX_TEXT = 4096

        // Recent dedupe keys (sbn keys are stable per notification; the
        // content+postTime key survives a re-post of the same content).
        private val seenKeys = LinkedHashSet<String>()
        // Rolling window of push timestamps (epoch ms).
        private val pushTimes = ArrayDeque<Long>()

        /** Latest media notification + its transport PendingIntents. */
        @Volatile var media: MediaSnapshot? = null
        // Dedupe for media_state pushes: same track + same playing + same
        // available actions = nothing to send.
        @Volatile private var lastMediaKey: String? = null

        /** True when the user granted Mastermind notification access. */
        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver, "enabled_notification_listeners"
            ) ?: return false
            val me = ComponentName(ctx, NotifListener::class.java)
            return enabled.split(':').any {
                ComponentName.unflattenFromString(it)?.equals(me) == true
            }
        }

        /** Current count of pushes inside the rolling 60 s window. */
        fun recentPushCount(now: Long = System.currentTimeMillis()): Int {
            synchronized(pushTimes) {
                while (pushTimes.isNotEmpty() && now - pushTimes.first() > 60_000L) {
                    pushTimes.removeFirst()
                }
                return pushTimes.size
            }
        }

        /**
         * v0.17.0: fire the stored transport PendingIntent for `action`
         * (play|pause|next|prev) of the latest media notification. Returns
         * false when there is no media snapshot or the app did not offer that
         * action. Called from MastermindService's media_cmd_evt handler.
         */
        fun fireMediaAction(action: String): Boolean {
            val pi = media?.actions?.get(action) ?: return false
            return try {
                pi.send()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val ctx = applicationContext
        val pkg = sbn.packageName ?: return
        if (pkg == ctx.packageName) return // never mirror our own notifications

        // v0.17.0: media notifications are handled BEFORE the mirror filters —
        // they are usually ongoing/foreground and are not "news", but they are
        // the now-playing source. A media notification is not mirrored as a
        // plain notify_evt.
        if (handleMedia(sbn, ctx, pkg)) return

        if (!ConfigStore.notificationsMirror(ctx)) return
        val n = sbn.notification ?: return
        // Ongoing / foreground-service notifications are not news.
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        // Skip low-importance channels (silent / minimized).
        val chId = n.channelId
        if (!chId.isNullOrEmpty()) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val ch = nm.getNotificationChannel(chId)
                if (ch != null && ch.importance < NotificationManager.IMPORTANCE_DEFAULT) return
            } catch (_: Exception) {
            }
        }

        val extras = n.extras ?: return
        var title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        var text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        if (big.length > text.length) text = big
        if (title.isBlank() && text.isBlank()) return
        title = title.take(MAX_TITLE)
        text = text.take(MAX_TEXT)

        val ts = sbn.postTime
        val dedupeKey = "$pkg|$title|$text|$ts"
        synchronized(seenKeys) {
            if (!seenKeys.add(dedupeKey)) return
            if (seenKeys.size > MAX_KEYS) {
                val it = seenKeys.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
        }

        val now = System.currentTimeMillis()
        synchronized(pushTimes) {
            while (pushTimes.isNotEmpty() && now - pushTimes.first() > 60_000L) {
                pushTimes.removeFirst()
            }
            if (pushTimes.size >= RATE_LIMIT_PER_MIN) return
        }

        val app = appLabel(ctx, pkg)
        val id = UUID.randomUUID().toString()
        val sent = MastermindService.instance?.sendNotifyEvt(id, app, title, text, ts) == true
        if (sent) {
            synchronized(pushTimes) { pushTimes.addLast(now) }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // v0.17.0: the media notification went away (app stopped / swiped) —
        // drop the transport snapshot and tell the fleet we are no longer
        // playing. Only when it is the notification we are tracking.
        val snap = media ?: return
        if (sbn.key != snap.key) return
        media = null
        lastMediaKey = null
        val now = System.currentTimeMillis()
        MastermindService.instance?.sendMediaState(snap.app, snap.title, snap.artist, false, now)
    }

    // --- v0.17.0 media parsing ------------------------------------------------

    /**
     * Returns true when `sbn` is a media/transport notification (whether or not
     * it yielded usable metadata). MediaStyle notifications carry
     * EXTRA_MEDIA_SESSION; many apps also set CATEGORY_TRANSPORT.
     */
    private fun handleMedia(sbn: StatusBarNotification, ctx: Context, pkg: String): Boolean {
        val n = sbn.notification ?: return false
        val extras = n.extras ?: return false
        @Suppress("DEPRECATION")
        val token = extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
        val isTransport = n.category == Notification.CATEGORY_TRANSPORT
        if (token == null && !isTransport) return false

        var title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        var artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        var playing = false
        var haveState = false
        if (token != null) {
            try {
                val mc = MediaController(ctx, token)
                val md: MediaMetadata? = mc.metadata
                val pb: PlaybackState? = mc.playbackState
                if (md != null) {
                    md.getString(MediaMetadata.METADATA_KEY_TITLE)?.let { if (it.isNotBlank()) title = it }
                    val artistKey = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    if (!artistKey.isNullOrBlank()) artist = artistKey
                }
                if (pb != null) {
                    playing = pb.state == PlaybackState.STATE_PLAYING
                    haveState = true
                }
            } catch (_: Exception) {
            }
        }

        // Transport actions = the notification's own action PendingIntents.
        val actions = HashMap<String, PendingIntent>()
        for (a in n.actions ?: emptyArray()) {
            val t = a.title?.toString()?.lowercase() ?: continue
            val pi = a.actionIntent ?: continue
            val key = when {
                t.contains("pause") -> "pause"
                t.contains("play") -> "play"
                t.contains("next") || t.contains("skip forward") || t.contains("forward") -> "next"
                t.contains("prev") || t.contains("previous") || t.contains("back") -> "prev"
                else -> null
            }
            if (key != null && !actions.containsKey(key)) actions[key] = pi
        }
        if (!haveState) {
            // No PlaybackState — infer from the offered actions.
            playing = actions.containsKey("pause") && !actions.containsKey("play")
        }

        val app = appLabel(ctx, pkg)
        val ts = System.currentTimeMillis()
        title = title.take(256)
        artist = artist.take(256)
        val snap = MediaSnapshot(sbn.key, pkg, app, title, artist, playing, ts, actions)
        media = snap

        // Only push when something actually changed (track / play state /
        // available actions). A media app re-posts its notification often.
        val key = "$pkg|$title|$artist|$playing|${actions.keys.sorted()}"
        if (key != lastMediaKey) {
            lastMediaKey = key
            MastermindService.instance?.sendMediaState(app, title, artist, playing, ts)
        }
        return true
    }

    private fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString().ifBlank { pkg }.take(64)
    } catch (_: Exception) {
        pkg.take(64)
    }
}
