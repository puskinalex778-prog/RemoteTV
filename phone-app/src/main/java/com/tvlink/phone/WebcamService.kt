package com.tvlink.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Size
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class WebcamState(
    val active: Boolean = false,
    val useFrontCamera: Boolean = false,
    val torchOn: Boolean = false,
    val micEnabled: Boolean = false,
    val viewUrl: String = "",
    val streamUrl: String = ""
)

/**
 * Turns the Android phone into a Wi-Fi Webcam (Camera2 + optional Microphone):
 * - Streams live MJPEG to Android TV (MediaViewerActivity) AND PC Browser / OBS Studio
 * - Supports live front/back camera switching and rear torch/flashlight
 * - Compatible with Android 14/15, Samsung One UI, Huawei EMUI/HarmonyOS
 */
class WebcamService : Service() {

    companion object {
        const val ACTION_START = "com.tvlink.phone.WEBCAM_START"
        const val ACTION_STOP = "com.tvlink.phone.WEBCAM_STOP"
        const val ACTION_SWITCH_CAMERA = "com.tvlink.phone.WEBCAM_SWITCH"
        const val ACTION_TOGGLE_TORCH = "com.tvlink.phone.WEBCAM_TORCH"
        const val ACTION_CAST_TO_TV = "com.tvlink.phone.WEBCAM_CAST_TV"

        const val EXTRA_FRONT = "front"
        const val EXTRA_MIC = "mic"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_AUTO_CAST_TV = "auto_cast_tv"

        private const val CHANNEL_ID = "remotetv_webcam"
        private const val NOTIF_ID = 2004

        private val _state = MutableStateFlow(WebcamState())
        val state: StateFlow<WebcamState> = _state

        fun start(
            context: Context,
            frontCamera: Boolean,
            enableMic: Boolean,
            quality: Int,
            autoCastToTv: Boolean
        ) {
            val intent = Intent(context, WebcamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FRONT, frontCamera)
                putExtra(EXTRA_MIC, enableMic)
                putExtra(EXTRA_QUALITY, quality)
                putExtra(EXTRA_AUTO_CAST_TV, autoCastToTv)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, WebcamService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun switchCamera(context: Context) {
            val intent = Intent(context, WebcamService::class.java).apply {
                action = ACTION_SWITCH_CAMERA
            }
            context.startService(intent)
        }

        fun toggleTorch(context: Context) {
            val intent = Intent(context, WebcamService::class.java).apply {
                action = ACTION_TOGGLE_TORCH
            }
            context.startService(intent)
        }

        fun castToTv(context: Context) {
            val intent = Intent(context, WebcamService::class.java).apply {
                action = ACTION_CAST_TO_TV
            }
            context.startService(intent)
        }
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private val processingFrame = AtomicBoolean(false)
    private var lastFrameMs = 0L

    private var useFront = false
    private var torchEnabled = false
    private var micEnabled = false
    private var qualityLevel = 1
    private var sensorOrientation = 90
    private var currentRequestBuilder: CaptureRequest.Builder? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWebcamAndSelf()
                return START_NOT_STICKY
            }
            ACTION_SWITCH_CAMERA -> {
                if (_state.value.active) {
                    useFront = !useFront
                    torchEnabled = false
                    updateStateObject()
                    reopenCamera()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_TORCH -> {
                if (_state.value.active && !useFront) {
                    torchEnabled = !torchEnabled
                    applyTorchMode()
                    updateStateObject()
                }
                return START_NOT_STICKY
            }
            ACTION_CAST_TO_TV -> {
                if (_state.value.active) {
                    notifyTvToOpenWebcam()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                // Stop screen mirroring if active since both share PhoneMediaServer live stream
                if (ScreenMirrorService.isMirroring.value) {
                    ScreenMirrorService.stop(applicationContext)
                }

                useFront = intent.getBooleanExtra(EXTRA_FRONT, false)
                val wantMic = intent.getBooleanExtra(EXTRA_MIC, false)
                qualityLevel = intent.getIntExtra(EXTRA_QUALITY, 1)
                val autoCast = intent.getBooleanExtra(EXTRA_AUTO_CAST_TV, true)
                torchEnabled = false

                val hasCamPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                if (!hasCamPerm) {
                    stopWebcamAndSelf()
                    return START_NOT_STICKY
                }
                val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                micEnabled = wantMic && hasMicPerm

                startForegroundWebcam(micEnabled)
                startWebcamPipeline(autoCast)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupAll()
        super.onDestroy()
    }

    private fun startForegroundWebcam(withMic: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Веб-камера Wi-Fi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Показывает статус Wi-Fi веб-камеры для Android TV и ПК"
            }
            nm.createNotificationChannel(ch)
        }

        val stopIntent = Intent(this, WebcamService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            401,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            402,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val phoneIp = TvClient.getLocalWifiIp() ?: "Wi-Fi"
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_icon)
            .setContentTitle("📷 Веб-камера Wi-Fi активна")
            .setContentText("http://$phoneIp:45895/ · Нажмите Стоп для завершения")
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(0, "⏹ Стоп", stopPi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fgsType = if (withMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(NOTIF_ID, notif, fgsType)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startWebcamPipeline(autoCastToTv: Boolean) {
        cleanupCameraOnly()
        stopMicCapture()

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteTV:WebcamLock").apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }

        cameraThread = HandlerThread("RemoteTV-Webcam").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)

        PhoneMediaServer.ensureStarted(applicationContext)
        PhoneMediaServer.setMirrorActive(true)

        if (micEnabled) {
            startMicCapture()
        }

        updateStateObject(active = true)
        reopenCamera()

        if (autoCastToTv && TvClient.isConnected()) {
            notifyTvToOpenWebcam()
        }
    }

    private fun updateStateObject(active: Boolean = true) {
        val ip = TvClient.getLocalWifiIp().orEmpty()
        _state.value = WebcamState(
            active = active,
            useFrontCamera = useFront,
            torchOn = torchEnabled,
            micEnabled = micEnabled,
            viewUrl = if (ip.isNotBlank()) PhoneMediaServer.buildWebcamViewUrl(ip) else "",
            streamUrl = if (ip.isNotBlank()) PhoneMediaServer.buildWebcamStreamUrl(ip) else ""
        )
    }

    private fun notifyTvToOpenWebcam() {
        val phoneIp = TvClient.getLocalWifiIp() ?: return
        if (!TvClient.isConnected()) return
        val videoUrl = PhoneMediaServer.buildWebcamStreamUrl(phoneIp)
        val audioUrl = if (micEnabled) PhoneMediaServer.buildWebcamAudioUrl(phoneIp) else ""
        val label = "📷 Веб-камера: ${Build.MODEL}"
        TvClient.sendCastMedia(
            type = "mirror",
            url = videoUrl,
            title = label,
            mime = "multipart/x-mixed-replace",
            audioUrl = audioUrl
        )
    }

    @SuppressLint("MissingPermission")
    private fun reopenCamera() {
        cleanupCameraOnly()
        val handler = cameraHandler ?: return

        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val desiredFacing = if (useFront) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }

            var selectedId: String? = null
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == desiredFacing) {
                    selectedId = id
                    break
                }
            }
            if (selectedId == null) {
                selectedId = manager.cameraIdList.firstOrNull() ?: return
            }

            val chars = manager.getCameraCharacteristics(selectedId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
            val targetMax = when (qualityLevel) {
                0 -> 640
                2 -> 1280
                else -> 960
            }
            val chosenSize = chooseBestSize(sizes, targetMax)

            val jpegQuality = when (qualityLevel) {
                0 -> 62
                2 -> 82
                else -> 72
            }
            val minFrameIntervalMs = when (qualityLevel) {
                0 -> 35L
                2 -> 50L
                else -> 40L
            }

            val reader = ImageReader.newInstance(chosenSize.width, chosenSize.height, ImageFormat.YUV_420_888, 2)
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
                    val jpegBytes = yuvImageToRotatedJpeg(img, sensorOrientation, useFront, jpegQuality)
                    if (jpegBytes != null) {
                        PhoneMediaServer.pushMirrorFrame(jpegBytes)
                    }
                } catch (_: Exception) {
                } finally {
                    img.close()
                    processingFrame.set(false)
                }
            }, handler)
            imageReader = reader

