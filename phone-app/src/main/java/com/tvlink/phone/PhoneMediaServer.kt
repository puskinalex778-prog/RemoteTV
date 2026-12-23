package com.tvlink.phone

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tvlink.shared.TvLinkProtocol
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight local HTTP server running on the phone (port 45895) to:
 * 1) Stream photos & videos directly to Android TV without copying (with HTTP 206 Range seeking)
 * 2) Stream live MJPEG screen mirroring frames to Android TV
 */
object PhoneMediaServer {

    private const val BOUNDARY = "tvlinkframe"

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentMediaUri: Uri? = null

    @Volatile
    private var currentMediaMime: String = "application/octet-stream"

    @Volatile
    private var currentMediaLength: Long = -1L

    private val frameLock = Object()

    @Volatile
    private var latestJpegFrame: ByteArray? = null

    private val frameSeq = AtomicLong(0L)

    @Volatile
    private var mirrorActive: Boolean = false

    private val audioQueue = ArrayBlockingQueue<ByteArray>(20)

    fun ensureStarted(context: Context): Boolean {
        appContext = context.applicationContext
        if (running.get()) return true
        if (!running.compareAndSet(false, true)) return true

        workers = Executors.newCachedThreadPool()
        acceptThread = Thread {
            try {
                val ss = ServerSocket(TvLinkProtocol.PHONE_CAST_PORT)
                ss.reuseAddress = true
                serverSocket = ss
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    workers?.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                running.set(false)
            }
        }.apply {
            name = "PhoneMediaServer-Accept"
            isDaemon = true
            start()
        }
        return true
    }

