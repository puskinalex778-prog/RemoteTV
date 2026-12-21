package com.tvlink.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated MediaProjection ForegroundService compatible with:
 * - Huawei (EMUI / HarmonyOS)
 * - Samsung (One UI 5/6/7)
 * - Xiaomi (MIUI / HyperOS)
 * - Stock Android 7..15 (strict Android 14+ foregroundServiceType="mediaProjection" ordering)
 * Includes live system audio capture (Android 10+ AudioPlaybackCapture) for games & video!
 */
class ScreenMirrorService : Service() {

    companion object {
        const val ACTION_START = "com.tvlink.phone.MIRROR_START"
        const val ACTION_STOP = "com.tvlink.phone.MIRROR_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_ENABLE_AUDIO = "enable_audio"

        private const val CHANNEL_ID = "remotetv_screen_mirror"
        private const val NOTIF_ID = 2002

        private val _isMirroring = MutableStateFlow(false)
        val isMirroring: StateFlow<Boolean> = _isMirroring

        fun start(context: Context, resultCode: Int, data: Intent, quality: Int, enableAudio: Boolean) {
            val intent = Intent(context, ScreenMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_QUALITY, quality)
                putExtra(EXTRA_ENABLE_AUDIO, enableAudio)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenMirrorService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val audioRunning = AtomicBoolean(false)
    private var audioCaptureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private val processingFrame = AtomicBoolean(false)
    private var lastFrameMs = 0L
    private var currentQuality = 1
    private var captureWidth = 720
    private var captureHeight = 1280
    private var captureDpi = 240

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopMirroringAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirroringAndSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            // CRITICAL for Android 14+, Samsung One UI 6+, Huawei HarmonyOS:
            // Must enter foreground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION BEFORE getMediaProjection()!
            startForegroundMediaProjection()

            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            currentQuality = intent.getIntExtra(EXTRA_QUALITY, 1)
            val enableAudio = intent.getBooleanExtra(EXTRA_ENABLE_AUDIO, true)

            if (resultCode != Activity.RESULT_OK || resultData == null) {
                stopMirroringAndSelf()
                return START_NOT_STICKY
            }

            startCapture(resultCode, resultData, enableAudio)
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_isMirroring.value && mediaProjection != null) {
            recreateVirtualDisplay()
        }
    }

    override fun onDestroy() {
        cleanupCapture()
        super.onDestroy()
    }

