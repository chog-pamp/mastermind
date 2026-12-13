package me.kranium.mastermind

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

// Task 2.2 — automatic clipboard PUSH to the fleet (v1.5 echo-loop guard).
//
// An accessibility service is the only sanctioned background path to READ the
// system clipboard on Android 10+ (no input focus needed). This service is
// deliberately minimal — canRetrieveWindowContent=false, incoming events are
// ignored — its ONLY job is a cheap 2 s poll:
//
//   while (connected to the hub && ConfigStore.clipboardAutoSync):
//       text = clipboardManager.primaryClip?.text
//       h    = MastermindService.clipHash(text)
//       if h != lastClipHash && h != lastSentHash → sendClip(text)
//
//   lastClipHash = hash of the last clip this device RECEIVED/APPLIED from
//                  the fleet (set by MastermindService's inbound handler)
//   lastSentHash = hash of the last clip this device PUSHED
//                  (set by MastermindService.sendClip)
//
// So: desktop-copy → phone-apply → the poll reads back what we just applied →
// silent; phone-push → rig-apply → the rig stays silent (same guard there).
// No ping-pong.
//
// The FIRST successful read only sets the baseline (lastSentHash = current
// clipboard) and never pushes: enabling the service or restarting the app
// process must not re-push whatever the user happened to have on the
// clipboard at that moment. A copy made AFTER the baseline is what syncs.
//
// Bridge to the WS layer is the MastermindService companion `instance` (same
// process, same app) — decoupled enough: the monitor knows nothing about the
// protocol, it only calls sendClip and reads status.
class ClipboardMonitor : AccessibilityService() {

    companion object {
        const val POLL_MS = 2_000L

        // v0.10.1: the running service instance — clipboard WRITES issued
        // from this context are exempt from the Android 13+ background-write
        // restriction (same exemption that lets us READ without focus).
        // MastermindService routes inbound fleet clips through here.
        @Volatile var instance: ClipboardMonitor? = null

        /** Is THIS app's accessibility service enabled by the user? */
        fun isEnabled(ctx: Context): Boolean = try {
            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as android.view.accessibility.AccessibilityManager
            am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).any { it.resolveInfo?.serviceInfo?.packageName == ctx.packageName }
        } catch (_: Exception) {
            false
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var baselineSet = false

    private val poll = object : Runnable {
        override fun run() {
            try {
                pollOnce()
            } finally {
                handler.postDelayed(this, POLL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        baselineSet = false // fresh service session → re-baseline
        handler.postDelayed(poll, POLL_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        instance = null
        super.onDestroy()
    }

    // Events are ignored — the config only keeps the service resident.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun pollOnce() {
        // Only while the toggle is ON and the WS session is actually online —
        // the accessibility service itself just keeps the clipboard readable.
        if (!ConfigStore.clipboardAutoSync(this)) return
        val svc = MastermindService.instance ?: return
        if (!MastermindService.status.startsWith("online")) return
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cb.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) return
        val h = MastermindService.clipHash(text)
        if (!baselineSet) {
            baselineSet = true
            MastermindService.lastSentHash = h // baseline only, never push
            return
        }
        if (h != MastermindService.lastClipHash && h != MastermindService.lastSentHash) {
            svc.sendClip(text)
        }
    }
}
