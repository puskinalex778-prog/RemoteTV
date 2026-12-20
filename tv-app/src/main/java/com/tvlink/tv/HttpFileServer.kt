package com.tvlink.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HttpFileServer(
    private val context: Context,
    private val port: Int,
    private val onFilesChanged: () -> Unit,
    private val onLog: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = Executors.newCachedThreadPool()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    workers.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onLog("Ошибка HTTP-сервера файлов: ${e.message}")
                }
            }
        }.apply {
            name = "TVLink-HttpFileServer"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workers.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = BufferedInputStream(socket.getInputStream(), 65536)
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendJson(output, 400, """{"error":"Bad request"}""")
                return
            }
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val query = parseQuery(rawTarget.substringAfter('?', ""))

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            if (TvPrefs.isPinEnabled(context)) {
                val providedPin = headers["x-tvlink-pin"] ?: query["pin"] ?: ""
                if (providedPin != TvPrefs.getPin(context)) {
                    sendJson(output, 401, """{"error":"Invalid PIN"}""")
                    return
                }
            }

            when {
                method == "GET" && path == "/api/files" -> handleListFiles(output)
                method == "POST" && path == "/api/upload" -> handleUpload(input, headers, output)
                method == "GET" && path == "/api/download" -> handleDownload(query["name"] ?: "", output)
                method == "DELETE" && path == "/api/file" -> handleDelete(query["name"] ?: "", output)
                method == "POST" && path == "/api/open" -> handleOpen(query["name"] ?: "", output)
                method == "GET" && path == "/api/app-icon" -> handleAppIcon(query["pkg"] ?: "", output)
                else -> sendJson(output, 404, """{"error":"Not found"}""")
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleListFiles(output: OutputStream) {
        val files = FileStorageHelper.listFiles(context)
        val arr = JSONArray()
        for (f in files) {
            arr.put(
                JSONObject().apply {
                    put("name", f.name)
                    put("size", f.size)
                    put("lastModified", f.lastModified)
                    put("mime", f.mimeType)
                }
            )
        }
        val body = JSONObject().apply { put("files", arr) }.toString()
        sendJson(output, 200, body)
    }

    private fun handleUpload(
        input: InputStream,
        headers: Map<String, String>,
        output: OutputStream
    ) {
        val rawName = headers["x-file-name"]?.let { decodeUrl(it) } ?: "file_${System.currentTimeMillis()}"
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength < 0L) {
            sendJson(output, 411, """{"error":"Content-Length required"}""")
            return
        }

        val session = FileStorageHelper.openForWrite(context, rawName)
        var received = 0L
        var success = false
        try {
            val buffer = ByteArray(65536)
            while (received < contentLength) {
                val toRead = minOf(buffer.size.toLong(), contentLength - received).toInt()
                val n = input.read(buffer, 0, toRead)
                if (n <= 0) break
                session.outputStream.write(buffer, 0, n)
                received += n
            }
            success = (received == contentLength)
        } catch (e: Exception) {
            onLog("Ошибка приёма файла $rawName: ${e.message}")
            success = false
        } finally {
            session.finish(success)
        }

        if (success) {
            onLog("Получен файл: ${session.finalName} (${FileStorageHelper.formatSize(received)})")
            onFilesChanged()
            val resp = JSONObject().apply {
                put("ok", true)
                put("name", session.finalName)
                put("size", received)
            }.toString()
            sendJson(output, 200, resp)
        } else {
            sendJson(output, 500, """{"ok":false,"error":"Incomplete upload"}""")
        }
    }

    private fun handleDownload(name: String, output: OutputStream) {
        if (name.isBlank()) {
            sendJson(output, 400, """{"error":"Missing name"}""")
            return
        }
        val info = FileStorageHelper.findFile(context, name)
        if (info == null) {
            sendJson(output, 404, """{"error":"File not found"}""")
            return
        }
        val stream = FileStorageHelper.openInputStream(context, info)
        if (stream == null) {
            sendJson(output, 500, """{"error":"Cannot open file"}""")
            return
        }
        stream.use { ins ->
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${info.mimeType}\r\n")
                append("Content-Length: ${info.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            val buf = ByteArray(65536)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
            }
            output.flush()
        }
        onLog("Отправлен на смартфон: ${info.name}")
    }

    private fun handleDelete(name: String, output: OutputStream) {
        val ok = name.isNotBlank() && FileStorageHelper.deleteFile(context, name)
        if (ok) {
            onLog("Удалён файл: $name")
            onFilesChanged()
            sendJson(output, 200, """{"ok":true}""")
        } else {
            sendJson(output, 404, """{"ok":false,"error":"File not found"}""")
        }
    }

    private fun handleOpen(name: String, output: OutputStream) {
        val ok = name.isNotBlank() && FileStorageHelper.openFileOnTv(context, name)
        if (ok) {
            onLog("Открыт файл на ТВ: $name")
            sendJson(output, 200, """{"ok":true}""")
        } else {
            sendJson(output, 500, """{"ok":false,"error":"Cannot open file"}""")
        }
    }

    private fun handleAppIcon(pkg: String, output: OutputStream) {
        if (pkg.isBlank()) {
            sendJson(output, 400, """{"error":"Missing pkg"}""")
            return
        }
        try {
            val drawable = context.packageManager.getApplicationIcon(pkg)
            val size = 96
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, size, size, true)
            } else {
                Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { b ->
                    val canvas = Canvas(b)
                    drawable.setBounds(0, 0, size, size)
                    drawable.draw(canvas)
                }
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
            val png = baos.toByteArray()
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: image/png\r\n")
                append("Content-Length: ${png.size}\r\n")
                append("Cache-Control: max-age=86400\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(png)
            output.flush()
        } catch (_: Exception) {
            sendJson(output, 404, """{"error":"Icon not found"}""")
        }
    }

    private fun sendJson(output: OutputStream, status: Int, json: String) {
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            411 -> "Length Required"
            else -> "Internal Server Error"
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = decodeUrl(pair.substring(0, idx))
                val v = decodeUrl(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun decodeUrl(raw: String): String {
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }
}