            manager.openCamera(selectedId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession(camera, reader, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    private fun createCaptureSession(camera: CameraDevice, reader: ImageReader, handler: Handler) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (torchEnabled && !useFront) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
            }
            currentRequestBuilder = builder

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, handler)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                handler
            )
        } catch (_: Exception) {
        }
    }

    private fun applyTorchMode() {
        val session = captureSession ?: return
        val builder = currentRequestBuilder ?: return
        val handler = cameraHandler ?: return
        try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled && !useFront) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    private fun chooseBestSize(sizes: Array<Size>, maxSide: Int): Size {
        val valid = sizes.filter { maxOf(it.width, it.height) <= maxSide && minOf(it.width, it.height) >= 240 }
        if (valid.isNotEmpty()) {
            return valid.maxByOrNull { it.width * it.height } ?: valid.first()
        }
        return sizes.minByOrNull { it.width * it.height } ?: Size(640, 480)
    }

    private fun yuvImageToRotatedJpeg(
        image: Image,
        rotationDeg: Int,
        mirrorHorizontal: Boolean,
        quality: Int
    ): ByteArray? {
        val w = image.width
        val h = image.height
        val nv21 = yuv420888ToNv21(image) ?: return null

        val rawJpegOut = ByteArrayOutputStream(65536)
        val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        yuv.compressToJpeg(Rect(0, 0, w, h), quality, rawJpegOut)
        val rawBytes = rawJpegOut.toByteArray()

        if (rotationDeg == 0 && !mirrorHorizontal) {
            return rawBytes
        }

        val src = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        val matrix = Matrix().apply {
            postRotate(rotationDeg.toFloat())
            if (mirrorHorizontal) {
                postScale(-1f, 1f)
            }
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, false)
        src.recycle()

        val finalOut = ByteArrayOutputStream(65536)
        rotated.compress(Bitmap.CompressFormat.JPEG, quality, finalOut)
        rotated.recycle()
        return finalOut.toByteArray()
    }

    private fun yuv420888ToNv21(image: Image): ByteArray? {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val uvSize = w * h / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var outPos = 0
        for (row in 0 until h) {
            val rowStart = row * yRowStride
            if (yPixelStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(nv21, outPos, w)
                outPos += w
            } else {
                for (col in 0 until w) {
                    nv21[outPos++] = yBuf.get(rowStart + col * yPixelStride)
                }
            }
        }

        val chromaH = h / 2
        val chromaW = w / 2
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        for (row in 0 until chromaH) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until chromaW) {
                nv21[outPos++] = vBuf.get(vRowStart + col * vPixelStride)
                nv21[outPos++] = uBuf.get(uRowStart + col * uPixelStride)
            }
        }
        return nv21
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture() {
        stopMicCapture()
        try {
            val sampleRate = 44100
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }
            audioRecord = rec
            micRunning.set(true)
            rec.startRecording()

            micThread = Thread {
                val monoBuf = ByteArray(2048)
                try {
                    while (micRunning.get() && !Thread.currentThread().isInterrupted) {
                        val n = rec.read(monoBuf, 0, monoBuf.size)
                        if (n > 1) {
                            // Duplicate 16-bit mono samples to stereo L/R so TV AudioTrack plays smoothly
                            val stereo = ByteArray(n * 2)
                            var i = 0
                            var j = 0
                            while (i + 1 < n) {
                                val lo = monoBuf[i]
                                val hi = monoBuf[i + 1]
                                stereo[j] = lo
                                stereo[j + 1] = hi
                                stereo[j + 2] = lo
                                stereo[j + 3] = hi
                                i += 2
                                j += 4
                            }
                            PhoneMediaServer.pushMirrorAudio(stereo)
                        } else if (n < 0) {
                            break
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply {
                name = "RemoteTV-WebcamMic"
                isDaemon = true
                start()
            }
        } catch (_: Exception) {
        }
    }

    private fun stopMicCapture() {
        micRunning.set(false)
        micThread?.interrupt()
        micThread = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    private fun cleanupCameraOnly() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        currentRequestBuilder = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
    }

    private fun stopWebcamAndSelf() {
        val wasActive = _state.value.active
        _state.value = WebcamState(active = false)
        if (wasActive && TvClient.isConnected()) {
            TvClient.sendCastStop()
        }
        cleanupAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupAll() {
        _state.value = WebcamState(active = false)
        stopMicCapture()
        cleanupCameraOnly()
        PhoneMediaServer.setMirrorActive(false)
        try {
            cameraThread?.quitSafely()
        } catch (_: Exception) {
        }
        cameraThread = null
        cameraHandler = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }
}