    private fun startForegroundMediaProjection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Трансляция экрана на ТВ",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Показывает статус трансляции экрана смартфона на Android TV"
            }
            nm.createNotificationChannel(ch)
        }

        val stopIntent = Intent(this, ScreenMirrorService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            201,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            202,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_icon)
            .setContentTitle("Трансляция экрана на Android TV")
            .setContentText("Передача экрана и звука по Wi-Fi · Нажмите Стоп для завершения")
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(0, "⏹ Стоп", stopPi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent, enableAudio: Boolean) {
        cleanupCapture()

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteTV:MirrorLock").apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (_: Exception) {
            null
        }
        if (mp == null) {
            stopMirroringAndSelf()
            return
        }

        captureThread = HandlerThread("RemoteTV-ScreenCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        // CRITICAL on Android 14+: registerCallback MUST happen before createVirtualDisplay()
        mp.registerCallback(projectionCallback, captureHandler)
        mediaProjection = mp

        PhoneMediaServer.ensureStarted(applicationContext)
        PhoneMediaServer.setMirrorActive(true)
        _isMirroring.value = true

        recreateVirtualDisplay()

        val audioStarted = if (enableAudio) startAudioPlaybackCapture(mp) else false

        val phoneIp = TvClient.getLocalWifiIp()
        if (!phoneIp.isNullOrBlank() && TvClient.isConnected()) {
            val mirrorUrl = PhoneMediaServer.buildMirrorUrl(phoneIp)
            val audioUrl = if (audioStarted) PhoneMediaServer.buildMirrorAudioUrl(phoneIp) else ""
            val label = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            TvClient.sendCastMedia(
                type = "mirror",
                url = mirrorUrl,
                title = "Экран: $label",
                mime = "multipart/x-mixed-replace",
                audioUrl = audioUrl
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioPlaybackCapture(mp: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        return try {
            val sampleRate = 44100
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)

            val config = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return false
            }

            audioRecord = rec
            audioRunning.set(true)
            rec.startRecording()

            audioCaptureThread = Thread {
                val buf = ByteArray(4096)
                try {
                    while (audioRunning.get() && !Thread.currentThread().isInterrupted) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) {
                            PhoneMediaServer.pushMirrorAudio(buf.copyOf(n))
                        } else if (n < 0) {
                            break
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply {
                name = "RemoteTV-AudioCapture"
                isDaemon = true
                start()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun recreateVirtualDisplay() {
        val mp = mediaProjection ?: return
        val handler = captureHandler ?: return

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }

        computeTargetDimensions()

        val jpegQuality = when (currentQuality) {
            0 -> 58
            2 -> 80
            else -> 68
        }
        val minFrameIntervalMs = when (currentQuality) {
            0 -> 33L
            2 -> 45L
            else -> 36L
        }

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        val jpegOut = ByteArrayOutputStream(65536)

        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            val now = System.currentTimeMillis()
            if (now - lastFrameMs < minFrameIntervalMs || !processingFrame.compareAndSet(false, true)) {
                img.close()
                return@setOnImageAvailableListener
            }
            lastFrameMs = now

            try {
                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureWidth
                val paddedWidth = captureWidth + rowPadding / pixelStride

                val fullBmp = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
                fullBmp.copyPixelsFromBuffer(buffer)

                val finalBmp = if (paddedWidth != captureWidth) {
                    val cropped = Bitmap.createBitmap(fullBmp, 0, 0, captureWidth, captureHeight)
                    fullBmp.recycle()
                    cropped
                } else {
                    fullBmp
                }

                jpegOut.reset()
                finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOut)
                finalBmp.recycle()
                PhoneMediaServer.pushMirrorFrame(jpegOut.toByteArray())
            } catch (_: Exception) {
            } finally {
                img.close()
                processingFrame.set(false)
            }
        }, handler)

        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "RemoteTV-Mirror",
            captureWidth,
            captureHeight,
            captureDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun computeTargetDimensions() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var realW = 1080
        var realH = 1920
        var dpi = resources.displayMetrics.densityDpi.coerceIn(160, 480)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                realW = b.width().coerceAtLeast(320)
                realH = b.height().coerceAtLeast(320)
            } else {
                @Suppress("DEPRECATION")
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
                if (dm.widthPixels > 0) realW = dm.widthPixels
                if (dm.heightPixels > 0) realH = dm.heightPixels
                if (dm.densityDpi > 0) dpi = dm.densityDpi
            }
        } catch (_: Exception) {
        }

        val maxSide = when (currentQuality) {
            0 -> 720
            2 -> 1280
            else -> 960
        }

        val scale = minOf(1.0f, maxSide.toFloat() / maxOf(realW, realH).toFloat())
        captureWidth = ((realW * scale).toInt() and 3.inv()).coerceAtLeast(320)
        captureHeight = ((realH * scale).toInt() and 3.inv()).coerceAtLeast(320)
        captureDpi = (dpi * scale).toInt().coerceIn(120, 320)
    }

    private fun stopMirroringAndSelf() {
        val wasMirroring = _isMirroring.value
        _isMirroring.value = false
        if (wasMirroring && TvClient.isConnected()) {
            TvClient.sendCastStop()
        }
        cleanupCapture()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupCapture() {
        _isMirroring.value = false
        audioRunning.set(false)
        audioCaptureThread?.interrupt()
        audioCaptureThread = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        PhoneMediaServer.setMirrorActive(false)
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
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }
}
