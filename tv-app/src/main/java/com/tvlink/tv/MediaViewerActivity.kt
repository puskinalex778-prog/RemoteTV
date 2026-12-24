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
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.tvlink.tv.databinding.ActivityMediaViewerBinding
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class MediaViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_TYPE = "cast_type" // "image", "video", "audio", "mirror"
        const val EXTRA_URL = "cast_url"
        const val EXTRA_AUDIO_URL = "cast_audio_url"
        const val EXTRA_TITLE = "cast_title"
        const val EXTRA_MIME = "cast_mime"
        const val ACTION_STOP_CAST = "com.tvlink.tv.ACTION_STOP_CAST"
        const val ACTION_CAST_CONTROL = "com.tvlink.tv.ACTION_CAST_CONTROL"
        const val EXTRA_CONTROL_CMD = "control_cmd"

        fun launch(
            context: Context,
            type: String,
            url: String,
            title: String,
            mime: String,
            audioUrl: String = ""
        ) {
            val intent = Intent(context, MediaViewerActivity::class.java).apply {
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_AUDIO_URL, audioUrl)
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
    private var audioMirrorThread: Thread? = null
    private var imageThread: Thread? = null
    private var exoPlayer: ExoPlayer? = null
    private var surfaceReady = false
    private var pendingMirrorUrl: String? = null
    private var pendingMirrorType: String = "mirror"
    private var pendingAudioUrl: String? = null
    private var h264Decoder: MediaCodec? = null

    private val hideHudRunnable = Runnable {
        binding.hudTopBar.visibility = View.GONE
    }

    private val castReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_STOP_CAST -> finish()
                ACTION_CAST_CONTROL -> {
                    val cmd = intent.getStringExtra(EXTRA_CONTROL_CMD) ?: return
                    handlePlaybackControl(cmd)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.surfaceMirror.holder.addCallback(this)

        val filter = IntentFilter().apply {
            addAction(ACTION_STOP_CAST)
            addAction(ACTION_CAST_CONTROL)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(castReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(castReceiver, filter)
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
            unregisterReceiver(castReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                finish()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (exoPlayer != null) {
                    handlePlaybackControl("play_pause")
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (exoPlayer != null) {
                    handlePlaybackControl("seek_fwd")
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (exoPlayer != null) {
                    handlePlaybackControl("seek_back")
                    return true
                }
            }
        }
        showHudBriefly()
        return super.onKeyDown(keyCode, event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        pendingMirrorUrl?.let { url ->
            val aUrl = pendingAudioUrl.orEmpty()
            val t = pendingMirrorType
            pendingMirrorUrl = null
            pendingAudioUrl = null
            if (t == "h264") {
                startH264MirrorStream(url, aUrl)
            } else {
                startMirrorStream(url, aUrl)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    private fun handlePlaybackControl(cmd: String) {
        val player = exoPlayer ?: return
        showHudBriefly()
        when (cmd.lowercase()) {
            "play_pause" -> {
                if (player.isPlaying) {
                    player.pause()
                    binding.tvCastStatus.text = "⏸ Пауза"
                } else {
                    player.play()
                    binding.tvCastStatus.text = "▶ Воспроизведение"
                }
            }
            "seek_fwd" -> {
                val target = (player.currentPosition + 10_000L).coerceAtMost(player.duration.coerceAtLeast(0L))
                player.seekTo(target)
                binding.tvCastStatus.text = "⏩ +10 сек"
            }
            "seek_back" -> {
                val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                player.seekTo(target)
                binding.tvCastStatus.text = "⏪ −10 сек"
            }
            "mute" -> {
                player.volume = if (player.volume > 0f) 0f else 1f
                binding.tvCastStatus.text = if (player.volume > 0f) "🔊 Звук вкл" else "🔇 Звук выкл"
            }
        }
    }

    private fun stopAllPlayback() {
        mirrorRunning.set(false)
        mirrorThread?.interrupt()
        mirrorThread = null
        audioMirrorThread?.interrupt()
        audioMirrorThread = null
        imageThread?.interrupt()
        imageThread = null
        pendingMirrorUrl = null
        pendingAudioUrl = null
        try {
            h264Decoder?.stop()
        } catch (_: Exception) {
        }
        try {
            h264Decoder?.release()
        } catch (_: Exception) {
        }
        h264Decoder = null
        try {
            binding.exoPlayerView.player = null
            exoPlayer?.release()
        } catch (_: Exception) {
        }
        exoPlayer = null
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
        val audioUrl = intent.getStringExtra(EXTRA_AUDIO_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Трансляция со смартфона" }
        val mime = intent.getStringExtra(EXTRA_MIME).orEmpty()

        stopAllPlayback()
        binding.tvCastTitle.text = title
        showHudBriefly()

        binding.surfaceMirror.visibility = View.GONE
        binding.ivCastPhoto.visibility = View.GONE
        binding.exoPlayerView.visibility = View.GONE
        binding.layoutMusicCard.visibility = View.GONE
        binding.pbCastLoading.visibility = View.VISIBLE

        when (type.lowercase()) {
            "image" -> {
                binding.ivCastPhoto.visibility = View.VISIBLE
                binding.tvCastStatus.text = "Фото · Назад — выход"
                loadPhotoFromUrl(url)
            }
            "video" -> {
                binding.exoPlayerView.visibility = View.VISIBLE
                binding.tvCastStatus.text = "Видео со звуком · ExoPlayer"
                playWithExoPlayer(url, mime, isAudioOnly = false, title = title)
            }
            "audio" -> {
                binding.exoPlayerView.visibility = View.VISIBLE
                binding.layoutMusicCard.visibility = View.VISIBLE
                binding.tvMusicTitle.text = title
                binding.tvMusicSub.text = "Звук со смартфона · Android TV"
                binding.tvCastStatus.text = "Музыка · ExoPlayer"
                playWithExoPlayer(url, mime, isAudioOnly = true, title = title)
            }
            "h264" -> {
                binding.surfaceMirror.visibility = View.VISIBLE
                binding.tvCastStatus.text = if (audioUrl.isNotBlank()) {
                    "Подключение H.264 60 FPS + 🔊 Звук..."
                } else {
                    "Подключение H.264 60 FPS..."
                }
                if (surfaceReady) {
                    startH264MirrorStream(url, audioUrl)
                } else {
                    pendingMirrorType = "h264"
                    pendingMirrorUrl = url
                    pendingAudioUrl = audioUrl
                }
            }
            "mirror" -> {
                binding.surfaceMirror.visibility = View.VISIBLE
                binding.tvCastStatus.text = if (audioUrl.isNotBlank()) {
                    "Подключение к экрану + звуку..."
                } else {
                    "Подключение к экрану телефона..."
                }
                if (surfaceReady) {
                    startMirrorStream(url, audioUrl)
                } else {
                    pendingMirrorType = "mirror"
                    pendingMirrorUrl = url
                    pendingAudioUrl = audioUrl
                }
            }
            else -> finish()
        }
    }

    private fun playWithExoPlayer(urlStr: String, mime: String, isAudioOnly: Boolean, title: String) {
        try {
            // Ensure TV media stream is not at 0 volume silently
            val audioMgr = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                Toast.makeText(this, "Звук ТВ на минимуме — прибавьте громкость", Toast.LENGTH_SHORT).show()
            }

            val m3AudioAttrs = Media3AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(if (isAudioOnly) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()

            val player = ExoPlayer.Builder(this)
                .setAudioAttributes(m3AudioAttrs, true)
                .setHandleAudioBecomingNoisy(true)
                .build()

            player.volume = 1.0f
            binding.exoPlayerView.player = player
            binding.exoPlayerView.useController = true
            exoPlayer = player

            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(urlStr))
            if (mime.isNotBlank() && mime != "application/octet-stream") {
                itemBuilder.setMimeType(mime)
            }

            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_READY -> {
                            binding.pbCastLoading.visibility = View.GONE
                            if (isAudioOnly) {
                                binding.tvMusicSub.text = "▶ Воспроизведение со звуком на ТВ"
                            }
                        }
                        Player.STATE_ENDED -> {
                            showHudBriefly()
                            binding.tvCastStatus.text = "Воспроизведение завершено"
                            if (isAudioOnly) {
                                binding.tvMusicSub.text = "Завершено"
                            }
                        }
                        Player.STATE_BUFFERING -> {
                            binding.pbCastLoading.visibility = View.VISIBLE
                        }
                        else -> {}
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    binding.pbCastLoading.visibility = View.GONE
                    // Fallback to external TV player (VLC, MX Player, Kodi, E-Televizor)
                    try {
                        val ext = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(Uri.parse(urlStr), mime.ifBlank { if (isAudioOnly) "audio/*" else "video/*" })
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(ext)
                        finish()
                    } catch (_: Exception) {
                        Toast.makeText(
                            this@MediaViewerActivity,
                            "Ошибка воспроизведения $title: ${error.localizedMessage}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })

            player.setMediaItem(itemBuilder.build())
            player.prepare()
            player.playWhenReady = true
        } catch (e: Exception) {
            binding.pbCastLoading.visibility = View.GONE
            Toast.makeText(this, "Не удалось запустить плеер: ${e.message}", Toast.LENGTH_LONG).show()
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

    private fun startH264MirrorStream(h264Url: String, audioUrlStr: String) {
        mirrorRunning.set(true)
        if (audioUrlStr.isNotBlank()) {
            startMirrorAudioReceiver(audioUrlStr)
        }

        val cleaned = h264Url.removePrefix("h264://")
        val host = cleaned.substringBefore(':')
        val port = cleaned.substringAfter(':', "45896").toIntOrNull() ?: 45896

        mirrorThread = Thread {
            var socket: Socket? = null
            var curW = 0
            var curH = 0
            var decoder: MediaCodec? = null
            var frames = 0
            var fpsStart = System.currentTimeMillis()
            val hasAudio = audioUrlStr.isNotBlank()
            val outInfo = MediaCodec.BufferInfo()

            fun adjustSurfaceAspect(w: Int, h: Int) {
                if (w <= 0 || h <= 0) return
                mainHandler.post {
                    val parent = binding.surfaceMirror.parent as? View ?: return@post
                    val pw = parent.width
                    val ph = parent.height
                    if (pw <= 0 || ph <= 0) return@post
                    val scale = minOf(pw.toFloat() / w, ph.toFloat() / h)
                    val lp = binding.surfaceMirror.layoutParams as FrameLayout.LayoutParams
                    lp.width = (w * scale).toInt()
                    lp.height = (h * scale).toInt()
                    lp.gravity = android.view.Gravity.CENTER
                    binding.surfaceMirror.layoutParams = lp
                }
            }

            fun initDecoder(w: Int, h: Int, csdData: ByteArray?) {
                try {
                    decoder?.stop()
                    decoder?.release()
                } catch (_: Exception) {
                }
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    if (csdData != null) {
                        setByteBuffer("csd-0", ByteBuffer.wrap(csdData))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
                val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                dec.configure(fmt, binding.surfaceMirror.holder.surface, null, 0)
                dec.start()
                decoder = dec
                h264Decoder = dec
                curW = w
                curH = h
                adjustSurfaceAspect(w, h)
            }

            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.receiveBufferSize = 256 * 1024
                socket.connect(InetSocketAddress(host, port), 5000)
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 131072))

                mainHandler.post {
                    binding.pbCastLoading.visibility = View.GONE
                    binding.tvCastStatus.text = if (hasAudio) "LIVE · H.264 + 🔊 Звук" else "LIVE · H.264"
                    showHudBriefly()
                }

                while (mirrorRunning.get() && !Thread.currentThread().isInterrupted) {
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val len = dis.readInt()
                    val flags = dis.readUnsignedByte()
                    if (len <= 0 || len > 8 * 1024 * 1024) break
                    val data = ByteArray(len)
                    dis.readFully(data)

                    val isConfig = (flags and 1) != 0
                    val isKey = (flags and 2) != 0

                    if (isConfig || decoder == null || w != curW || h != curH) {
                        if (isConfig) {
                            initDecoder(w, h, data)
                            continue
                        } else if (decoder == null) {
                            initDecoder(w, h, null)
                        }
                    }

                    val dec = decoder ?: continue
                    val inIdx = dec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(data)
                            val bufFlags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            dec.queueInputBuffer(inIdx, 0, data.size, System.nanoTime() / 1000L, bufFlags)
                        }
                    }

                    while (true) {
                        val outIdx = dec.dequeueOutputBuffer(outInfo, 0L)
                        if (outIdx >= 0) {
                            dec.releaseOutputBuffer(outIdx, true)
                            frames++
                        } else {
                            break
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - fpsStart >= 1500L) {
                        val fps = (frames * 1000L / (now - fpsStart).coerceAtLeast(1L)).toInt()
                        frames = 0
                        fpsStart = now
                        mainHandler.post {
                            binding.tvCastStatus.text = if (hasAudio) {
                                "H.264 · $fps FPS · 🔊 Звук"
                            } else {
                                "H.264 · $fps FPS"
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    decoder?.stop()
                    decoder?.release()
                } catch (_: Exception) {
                }
                if (h264Decoder === decoder) h264Decoder = null
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                // Reset SurfaceView back to match_parent for future casts
                mainHandler.post {
                    val lp = binding.surfaceMirror.layoutParams as FrameLayout.LayoutParams
                    lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                    lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                    binding.surfaceMirror.layoutParams = lp
                }
                if (mirrorRunning.getAndSet(false)) {
                    mainHandler.post {
                        Toast.makeText(this, "Трансляция H.264 завершена", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
        }.apply {
            name = "TVLink-H264Receiver"
            isDaemon = true
            start()
        }
    }

    private fun startMirrorStream(urlStr: String, audioUrlStr: String) {
        mirrorRunning.set(true)

        if (audioUrlStr.isNotBlank()) {
            startMirrorAudioReceiver(audioUrlStr)
        }

        mirrorThread = Thread {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            var conn: HttpURLConnection? = null
            var frames = 0
            var fpsStart = System.currentTimeMillis()
            val hasAudio = audioUrlStr.isNotBlank()

            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    doInput = true
                }
                val input = BufferedInputStream(conn.inputStream, 131072)
                mainHandler.post {
                    binding.pbCastLoading.visibility = View.GONE
                    binding.tvCastStatus.text = if (hasAudio) "LIVE · Экран + 🔊 Звук" else "LIVE · Экран"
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
                            binding.tvCastStatus.text = if (hasAudio) {
                                "LIVE · $fps FPS · 🔊 Звук"
                            } else {
                                "LIVE · $fps FPS"
                            }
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

    private fun startMirrorAudioReceiver(audioUrlStr: String) {
        audioMirrorThread = Thread {
            var conn: HttpURLConnection? = null
            var track: AudioTrack? = null
            try {
                val sampleRate = 44100
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                conn = (URL(audioUrlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    doInput = true
                }
                val input = BufferedInputStream(conn.inputStream, 32768)
                track.play()

                val buf = ByteArray(4096)
                while (mirrorRunning.get() && !Thread.currentThread().isInterrupted) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    track.write(buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }.apply {
            name = "TVLink-MirrorAudioReceiver"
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
