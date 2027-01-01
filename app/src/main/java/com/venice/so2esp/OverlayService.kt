package com.venice.so2esp

import android.app.*
import android.content.Intent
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
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.io.File
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val TAG = "so2esp"
        private const val CH = "esp"
        private const val MODEL = "pose_landmarker_lite.task"
        private const val URL_M =
            "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task"
    }

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var landmarker: PoseLandmarker? = null
    private var overlay: EspView? = null
    private var wm: WindowManager? = null
    private var display: Display? = null
    private val busy = AtomicBoolean(false)
    private val frames = AtomicLong(0)
    private val worker = Executors.newSingleThreadExecutor()
    private val thread = HandlerThread("esp").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var modelBytes = 0L
    @Volatile private var lastPoses = 0
    @Volatile private var lastFrameAt = 0L
    @Volatile private var rot = 0
    @Volatile private var curW = 0
    @Volatile private var curH = 0

    private val rotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { handler.post { onRotation() } }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            try {
                if (System.currentTimeMillis() - lastFrameAt > 3000L) resurface(curW, curH)
            } catch (_: Throwable) {}
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> fail(e) }
    }

    private fun fail(t: Throwable) {
        Log.e(TAG, "fail", t)
        try {
            File(filesDir, "last.txt").writeText(
                t.javaClass.simpleName + ": " + t.message + "\n" +
                Log.getStackTraceString(t).take(600))
        } catch (_: Throwable) {}
        try { overlay?.setInfo("ERR " + (t.message ?: t.javaClass.simpleName)) } catch (_: Throwable) {}
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_START -> {
                try { startForeground() } catch (t: Throwable) { fail(t) }
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data != null) handler.post { boot(code, data) }
            }
        }
        return START_STICKY
    }

    private fun startForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(
                NotificationChannel(CH, "ESP", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("ESP работает")
            .addAction(0, "Стоп", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun stat() {
        overlay?.setInfo("m=$modelBytes f=${frames.get()} p=$lastPoses r=$rot")
    }

    private fun boot(code: Int, data: Intent) {
        try {
            wm = getSystemService(WindowManager::class.java)
            addOverlay()

            val file = File(filesDir, MODEL)
            if (!file.exists() || file.length() < 100000L) {
                try {
                    URL(URL_M).openStream().use { input ->
                        file.outputStream().use { input.copyTo(it) }
                    }
                } catch (t: Throwable) { fail(t) }
            }
            modelBytes = file.length()
            stat()
            if (modelBytes < 100000L) { overlay?.setInfo("MODEL FAIL m=$modelBytes"); return }

            try {
                landmarker = build(file)
            } catch (t: Throwable) { fail(t); return }
            overlay?.setInfo("model ok")

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data)
            if (p == null) { overlay?.setInfo("PROJ NULL"); return }
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)

            val dm = getSystemService(DisplayManager::class.java)
            display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            dm.registerDisplayListener(rotationListener, handler)

            startCapture()
            handler.postDelayed(watchdog, 2000L)
        } catch (t: Throwable) { fail(t) }
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4)
        r.setOnImageAvailableListener({ ir ->
            var img: Image? = null
            try {
                img = ir.acquireLatestImage()
            } catch (t: Throwable) {
                busy.set(false)
                return@setOnImageAvailableListener
            }
            val frame = img ?: return@setOnImageAvailableListener
            if (!busy.compareAndSet(false, true)) {
                frame.close()
                return@setOnImageAvailableListener
            }
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < 60L) {
                frame.close(); busy.set(false)
                return@setOnImageAvailableListener
            }
            lastFrameAt = now
            worker.execute {
                try {
                    val iw = frame.width
                    val ih = frame.height
                    val full = toBitmap(frame, iw, ih)

                    val cx = (iw * 0.15f).toInt()
                    val cw = (iw * 0.7f).toInt()
                    val cy = (ih * 0.18f).toInt()
                    val ch = (ih * 0.64f).toInt()
                    val crop = Bitmap.createBitmap(full, cx, cy, cw, ch)
                    full.recycle()

                    overlay?.cropLeft = cx.toFloat() / iw
                    overlay?.cropWidth = cw.toFloat() / iw
                    overlay?.cropTop = cy.toFloat() / ih
                    overlay?.cropHeight = ch.toFloat() / ih

                    frames.incrementAndGet()
                    landmarker?.detectAsync(BitmapImageBuilder(crop).build(), now)
                    crop.recycle()
                    stat()
                } catch (t: Throwable) { fail(t) }
                finally { busy.set(false); frame.close() }
            }
        }, handler)
        return r
    }

    private fun resurface(w: Int, h: Int) {
        val v = vd ?: return
        if (w <= 0 || h <= 0) return
        val old = reader
        val nr = newReader(w, h)
        reader = nr
        curW = w
        curH = h
        v.setSurface(nr.surface)
        lastFrameAt = System.currentTimeMillis()
        try { old?.close() } catch (_: Throwable) {}
        stat()
    }

    private fun startCapture() {
        try {
            val d = display ?: return
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(dm)
            rot = d.rotation
            val longSide = maxOf(dm.widthPixels, dm.heightPixels) / 2
            val shortSide = minOf(dm.widthPixels, dm.heightPixels) / 2
            curW = longSide
            curH = shortSide

            val r = newReader(longSide, shortSide)
            reader = r
            lastFrameAt = System.currentTimeMillis()

            vd = projection?.createVirtualDisplay("esp", longSide, shortSide, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
            stat()
        } catch (t: Throwable) { fail(t) }
    }

    private fun onRotation() {
        try {
            val d = display ?: return
            val nr = d.rotation
            if (nr == rot) return
            rot = nr

            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(dm)
            val w = if (nr == 0 || nr == 2) minOf(dm.widthPixels, dm.heightPixels) / 2
                    else maxOf(dm.widthPixels, dm.heightPixels) / 2
            val h = if (nr == 0 || nr == 2) maxOf(dm.widthPixels, dm.heightPixels) / 2
                    else minOf(dm.widthPixels, dm.heightPixels) / 2
            if (w == curW && h == curH) { stat(); return }
            resurface(w, h)
        } catch (t: Throwable) { fail(t) }
    }

    private fun build(file: File): PoseLandmarker {
        val opts = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder()
                .setModelAssetPath(file.absolutePath)
                .setDelegate(Delegate.GPU).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(8)
            .setMinPoseDetectionConfidence(0.2f)
            .setMinPosePresenceConfidence(0.2f)
            .setMinTrackingConfidence(0.2f)
            .setResultListener { r, _ ->
                lastPoses = r.landmarks().size
                overlay?.setPoses(r.landmarks())
                stat()
            }
            .setErrorListener { e -> Log.e(TAG, "mp", e) }
            .build()

        try {
            return PoseLandmarker.createFromOptions(this, opts)
        } catch (t: Throwable) {
            Log.e(TAG, "gpu fail", t)
        }

        val cpu = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(file.absolutePath).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(8)
            .setMinPoseDetectionConfidence(0.2f)
            .setResultListener { r, _ ->
                lastPoses = r.landmarks().size
                overlay?.setPoses(r.landmarks())
                stat()
            }
            .setErrorListener { e2 -> Log.e(TAG, "mp", e2) }
            .build()
        return PoseLandmarker.createFromOptions(this, cpu)
    }

    private fun addOverlay() {
        val v = EspView(this)
        overlay = v
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        wm?.addView(v, lp)
    }

    private fun toBitmap(img: Image, w: Int, h: Int): Bitmap {
        val plane = img.planes[0]
        val pad = plane.rowStride - plane.pixelStride * w
        val raw = Bitmap.createBitmap(w + pad / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(plane.buffer)
        val out = Bitmap.createBitmap(raw, 0, 0, w, h)
        raw.recycle()
        return out
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { reader?.close() } catch (_: Throwable) {}
        try { vd?.release() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        try { landmarker?.close() } catch (_: Throwable) {}
        overlay?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
        try {
            getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(rotationListener)
        } catch (_: Throwable) {}
        worker.shutdown()
        thread.quitSafely()
        super.onDestroy()
    }
}
