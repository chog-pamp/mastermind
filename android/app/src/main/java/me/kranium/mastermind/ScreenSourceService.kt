package me.kranium.mastermind

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream

// Task 3.5 (v0.18.0) — ScreenSourceService: the TARGET phone's screen source.
//
// The user grants the system "Start recording or casting" dialog ONCE per
// session (MainActivity → Settings → Share screen → createScreenCaptureIntent).
// The activity result starts this foreground service with the
// foregroundServiceType `mediaProjection` and a persistent notification.
//
// While a viewer is subscribed the hub sends `screen_watch {on:true}`; we
// capture ImageReader → Bitmap → JPEG at 2.5 fps (400 ms), quality ~60, scaled
// so the longest side is ≤1280 px and the shortest ≤720 px, and send
// `screen_frame {jpeg, w, h, ts}`. `screen_watch {on:false}` (last subscriber
// left) stops the capture loop — the MediaProjection/VirtualDisplay stay alive
// but idle so re-subscribing does not re-prompt the user. The user can stop the
// whole session from the notification or Settings → Stop screen sharing.
//
// Cap: MastermindService advertises `screen_src` while this service is ACTIVE
// (projection created and capture backend running) — that is what the hub's
// screen_sub gate checks. Starting/stopping triggers a reconnect so the new
// hello carries the cap (the hub only accepts hello before registration).
//
// minSdk 26; the mediaProjection FGS type + FOREGROUND_SERVICE_MEDIA_PROJECTION
// permission are API 29/34 concerns and guarded at runtime.
class ScreenSourceService : Service() {

    companion object {
        const val CHANNEL_ID = "screen-source"
        const val NOTIF_ID = 2
        const val ACTION_STOP = "me.kranium.mastermind.STOP_SCREEN_SOURCE"
        const val FRAME_INTERVAL_MS = 400L   // 2.5 fps
        const val JPEG_QUALITY = 60
        const val MAX_LONG_SIDE = 1280
        const val MAX_SHORT_SIDE = 720
        const val MAX_B64 = 300 * 1024       // hub's SCREEN_MAX_B64
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var instance: ScreenSourceService? = null
        @Volatile var watching: Boolean = false

        /** True while a MediaProjection capture session is actually running. */
        val isActive: Boolean get() = instance?.active == true

        /** Start the foreground capture service with the consent result. */
        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, ScreenSourceService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            watching = false
            ctx.stopService(Intent(ctx, ScreenSourceService::class.java))
        }

        /** Called by MastermindService on inbound `screen_watch`. */
        fun setWatch(on: Boolean) {
            watching = on
        }
    }

    @Volatile private var active = false
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var frameW = 0
    private var frameH = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // System/another app revoked the capture (or we called stop()).
            mainHandler.post { shutdown() }
        }
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                grabFrame()
            } catch (_: Exception) {
                // A bad frame must never kill the loop.
            }
            captureHandler?.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (_: Exception) {
            null
        }
        if (mp == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mp
        try {
            mp.registerCallback(projectionCallback, mainHandler)
        } catch (_: Exception) {
        }
        if (!setupCapture()) {
            shutdown()
            return START_NOT_STICKY
        }
        active = true
        watching = false // hub sends screen_watch {on:true} when a viewer subscribes
        captureHandler?.post(captureRunnable)
        // New cap must reach the hub: reconnect so hello advertises screen_src.
        MastermindService.refreshCaps(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        shutdown()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Screen sharing", NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Mastermind screen capture session" }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenSourceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Mastermind screen sharing")
            .setContentText("Your screen can be viewed while a device is watching")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /** Real display size → capture size (≤1280 long side, ≤720 short side). */
    private fun captureSize(): Pair<Int, Int> {
        val rw: Int
        val rh: Int
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            rw = b.width()
            rh = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            rw = dm.widthPixels
            rh = dm.heightPixels
        }
        val longSide = maxOf(rw, rh).toDouble()
        val shortSide = minOf(rw, rh).toDouble()
        var scale = 1.0
        if (longSide > MAX_LONG_SIDE) scale = minOf(scale, MAX_LONG_SIDE / longSide)
        if (shortSide * scale > MAX_SHORT_SIDE) scale = minOf(scale, MAX_SHORT_SIDE / shortSide)
        val w = ((rw * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val h = ((rh * scale).toInt() / 2 * 2).coerceAtLeast(2)
        return w to h
    }

    private fun setupCapture(): Boolean {
        return try {
            val (w, h) = captureSize()
            frameW = w
            frameH = h
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            val thread = HandlerThread("screen-source").also { it.start() }
            val handler = Handler(thread.looper)
            val vd = projection?.createVirtualDisplay(
                "mastermind-screen",
                w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            ) ?: return false
            imageReader = reader
            virtualDisplay = vd
            captureThread = thread
            captureHandler = handler
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Acquire the newest image, encode it (only while watched) and send. */
    private fun grabFrame() {
        val reader = imageReader ?: return
        val image: Image = reader.acquireLatestImage() ?: return
        try {
            if (!watching) return
            val svc = MastermindService.instance ?: return
            val w = image.width
            val h = image.height
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * w
            val paddedW = w + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val bmp = if (paddedW != w)
                Bitmap.createBitmap(padded, 0, 0, w, h) else padded
            val b64 = encodeJpeg(bmp) ?: return
            svc.sendScreenFrame(b64, w, h)
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    /** JPEG q60, stepping the quality down if the base64 would exceed the hub cap. */
    private fun encodeJpeg(bmp: Bitmap): String? {
        for (q in intArrayOf(JPEG_QUALITY, 45, 35)) {
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
            val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            if (b64.length <= MAX_B64) return b64
        }
        return null
    }

    private fun shutdown() {
        if (!active && projection == null && imageReader == null) return
        active = false
        watching = false
        captureHandler?.removeCallbacksAndMessages(null)
        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureHandler = null
        captureThread = null
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        val mp = projection
        projection = null
        try {
            mp?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mp?.stop()
        } catch (_: Exception) {
        }
        instance = null
        // Drop screen_src and let the hub know (reconnect with the new hello).
        try {
            MastermindService.refreshCaps(this)
        } catch (_: Exception) {
        }
        stopForeground(true)
    }
}