    fun setMediaToServe(context: Context, uri: Uri, fallbackMime: String): Triple<String, String, Long> {
        ensureStarted(context)
        val resolver = context.contentResolver
        var name = "media_${System.currentTimeMillis()}"
        var size = -1L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) c.getString(ni)?.let { if (it.isNotBlank()) name = it }
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {
        }
        if (size < 0L) {
            try {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0L) size = afd.length
                }
            } catch (_: Exception) {
            }
        }
        val mime = resolver.getType(uri)?.takeIf { it.isNotBlank() }
            ?: TvLinkProtocol.guessMimeType(name).takeIf { it != "application/octet-stream" }
            ?: fallbackMime

        currentMediaUri = uri
        currentMediaMime = mime
        currentMediaLength = size
        return Triple(name, mime, size)
    }

    fun setMirrorActive(active: Boolean) {
        mirrorActive = active
        audioQueue.clear()
        if (!active) {
            synchronized(frameLock) {
                latestJpegFrame = null
                frameLock.notifyAll()
            }
        }
    }

    fun pushMirrorFrame(jpegBytes: ByteArray) {
        synchronized(frameLock) {
            latestJpegFrame = jpegBytes
            frameSeq.incrementAndGet()
            frameLock.notifyAll()
        }
    }

    fun pushMirrorAudio(pcmChunk: ByteArray) {
        if (!mirrorActive) return
        while (!audioQueue.offer(pcmChunk)) {
            audioQueue.poll() // drop oldest chunk to keep audio latency near zero
        }
    }

    fun buildMediaUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/media?t=${System.currentTimeMillis()}"

    fun buildMirrorUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/mirror?t=${System.currentTimeMillis()}"

    fun buildMirrorAudioUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/mirror-audio?t=${System.currentTimeMillis()}"

    fun buildWebcamViewUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/"

    fun buildWebcamStreamUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/webcam"

    fun buildWebcamAudioUrl(phoneIp: String): String =
        "http://$phoneIp:${TvLinkProtocol.PHONE_CAST_PORT}/webcam-audio?t=${System.currentTimeMillis()}"

    fun stop() {
        running.set(false)
        setMirrorActive(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val path = parts[1].substringBefore('?')

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            when (path) {
                "/", "/view" -> serveWebcamHtmlPage(output)
                "/media" -> serveMedia(headers, output)
                "/mirror", "/webcam" -> serveMirrorStream(socket, output)
                "/mirror-audio", "/webcam-audio" -> serveMirrorAudioStream(socket, output)
                else -> {
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun serveWebcamHtmlPage(output: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>RemoteTV — Веб-камера Wi-Fi</title>
              <style>
                * { box-sizing: border-box; margin: 0; padding: 0; }
                body { background: #0b0f17; color: #f8fafc; font-family: system-ui, -apple-system, sans-serif; display: flex; flex-direction: column; height: 100vh; }
                header { display: flex; align-items: center; justify-content: space-between; padding: 12px 18px; background: #141b26; border-bottom: 1px solid #293548; }
                .badge { color: #22c55e; font-weight: 700; font-size: 13px; }
                .hint { color: #94a3b8; font-size: 12px; }
                main { flex: 1; display: flex; align-items: center; justify-content: center; overflow: hidden; background: #000; }
                img { max-width: 100%; max-height: 100%; object-fit: contain; }
                button { background: #2563eb; color: #fff; border: 0; border-radius: 8px; padding: 7px 14px; font-weight: 600; cursor: pointer; }
              </style>
            </head>
            <body>
              <header>
                <div>
                  <span class="badge">● LIVE — RemoteTV Веб-камера Wi-Fi</span>
                  <div class="hint">Для OBS Studio используйте Media/Browser Source: <code>/webcam</code></div>
                </div>
                <button onclick="document.documentElement.requestFullscreen && document.documentElement.requestFullscreen()">На весь экран</button>
              </header>
              <main>
                <img src="/webcam" alt="Wi-Fi Webcam Stream" />
              </main>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${html.size}\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(html)
        output.flush()
    }

    private fun serveMedia(headers: Map<String, String>, output: OutputStream) {
        val ctx = appContext ?: return
        val uri = currentMediaUri ?: run {
            output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
            return
        }

        val totalLen = currentMediaLength
        val mime = currentMediaMime
        val rangeHeader = headers["range"]

        var start = 0L
        var end = if (totalLen > 0) totalLen - 1 else -1L
        var partial = false

        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val sStr = spec.substring(0, dash).trim()
                val eStr = spec.substring(dash + 1).trim()
                start = sStr.toLongOrNull() ?: 0L
                end = eStr.toLongOrNull()?.coerceAtMost(totalLen - 1) ?: (totalLen - 1)
                if (start in 0..end) {
                    partial = true
                }
            }
        }

        val ins = ctx.contentResolver.openInputStream(uri) ?: return
        ins.use { stream ->
            if (start > 0L) {
                var skipped = 0L
                val skipBuf = ByteArray(16384)
                while (skipped < start) {
                    val s = stream.skip(start - skipped)
                    if (s > 0) {
                        skipped += s
                    } else {
                        val n = stream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), start - skipped).toInt())
                        if (n <= 0) break
                        skipped += n
                    }
                }
            }

            val contentLen = if (totalLen > 0) (end - start + 1) else -1L
            val respHeader = buildString {
                if (partial) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (contentLen >= 0) {
                    append("Content-Length: $contentLen\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(respHeader.toByteArray(Charsets.US_ASCII))

            val buf = ByteArray(65536)
            var remaining = if (contentLen >= 0) contentLen else Long.MAX_VALUE
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = stream.read(buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                if (contentLen >= 0) remaining -= n
            }
            output.flush()
        }
    }

    private fun serveMirrorStream(socket: Socket, output: OutputStream) {
        socket.soTimeout = 0
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n")
            append("Cache-Control: no-cache, no-store, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.flush()

        var lastSentSeq = -1L
        while (running.get() && mirrorActive && !socket.isClosed) {
            var frame: ByteArray?
            synchronized(frameLock) {
                while (running.get() && mirrorActive && frameSeq.get() == lastSentSeq) {
                    try {
                        frameLock.wait(1000L)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                frame = latestJpegFrame
                lastSentSeq = frameSeq.get()
            }
            if (!mirrorActive) break
            val bytes = frame ?: continue
            val partHeader = "--$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n\r\n"
            output.write(partHeader.toByteArray(Charsets.US_ASCII))
            output.write(bytes)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun serveMirrorAudioStream(socket: Socket, output: OutputStream) {
        socket.soTimeout = 0
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.flush()

        while (running.get() && mirrorActive && !socket.isClosed) {
            val chunk = try {
                audioQueue.poll(500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (chunk != null) {
                output.write(chunk)
                output.flush()
            }
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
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
}
