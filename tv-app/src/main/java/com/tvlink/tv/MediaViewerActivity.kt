package com.tvlink.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.MediaController
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tvlink.tv.databinding.ActivityMediaViewerBinding
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class MediaViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_TYPE = "cast_type" // "image", "video", "mirror"
        const val EXTRA_URL = "cast_url"
        const val EXTRA_TITLE = "cast_title"
        const val EXTRA_MIME = "cast_mime"
        const val ACTION_STOP_CAST = "com.tvlink.tv.ACTION_STOP_CAST"

        fun launch(context: Context, type: String, url: String, title: String, mime: String) {
            val intent = Intent(context, MediaViewerActivity::class.java).apply {
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_MIME, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var binding: ActivityMediaViewerBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mirrorRunning = AtomicBoolean(false)
    private var mirrorThread: Thread? = null
    private var imageThread: Thread? = null
    private var surfaceReady = false
    private var pendingMirrorUrl: String? = null

    private val hideHudRunnable = Runnable {
        binding.hudTopBar.visibility = View.GONE
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_CAST) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.surfaceMirror.holder.addCallback(this)

        val filter = IntentFilter(ACTION_STOP_CAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stopReceiver, filter)
        }

        handleCastIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCastIntent(intent)
    }

    override fun onDestroy() {
        stopAllPlayback()
        mainHandler.removeCallbacks(hideHudRunnable)
        try {
            unregisterReceiver(stopReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finish()
            return true
        }
        showHudBriefly()
        return super.onKeyDown(keyCode, event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        pendingMirrorUrl?.let { url ->
            pendingMirrorUrl = null
            startMirrorStream(url)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    private fun stopAllPlayback() {
        mirrorRunning.set(false)
        mirrorThread?.interrupt()
        mirrorThread = null
        imageThread?.interrupt()
        imageThread = null
        pendingMirrorUrl = null
        try {
            if (binding.videoCastPlayer.isPlaying) {
                binding.videoCastPlayer.stopPlayback()
            }
        } catch (_: Exception) {
        }
    }

    private fun showHudBriefly() {
        binding.hudTopBar.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, 4500L)
    }

    private fun handleCastIntent(intent: Intent?) {
        if (intent == null) return
        val type = intent.getStringExtra(EXTRA_TYPE) ?: return
        val url = intent.getStringExtra(EXTRA_URL) ?: return
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Трансляция со смартфона" }
        val mime = intent.getStringExtra(EXTRA_MIME).orEmpty()

        stopAllPlayback()
        binding.tvCastTitle.text = title
        showHudBriefly()

        binding.surfaceMirror.visibility = View.GONE
        binding.ivCastPhoto.visibility = View.GONE
        binding.videoCastPlayer.visibility = View.GONE
        binding.pbCastLoading.visibility = View.VISIBLE

        when (type.lowercase()) {
            "image" -> {
                binding.ivCastPhoto.visibility = View.VISIBLE
                binding.tvCastStatus.text = "Фото · Назад — выход"
                loadPhotoFromUrl(url)
            }
            "video" -> {
                binding.videoCastPlayer.visibility = View.VISIBLE
                binding.tvCastStatus.text = "Видео по Wi-Fi · Назад — выход"
                playVideoFromUrl(url, mime)
            }
            "mirror" -> {
                binding.surfaceMirror.visibility = View.VISIBLE
                binding.tvCastStatus.text = "Подключение к экрану телефона..."
                if (surfaceReady) {
                    startMirrorStream(url)
                } else {
                    pendingMirrorUrl = url
                }
            }
            else -> finish()
        }
    }

    private fun loadPhotoFromUrl(urlStr: String) {
        imageThread = Thread {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 15000
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                mainHandler.post {
                    binding.pbCastLoading.visibility = View.GONE
                    if (bmp != null) {
                        binding.ivCastPhoto.setImageBitmap(bmp)
                    } else {
                        Toast.makeText(this, "Не удалось декодировать изображение", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    binding.pbCastLoading.visibility = View.GONE
                    Toast.makeText(this, "Ошибка загрузки фото: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.apply {
            name = "TVLink-CastPhoto"
            isDaemon = true
            start()
        }
    }

    private fun playVideoFromUrl(urlStr: String, mime: String) {
        val controller = MediaController(this)
        controller.setAnchorView(binding.videoCastPlayer)
        binding.videoCastPlayer.setMediaController(controller)
        binding.videoCastPlayer.setVideoURI(Uri.parse(urlStr))
        binding.videoCastPlayer.setOnPreparedListener { mp ->
            binding.pbCastLoading.visibility = View.GONE
            mp.isLooping = false
            binding.videoCastPlayer.start()
        }
        binding.videoCastPlayer.setOnCompletionListener {
            showHudBriefly()
            binding.tvCastStatus.text = "Воспроизведение завершено"
        }
        binding.videoCastPlayer.setOnErrorListener { _, _, _ ->
            binding.pbCastLoading.visibility = View.GONE
            // Fallback to external TV player (VLC, MX Player, Kodi, etc.) for MKV/HEVC/AC3
            try {
                val ext = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(urlStr), mime.ifBlank { "video/*" })
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(ext)
                finish()
            } catch (_: Exception) {
                Toast.makeText(this, "Формат видео не поддерживается встроенным плеером", Toast.LENGTH_LONG).show()
            }
            true
        }
    }

    private fun startMirrorStream(urlStr: String) {
        mirrorRunning.set(true)
        mirrorThread = Thread {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            var conn: HttpURLConnection? = null
            var frames = 0
            var fpsStart = System.currentTimeMillis()

            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    doInput = true
                }
                val input = BufferedInputStream(conn.inputStream, 131072)
                mainHandler.post {
                    binding.pbCastLoading.visibility = View.GONE
                    binding.tvCastStatus.text = "Экран смартфона · LIVE"
                    showHudBriefly()
                }

                while (mirrorRunning.get() && !Thread.currentThread().isInterrupted) {
                    val jpegBytes = readNextMjpegFrame(input) ?: break
                    val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: continue
                    drawBitmapToSurface(bmp, paint)
                    bmp.recycle()

                    frames++
                    val now = System.currentTimeMillis()
                    if (now - fpsStart >= 1500L) {
                        val fps = (frames * 1000L / (now - fpsStart).coerceAtLeast(1L)).toInt()
                        frames = 0
                        fpsStart = now
                        mainHandler.post {
                            binding.tvCastStatus.text = "LIVE · $fps FPS"
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
                if (mirrorRunning.getAndSet(false)) {
                    mainHandler.post {
                        Toast.makeText(this, "Трансляция экрана завершена", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
        }.apply {
            name = "TVLink-MirrorReceiver"
            isDaemon = true
            start()
        }
    }

    private fun readNextMjpegFrame(input: InputStream): ByteArray? {
        var contentLength = -1
        while (true) {
            val line = readAsciiLine(input) ?: return null
            val lower = line.lowercase()
            if (lower.startsWith("content-length:")) {
                contentLength = lower.substringAfter(':').trim().toIntOrNull() ?: -1
            } else if (line.isEmpty() && contentLength > 0) {
                break
            }
        }
        if (contentLength <= 0 || contentLength > 10 * 1024 * 1024) return null
        val buf = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(buf, read, contentLength - read)
            if (n <= 0) return null
            read += n
        }
        return buf
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(64)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun drawBitmapToSurface(bmp: Bitmap, paint: Paint) {
        if (!surfaceReady) return
        val holder = binding.surfaceMirror.holder
        val canvas = try {
            holder.lockCanvas()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val cw = canvas.width
            val ch = canvas.height
            canvas.drawColor(Color.BLACK)

            val scale = minOf(cw.toFloat() / bmp.width, ch.toFloat() / bmp.height)
            val dw = (bmp.width * scale).toInt()
            val dh = (bmp.height * scale).toInt()
            val left = (cw - dw) / 2
            val top = (ch - dh) / 2
            val dst = Rect(left, top, left + dw, top + dh)
            canvas.drawBitmap(bmp, null, dst, paint)
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
            }
        }
    }
}
