package com.tvlink.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class TvServiceUiState(
    val running: Boolean = false,
    val connectedClientName: String? = null,
    val connectedClientIp: String? = null,
    val filesVersion: Int = 0,
    val logs: List<String> = emptyList()
)

class TvBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.tvlink.tv.START"
        const val ACTION_STOP = "com.tvlink.tv.STOP"

        private const val CHANNEL_ID = "tvlink_bridge_channel"
        private const val NOTIF_ID = 1001

        private val _uiState = MutableStateFlow(TvServiceUiState())
        val uiState: StateFlow<TvServiceUiState> = _uiState

        private val logRing = CopyOnWriteArrayList<String>()
        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        fun postLog(message: String) {
            val line = "[${timeFormat.format(Date())}] $message"
            logRing.add(0, line)
            while (logRing.size > 25) {
                logRing.removeAt(logRing.lastIndex)
            }
            _uiState.value = _uiState.value.copy(logs = logRing.toList())
        }

        fun start(context: Context) {
            val intent = Intent(context, TvBridgeService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TvBridgeService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clientExecutor: ExecutorService = Executors.newCachedThreadPool()

    private var tcpServerSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var httpFileServer: HttpFileServer? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafe()
        startServers()
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        createNotificationChannel()
        val notif = buildNotification("Ожидание подключения смартфона по Wi-Fi")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TV-Link ТВ активен")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_app_icon)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun startServers() {
        if (!running.compareAndSet(false, true)) return

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TVLink:WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        _uiState.value = _uiState.value.copy(running = true)
        postLog("Сервер запущен (TCP ${TvPrefs.TCP_CONTROL_PORT}, HTTP ${TvPrefs.HTTP_FILE_PORT})")

        startUdpDiscovery()
        startTcpControlServer()

        httpFileServer = HttpFileServer(
            context = applicationContext,
            port = TvPrefs.HTTP_FILE_PORT,
            onFilesChanged = {
                _uiState.value = _uiState.value.copy(filesVersion = _uiState.value.filesVersion + 1)
            },
            onLog = { postLog(it) }
        ).also { it.start() }
    }

    private fun stopEverything() {
        if (!running.compareAndSet(true, false)) return
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        try {
            tcpServerSocket?.close()
        } catch (_: Exception) {
        }
        httpFileServer?.stop()
        httpFileServer = null
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
        clientExecutor.shutdownNow()
        _uiState.value = _uiState.value.copy(
            running = false,
            connectedClientName = null,
            connectedClientIp = null
        )
        postLog("Сервер остановлен")
    }

    private fun buildBeaconBytes(): ByteArray {
        val net = NetworkUtils.getLocalNetworkInfo()
        val json = JSONObject().apply {
            put("type", "TVLINK_BEACON")
            put("name", TvPrefs.getTvName(applicationContext))
            put("ip", net.primaryIp ?: "")
            put("tcpPort", TvPrefs.TCP_CONTROL_PORT)
            put("httpPort", TvPrefs.HTTP_FILE_PORT)
            put("pinRequired", TvPrefs.isPinEnabled(applicationContext))
            put("accessibilityEnabled", TvRemoteAccessibilityService.instance != null)
            put("imeEnabled", TvRemoteImeService.instance != null)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun startUdpDiscovery() {
        // Listener thread responding to TVLINK_DISCOVER pings
        Thread {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(TvPrefs.UDP_DISCOVERY_PORT))
                }
                udpSocket = sock
                val buf = ByteArray(1024)
                while (running.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (_: Exception) {
                        break
                    }
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg.startsWith("TVLINK_DISCOVER")) {
                        val reply = buildBeaconBytes()
                        try {
                            sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    postLog("UDP discovery: ${e.message}")
                }
            }
        }.apply {
            name = "TVLink-UdpListener"
            isDaemon = true
            start()
        }

        // Periodic beacon broadcaster every 3 seconds
        Thread {
            while (running.get()) {
                try {
                    val sock = udpSocket
                    val net = NetworkUtils.getLocalNetworkInfo()
                    if (sock != null && !sock.isClosed && net.primaryIp != null) {
                        val payload = buildBeaconBytes()
                        for (bcast in net.broadcastAddresses) {
                            try {
                                sock.send(DatagramPacket(payload, payload.size, bcast, TvPrefs.UDP_DISCOVERY_PORT))
                            } catch (_: Exception) {
                            }
                        }
                    }
                    Thread.sleep(3000L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }.apply {
            name = "TVLink-UdpBeacon"
            isDaemon = true
            start()
        }
    }

    private fun startTcpControlServer() {
        Thread {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TvPrefs.TCP_CONTROL_PORT))
                }
                tcpServerSocket = ss
                while (running.get()) {
                    val socket = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    clientExecutor.execute { handleControlClient(socket) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    postLog("Ошибка TCP-сервера: ${e.message}")
                }
            }
        }.apply {
            name = "TVLink-TcpAccept"
            isDaemon = true
            start()
        }
    }

    private fun handleControlClient(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        var deviceName = remoteIp
        var authed = !TvPrefs.isPinEnabled(applicationContext)

        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            fun sendJson(obj: JSONObject) {
                synchronized(writer) {
                    writer.write(obj.toString())
                    writer.write("\n")
                    writer.flush()
                }
            }

            while (running.get() && !socket.isClosed) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val msg = try {
                    JSONObject(line)
                } catch (_: Exception) {
                    continue
                }

                val cmd = msg.optString("cmd", "").uppercase()
                if (cmd == "AUTH") {
                    val pin = msg.optString("pin", "")
                    deviceName = msg.optString("deviceName", remoteIp).ifBlank { remoteIp }
                    val pinRequired = TvPrefs.isPinEnabled(applicationContext)
                    if (!pinRequired || pin == TvPrefs.getPin(applicationContext)) {
                        authed = true
                        _uiState.value = _uiState.value.copy(
                            connectedClientName = deviceName,
                            connectedClientIp = remoteIp
                        )
                        updateNotification("Подключён: $deviceName ($remoteIp)")
                        postLog("Подключён пульт: $deviceName ($remoteIp)")
                        sendJson(buildStatusJson("AUTH_OK"))
                    } else {
                        postLog("Неверный PIN от $deviceName ($remoteIp)")
                        sendJson(JSONObject().apply {
                            put("type", "AUTH_FAIL")
                            put("reason", "WRONG_PIN")
                        })
                        break
                    }
                    continue
                }

                if (!authed) {
                    sendJson(JSONObject().apply {
                        put("type", "AUTH_FAIL")
                        put("reason", "AUTH_REQUIRED")
                    })
                    break
                }

                when (cmd) {
                    "PING" -> sendJson(JSONObject().put("type", "PONG"))
                    "GET_STATUS" -> sendJson(buildStatusJson("STATUS"))
                    "KEY" -> {
                        val key = msg.optString("key", "")
                        handleRemoteKey(key)
                    }
                    "TEXT_INPUT" -> {
                        val text = msg.optString("text", "")
                        val mode = msg.optString("mode", "APPEND")
                        val submit = msg.optBoolean("submit", false)
                        handleTextInput(text, mode, submit)
                    }
                    "CLIPBOARD_SET" -> {
                        val text = msg.optString("text", "")
                        val paste = msg.optBoolean("paste", true)
                        handleClipboardSet(text, paste)
                    }
                    "CLIPBOARD_GET" -> {
                        val clip = readTvClipboard()
                        sendJson(JSONObject().apply {
                            put("type", "CLIPBOARD_DATA")
                            put("text", clip)
                        })
                    }
                    "MOUSE_MOVE" -> {
                        val dx = msg.optDouble("dx", 0.0).toFloat()
                        val dy = msg.optDouble("dy", 0.0).toFloat()
                        TvRemoteAccessibilityService.instance?.moveCursor(dx, dy)
                    }
                    "MOUSE_CLICK" -> {
                        val longClick = msg.optBoolean("longClick", false)
                        TvRemoteAccessibilityService.instance?.clickAtCursor(longClick)
                    }
                    "MOUSE_SCROLL" -> {
                        val dy = msg.optDouble("dy", 0.0).toFloat()
                        TvRemoteAccessibilityService.instance?.scrollAtCursor(dy)
                    }
                    "MOUSE_HIDE" -> {
                        TvRemoteAccessibilityService.instance?.hideCursor()
                    }
                    "GET_APPS" -> {
                        sendJson(buildInstalledAppsJson())
                    }
                    "LAUNCH_APP" -> {
                        val pkg = msg.optString("pkg", "")
                        launchAppByPackage(pkg)
                    }
                    "OPEN_FILE" -> {
                        val name = msg.optString("name", "")
                        if (name.isNotBlank()) {
                            mainHandler.post { FileStorageHelper.openFileOnTv(applicationContext, name) }
                        }
                    }
                    "OPEN_ACC_SETTINGS" -> {
                        mainHandler.post {
                            try {
                                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                startActivity(intent)
                                postLog("Открыты Спец. возможности на ТВ")
                            } catch (_: Exception) {
                            }
                        }
                    }
                    "CAST_MEDIA" -> {
                        val type = msg.optString("type", "")
                        val url = msg.optString("url", "")
                        val audioUrl = msg.optString("audioUrl", "")
                        val title = msg.optString("title", "Трансляция со смартфона")
                        val mime = msg.optString("mime", "")
                        if (type.isNotBlank() && url.isNotBlank()) {
                            postLog("Трансляция ($type): $title")
                            mainHandler.post {
                                MediaViewerActivity.launch(applicationContext, type, url, title, mime, audioUrl)
                            }
                        }
                    }
                    "CAST_CONTROL" -> {
                        val control = msg.optString("control", "")
                        if (control.isNotBlank()) {
                            mainHandler.post {
                                val i = Intent(MediaViewerActivity.ACTION_CAST_CONTROL).apply {
                                    setPackage(packageName)
                                    putExtra(MediaViewerActivity.EXTRA_CONTROL_CMD, control)
                                }
                                sendBroadcast(i)
                            }
                        }
                    }
                    "CAST_STOP" -> {
                        postLog("Остановка трансляции со смартфона")
                        mainHandler.post {
                            val stopIntent = Intent(MediaViewerActivity.ACTION_STOP_CAST).apply {
                                setPackage(packageName)
                            }
                            sendBroadcast(stopIntent)
                        }
                    }
                    "TV_BANNER" -> {
                        val text = msg.optString("text", "")
                        if (text.isNotBlank()) {
                            postLog("Сообщение на экран: $text")
                            TvBannerOverlay.show(applicationContext, text)
                        }
                    }
                    "TIMER_WARNING" -> {
                        val mode = msg.optString("mode", "SLEEP")
                        val seconds = msg.optInt("seconds", 60)
                        postLog("Предупреждение таймера ($mode): $seconds сек")
                        TvTimerWarningOverlay.show(applicationContext, mode, seconds) {
                            postLog("Таймер отменён с экрана ТВ")
                            clientExecutor.execute {
                                try {
                                    sendJson(JSONObject().put("type", "TIMER_CANCELLED"))
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    "TIMER_HIDE" -> {
                        TvTimerWarningOverlay.hide()
                    }
                    "OPEN_URL" -> {
                        val url = msg.optString("url", "").trim()
                        if (url.isNotBlank()) {
                            postLog("Открытие ссылки: $url")
                            val lower = url.lowercase(Locale.ROOT)
                            val isDirectStream = lower.endsWith(".mp4") || lower.endsWith(".mkv") ||
                                lower.endsWith(".m3u8") || lower.endsWith(".webm") ||
                                lower.endsWith(".mp3") || lower.endsWith(".flac") ||
                                lower.contains(".m3u8?") || lower.contains(".mp4?")
                            mainHandler.post {
                                if (isDirectStream) {
                                    val isAudio = lower.endsWith(".mp3") || lower.endsWith(".flac")
                                    MediaViewerActivity.launch(
                                        applicationContext,
                                        if (isAudio) "audio" else "video",
                                        url,
                                        url.substringAfterLast('/').ifBlank { "Поток" },
                                        ""
                                    )
                                } else {
                                    try {
                                        val viewIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        startActivity(viewIntent)
                                    } catch (e: Exception) {
                                        postLog("Не удалось открыть URL: ${e.message}")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (_uiState.value.connectedClientIp == remoteIp) {
                _uiState.value = _uiState.value.copy(
                    connectedClientName = null,
                    connectedClientIp = null
                )
                updateNotification("Ожидание подключения смартфона по Wi-Fi")
                postLog("Отключён пульт: $deviceName")
            }
        }
    }

    private fun buildStatusJson(type: String): JSONObject {
        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(applicationContext)
        } else {
            true
        }
        return JSONObject().apply {
            put("type", type)
            put("tvName", TvPrefs.getTvName(applicationContext))
            put("httpPort", TvPrefs.HTTP_FILE_PORT)
            put("accessibilityEnabled", TvRemoteAccessibilityService.instance != null)
            put("imeEnabled", TvRemoteImeService.instance != null)
            put("overlayEnabled", overlayOk || TvRemoteAccessibilityService.instance != null)
        }
    }

    private fun handleRemoteKey(key: String) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (key.uppercase()) {
            "VOL_UP" -> {
                audio.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return
            }
            "VOL_DOWN" -> {
                audio.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                return
            }
            "MUTE" -> {
                audio.adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                return
            }
            "PLAY_PAUSE" -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                return
            }
            "NEXT" -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
                return
            }
            "PREV" -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                return
            }
            "STOP" -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_STOP)
                return
            }
        }

        val acc = TvRemoteAccessibilityService.instance
        if (acc != null) {
            acc.handleKeyCommand(key)
        } else {
            // Try IME fallback if Accessibility is not yet enabled
            val keyCode = when (key.uppercase()) {
                "UP" -> KeyEvent.KEYCODE_DPAD_UP
                "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "OK" -> KeyEvent.KEYCODE_DPAD_CENTER
                "ENTER" -> KeyEvent.KEYCODE_ENTER
                "DEL" -> KeyEvent.KEYCODE_DEL
                "BACK" -> KeyEvent.KEYCODE_BACK
                else -> 0
            }
            if (keyCode != 0) {
                TvRemoteImeService.instance?.sendKeyCodeFromRemote(keyCode)
            }
        }
    }

    private fun dispatchMediaKey(audio: AudioManager, keyCode: Int) {
        try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        } catch (_: Exception) {
        }
    }

    private fun handleTextInput(text: String, mode: String, submit: Boolean) {
        val acc = TvRemoteAccessibilityService.instance
        if (acc != null) {
            acc.handleTextInput(text, mode, submit)
            return
        }
        val ime = TvRemoteImeService.instance
        if (ime != null && ime.hasActiveConnection()) {
            ime.commitTextFromRemote(text, mode.equals("REPLACE", ignoreCase = true), submit)
            return
        }
        // Fallback: copy to TV clipboard so user isn't stuck
        handleClipboardSet(text, paste = false)
    }

    private fun handleClipboardSet(text: String, paste: Boolean) {
        val acc = TvRemoteAccessibilityService.instance
        if (acc != null) {
            acc.setClipboard(text, paste)
            postLog(if (paste) "Вставка из буфера (${text.length} симв.)" else "Буфер обновлён (${text.length} симв.)")
            return
        }
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TV-Link", text))
                if (paste) {
                    TvRemoteImeService.instance?.commitTextFromRemote(text, false, false)
                }
                Toast.makeText(applicationContext, "Скопировано в буфер ТВ", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
        postLog("Буфер обновлён (${text.length} симв.)")
    }

    private fun readTvClipboard(): String {
        val acc = TvRemoteAccessibilityService.instance
        if (acc != null) {
            return acc.getClipboardText()
        }
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(applicationContext)
                ?.toString()
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildInstalledAppsJson(): JSONObject {
        val pm = packageManager
        val seen = HashSet<String>()
        val items = mutableListOf<Pair<String, String>>()

        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        )
        for (queryIntent in intents) {
            val resolved = pm.queryIntentActivities(queryIntent, 0)
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == packageName || !seen.add(pkg)) continue
                val label = ri.loadLabel(pm)?.toString()?.trim().takeIf { !it.isNullOrBlank() } ?: pkg
                items.add(label to pkg)
            }
        }
        items.sortBy { it.first.lowercase(Locale.getDefault()) }

        val arr = JSONArray()
        for ((name, pkg) in items) {
            arr.put(JSONObject().apply {
                put("name", name)
                put("pkg", pkg)
            })
        }
        return JSONObject().apply {
            put("type", "APPS_LIST")
            put("apps", arr)
        }
    }

    private fun launchAppByPackage(pkg: String) {
        if (pkg.isBlank()) return
        mainHandler.post {
            try {
                val pm = packageManager
                val intent = pm.getLeanbackLaunchIntentForPackage(pkg)
                    ?: pm.getLaunchIntentForPackage(pkg)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    postLog("Запуск приложения: $pkg")
                }
            } catch (e: Exception) {
                postLog("Не удалось запустить $pkg: ${e.message}")
            }
        }
    }
}
