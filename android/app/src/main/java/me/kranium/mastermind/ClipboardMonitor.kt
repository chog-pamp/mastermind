package me.kranium.mastermind

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
        // v0.17.0: stay safely under the hub's 2 MB decoded image cap.
        const val MAX_IMAGE_BYTES = 1_900_000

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
        // v0.18.0 (Task 3.5): advertise `input_sink` now that gestures work.
        MastermindService.refreshCaps(this)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        instance = null
        super.onDestroy()
        // v0.18.0: drop `input_sink` from the next hello.
        MastermindService.refreshCaps(this)
    }

    // --- v0.18.0 (Task 3.5): INPUT SINK — remote gestures for the phone --------
    // MastermindService routes inbound `input_evt` here. All calls hop to the
    // main looper (dispatchGesture / performGlobalAction require it) and report
    // through onResult(ok, error) exactly once.
    //
    // Absolute coordinates are in the TARGET's frame space; the caller (viewer)
    // maps from the displayed image, and Android clamps to the real display.

    /** Tap (60 ms) or long-press (700 ms) at absolute x/y. */
    fun dispatchTap(x: Int, y: Int, durationMs: Long, onResult: (Boolean, String?) -> Unit) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatchPath(path, durationMs, onResult)
    }

    /** Swipe from (x1,y1) to (x2,y2) over `ms` milliseconds. */
    fun dispatchSwipe(
        x1: Int, y1: Int, x2: Int, y2: Int, ms: Long, onResult: (Boolean, String?) -> Unit
    ) {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        dispatchPath(path, ms, onResult)
    }

    private fun dispatchPath(path: Path, durationMs: Long, onResult: (Boolean, String?) -> Unit) {
        val stroke = GestureDescription.StrokeDescription(
            path, 0L, durationMs.coerceIn(20L, 10_000L)
        )
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        handler.post {
            val accepted = try {
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onResult(true, null)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onResult(false, "gesture cancelled")
                    }
                }, handler)
            } catch (_: Exception) {
                false
            }
            if (!accepted) onResult(false, "gesture dispatch refused")
        }
    }

    /** GLOBAL_ACTION_BACK / HOME / RECENTS. */
    fun performGlobal(action: String, onResult: (Boolean, String?) -> Unit) {
        val code = when (action) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> {
                onResult(false, "unknown global action")
                return
            }
        }
        handler.post {
            val ok = try {
                performGlobalAction(code)
            } catch (_: Exception) {
                false
            }
            onResult(ok, if (ok) null else "global action refused")
        }
    }

    /**
     * Type into the focused input field via ACTION_SET_TEXT. Fallback when the
     * node refuses SET_TEXT: put the text on the clipboard and ACTION_PASTE on
     * the same focused node (still needs the accessibility service — no
     * background clipboard restriction here).
     */
    fun setText(text: String, onResult: (Boolean, String?) -> Unit) {
        handler.post {
            val node = try {
                rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Exception) {
                null
            }
            if (node == null) {
                onResult(false, "no focused input field")
                return@post
            }
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                )
            }
            val ok = try {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
            if (ok) {
                onResult(true, null)
                return@post
            }
            val pasted = try {
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("mastermind", text))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
                false
            }
            onResult(pasted, if (pasted) null else "text input failed")
        }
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
        val primary = cb.primaryClip ?: return
        val item = primary.getItemAt(0) ?: return

        // v0.17.0 (Task 3.4): an image clip (image/* in the description, or a
        // content URI item). Read the bytes, base64 them (recompressing if the
        // image is over the size guard), and push as an image clip. The hash
        // is over the base64 string — the same convention as inbound image
        // clips, so the echo-loop guard holds.
        val isImage = (0 until primary.description.mimeTypeCount).any {
            primary.description.getMimeType(it).startsWith("image/")
        }
        if (isImage) {
            val b64 = readImageBase64(item) ?: return
            val h = MastermindService.clipHash(b64)
            if (!baselineSet) {
                baselineSet = true
                MastermindService.lastSentHash = h
                return
            }
            if (h != MastermindService.lastClipHash && h != MastermindService.lastSentHash) {
                svc.sendClipImage(b64)
            }
            return
        }

        val text = item.coerceToText(this)?.toString().orEmpty()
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

    /** Read a clipboard image item → base64 (PNG/JPEG), or null. */
    private fun readImageBase64(item: ClipData.Item): String? {
        val uri = item.uri ?: return null
        val raw = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } ?: return null
        if (raw.isEmpty()) return null
        var out = raw
        if (out.size > MAX_IMAGE_BYTES) {
            out = downscale(raw) ?: return null
        }
        if (out.size > MAX_IMAGE_BYTES) return null
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    /** Decode → sample down to ≤1600 px → JPEG-compress until under the guard. */
    private fun downscale(raw: ByteArray): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(
                raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            for (q in intArrayOf(80, 60, 45, 30)) {
                val bos = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, bos)
                val bytes = bos.toByteArray()
                if (bytes.size <= MAX_IMAGE_BYTES) return bytes
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
