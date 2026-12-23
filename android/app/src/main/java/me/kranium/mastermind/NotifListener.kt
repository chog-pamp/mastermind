package me.kranium.mastermind

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.UUID

// Task 3.1 (v0.14.0) — notification mirror SOURCE.
//
// A NotificationListenerService the user grants in Settings → Notifications →
// Device & app notifications (Notification access). Every posted notification
// that passes the filters below is pushed to the hub as a v1.8 `notify_evt`
// frame over the MastermindService WS session; the hub stores it and fans it
// out to the other online devices (which show it as a system notification).
//
// Filters: own package skipped; ongoing / foreground-service notifications
// skipped; channels below IMPORTANCE_DEFAULT (low/min) skipped; dedupe on
// package+title+text+postTime; at most 10 pushes per rolling minute. Nothing
// is sent while the SETTINGS "Mirror notifications" toggle is off, and nothing
// is queued offline (notifications are ephemeral by nature).
class NotifListener : NotificationListenerService() {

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
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val ctx = applicationContext
        if (!ConfigStore.notificationsMirror(ctx)) return
        val pkg = sbn.packageName ?: return
        if (pkg == ctx.packageName) return // never mirror our own notifications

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

    private fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString().ifBlank { pkg }.take(64)
    } catch (_: Exception) {
        pkg.take(64)
    }
}
