package com.tvlink.phone

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object TvClient {

    const val UDP_DISCOVERY_PORT = 45890
    const val DEFAULT_TCP_PORT = 45891
    const val DEFAULT_HTTP_PORT = 45892

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionStatus = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Disconnected)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus

    private val _discoveredTvs = MutableStateFlow<List<DiscoveredTv>>(emptyList())
    val discoveredTvs: StateFlow<List<DiscoveredTv>> = _discoveredTvs

    private val _tvApps = MutableStateFlow<List<TvAppItem>>(emptyList())
    val tvApps: StateFlow<List<TvAppItem>> = _tvApps

    private val _tvClipboard = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val tvClipboard: SharedFlow<String> = _tvClipboard

    private val _transferProgress = MutableStateFlow(TransferProgress())
    val transferProgress: StateFlow<TransferProgress> = _transferProgress

    private val outgoingQueue = LinkedBlockingQueue<String>()
    private var controlSocket: Socket? = null
    private val activeConnectionFlag = AtomicBoolean(false)
    private var currentTransferCall: Call? = null
    private val cancelTransferFlag = AtomicBoolean(false)

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredTv>()
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    fun isConnected(): Boolean = _connectionStatus.value is ConnectionStatus.Connected

    fun isAnyRemoteConnected(): Boolean =
        AtvRemoteV2Client.isConnected() || _connectionStatus.value is ConnectionStatus.Connected

    fun currentTargetIp(): String? {
        val c = _connectionStatus.value
        if (c is ConnectionStatus.Connected) return c.ip
        if (c is ConnectionStatus.Connecting) return c.ip
        val n = AtvRemoteV2Client.state.value
        return when (n) {
            is NativeRemoteState.Connected -> n.ip
            is NativeRemoteState.NeedsPairing -> n.ip
            is NativeRemoteState.PairingCodeShown -> n.ip
            is NativeRemoteState.Connecting -> n.ip
            else -> null
        }
    }

    fun scanForTvs(context: Context? = null) {
        discoveredMap.clear()
        _discoveredTvs.value = emptyList()

        // 1. Start mDNS scan for native Android TV Remote Service (_androidtvremote2._tcp.)
        if (context != null) {
            startNsdDiscovery(context.applicationContext)
        }

        // 2. UDP broadcast scan for RemoteTV-TV companion app
        scope.launch {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 450
                }
                val probe = "TVLINK_DISCOVER".toByteArray(Charsets.UTF_8)
                val broadcasts = collectBroadcastAddresses()
                for (bcast in broadcasts) {
                    try {
                        sock.send(DatagramPacket(probe, probe.size, bcast, UDP_DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }

                val deadline = System.currentTimeMillis() + 3000L
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val tv = parseBeacon(raw, packet.address?.hostAddress)
                        if (tv != null) {
                            mergeDiscovered(tv)
                        }
                    } catch (_: Exception) {
                        for (bcast in broadcasts) {
                            try {
                                sock.send(DatagramPacket(probe, probe.size, bcast, UDP_DISCOVERY_PORT))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun mergeDiscovered(incoming: DiscoveredTv) {
        val existing = discoveredMap[incoming.ip]
        val merged = if (existing != null) {
            DiscoveredTv(
                name = if (incoming.hasCompanion) incoming.name else existing.name,
                ip = incoming.ip,
                tcpPort = if (incoming.hasCompanion) incoming.tcpPort else existing.tcpPort,
                httpPort = if (incoming.hasCompanion) incoming.httpPort else existing.httpPort,
                pinRequired = if (incoming.hasCompanion) incoming.pinRequired else existing.pinRequired,
                accessibilityEnabled = existing.accessibilityEnabled || incoming.accessibilityEnabled,
                hasCompanion = existing.hasCompanion || incoming.hasCompanion,
                hasNativeRemote = existing.hasNativeRemote || incoming.hasNativeRemote
            )
        } else {
            incoming
        }
        discoveredMap[incoming.ip] = merged
        _discoveredTvs.value = discoveredMap.values.sortedBy { it.name.lowercase(Locale.getDefault()) }
    }

    private fun startNsdDiscovery(context: Context) {
        stopNsdDiscovery()
        try {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    try {
                        @Suppress("DEPRECATION")
                        mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {}
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = resolved.host?.hostAddress ?: return
                                if (host.contains(':')) return // skip IPv6
                                val tvName = resolved.serviceName?.ifBlank { "Android TV" } ?: "Android TV"
                                mergeDiscovered(
                                    DiscoveredTv(
                                        name = tvName,
                                        ip = host,
                                        pinRequired = false,
                                        hasCompanion = false,
                                        hasNativeRemote = true
                                    )
                                )
                            }
                        })
                    } catch (_: Exception) {
                    }
                }
            }
            nsdListener = listener
            mgr.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            scope.launch {
                delay(6000L)
                stopNsdDiscovery()
            }
        } catch (_: Exception) {
        }
    }

    fun stopNsdDiscovery() {
        val mgr = nsdManager
        val listener = nsdListener
        nsdListener = null
        if (mgr != null && listener != null) {
            try {
                mgr.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
    }

    private fun parseBeacon(raw: String, fallbackIp: String?): DiscoveredTv? {
        return try {
            val obj = JSONObject(raw)
            if (obj.optString("type") != "TVLINK_BEACON") return null
            val ip = obj.optString("ip", "").ifBlank { fallbackIp ?: "" }
            if (ip.isBlank()) return null
            DiscoveredTv(
                name = obj.optString("name", "Android TV").ifBlank { "Android TV" },
                ip = ip,
                tcpPort = obj.optInt("tcpPort", DEFAULT_TCP_PORT),
                httpPort = obj.optInt("httpPort", DEFAULT_HTTP_PORT),
                pinRequired = obj.optBoolean("pinRequired", true),
                accessibilityEnabled = obj.optBoolean("accessibilityEnabled", false),
                hasCompanion = true,
                hasNativeRemote = false
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    if (ia.address is Inet4Address) {
                        ia.broadcast?.let { result.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return result.toList()
    }

    fun connect(
        context: Context,
        ip: String,
        pin: String,
        tcpPort: Int = DEFAULT_TCP_PORT,
        alsoConnectNative: Boolean = true
    ) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) return

        disconnectCompanionOnly()
        if (alsoConnectNative) {
            AtvRemoteV2Client.connect(context.applicationContext, cleanIp)
        }
        PhonePrefs.saveConnection(context.applicationContext, cleanIp, pin.trim())

        _connectionStatus.value = ConnectionStatus.Connecting(cleanIp)
        activeConnectionFlag.set(true)

        scope.launch {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(cleanIp, tcpPort), 4000)
                controlSocket = socket

                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))

                val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
                val auth = JSONObject().apply {
                    put("cmd", "AUTH")
                    put("pin", pin.trim())
                    put("deviceName", deviceName)
                }
                writer.write(auth.toString())
                writer.write("\n")
                writer.flush()

                val writerThread = Thread {
                    try {
                        while (activeConnectionFlag.get() && !socket.isClosed) {
                            val line = outgoingQueue.poll(10, TimeUnit.SECONDS)
                            if (line != null) {
                                writer.write(line)
                                writer.write("\n")
                                writer.flush()
                            } else {
                                writer.write("""{"cmd":"PING"}""")
                                writer.write("\n")
                                writer.flush()
                            }
                        }
                    } catch (_: Exception) {
                        try {
                            socket.close()
                        } catch (_: Exception) {
                        }
                    }
                }.apply {
                    name = "TVLink-ControlWriter"
                    isDaemon = true
                    start()
                }

                while (activeConnectionFlag.get() && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val obj = try {
                        JSONObject(line)
                    } catch (_: Exception) {
                        continue
                    }
                    when (obj.optString("type")) {
                        "AUTH_OK", "STATUS" -> {
                            val tvName = obj.optString("tvName", "Android TV")
                            val httpPort = obj.optInt("httpPort", DEFAULT_HTTP_PORT)
                            val acc = obj.optBoolean("accessibilityEnabled", false)
                            val ime = obj.optBoolean("imeEnabled", false)
                            PhonePrefs.saveConnection(context.applicationContext, cleanIp, pin.trim())
                            _connectionStatus.value = ConnectionStatus.Connected(
                                tvName = tvName,
                                ip = cleanIp,
                                httpPort = httpPort,
                                pin = pin.trim(),
                                accessibilityEnabled = acc,
                                imeEnabled = ime
                            )
                        }
                        "AUTH_FAIL" -> {
                            val reason = obj.optString("reason", "AUTH_FAIL")
                            val msg = if (reason == "WRONG_PIN") {
                                "Неверный 4-значный PIN от RemoteTV-TV (проверьте экран ТВ)"
                            } else {
                                "Ошибка авторизации ($reason)"
                            }
                            _connectionStatus.value = ConnectionStatus.Error(msg)
                            activeConnectionFlag.set(false)
                            break
                        }
                        "CLIPBOARD_DATA" -> {
                            _tvClipboard.tryEmit(obj.optString("text", ""))
                        }
                        "TIMER_CANCELLED" -> {
                            SleepTimerManager.onCancelledFromTv()
                        }
                        "APPS_LIST" -> {
                            val arr = obj.optJSONArray("apps")
                            val list = mutableListOf<TvAppItem>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val item = arr.optJSONObject(i) ?: continue
                                    list.add(
                                        TvAppItem(
                                            name = item.optString("name", ""),
                                            pkg = item.optString("pkg", "")
                                        )
                                    )
                                }
                            }
                            _tvApps.value = list
                        }
                    }
                }

                writerThread.interrupt()
            } catch (e: Exception) {
                if (activeConnectionFlag.get()) {
                    if (AtvRemoteV2Client.isConnected() ||
                        AtvRemoteV2Client.state.value is NativeRemoteState.NeedsPairing
                    ) {
                        // Native Android TV Remote is available even if companion app isn't open
                        _connectionStatus.value = ConnectionStatus.Disconnected
                    } else {
                        _connectionStatus.value = ConnectionStatus.Error(
                            "Нет связи с $cleanIp: ${e.localizedMessage ?: "проверьте Wi-Fi"}"
                        )
                    }
                }
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                if (controlSocket === socket) {
                    controlSocket = null
                }
                if (_connectionStatus.value is ConnectionStatus.Connected ||
                    _connectionStatus.value is ConnectionStatus.Connecting
                ) {
                    _connectionStatus.value = ConnectionStatus.Disconnected
                }
                activeConnectionFlag.set(false)
                outgoingQueue.clear()
            }
        }
    }

    private fun disconnectCompanionOnly() {
        activeConnectionFlag.set(false)
        outgoingQueue.clear()
        try {
            controlSocket?.close()
        } catch (_: Exception) {
        }
        controlSocket = null
        _connectionStatus.value = ConnectionStatus.Disconnected
    }

    fun disconnect() {
        disconnectCompanionOnly()
        AtvRemoteV2Client.disconnect()
    }

    private fun enqueue(json: JSONObject) {
        if (!activeConnectionFlag.get()) return
        outgoingQueue.offer(json.toString())
    }

    fun sendKey(key: String) {
        if (AtvRemoteV2Client.isConnected() && AtvRemoteV2Client.sendKey(key, 3)) {
            return
        }
        enqueue(JSONObject().apply {
            put("cmd", "KEY")
            put("key", key)
        })
    }

    fun sendKeyDirection(key: String, direction: Int) {
        if (AtvRemoteV2Client.isConnected()) {
            AtvRemoteV2Client.sendKey(key, direction)
            return
        }
        if (direction == 1 || direction == 3) {
            enqueue(JSONObject().apply {
                put("cmd", "KEY")
                put("key", key)
            })
        }
    }

    fun sendText(text: String, mode: String = "APPEND", submit: Boolean = false) {
        val companionAcc = (_connectionStatus.value as? ConnectionStatus.Connected)?.accessibilityEnabled == true
        // Prefer Google TV Remote v2 native IME for standard text input
        if (AtvRemoteV2Client.isConnected() && !mode.equals("REPLACE", ignoreCase = true)) {
            AtvRemoteV2Client.sendText(text, submit = submit)
            return
        }
        if (companionAcc || isConnected()) {
            enqueue(JSONObject().apply {
                put("cmd", "TEXT_INPUT")
                put("text", text)
                put("mode", mode)
                put("submit", submit)
            })
        } else if (AtvRemoteV2Client.isConnected()) {
            AtvRemoteV2Client.sendText(text, submit = submit)
        }
    }

    fun setTvClipboard(text: String, paste: Boolean) {
        val companion = _connectionStatus.value as? ConnectionStatus.Connected
        if (companion != null) {
            // Set real Android TV clipboard via companion; if native remote handles paste without Accessibility, don't double-paste
            val letCompanionPaste = paste && (companion.accessibilityEnabled || companion.imeEnabled || !AtvRemoteV2Client.isConnected())
            enqueue(JSONObject().apply {
                put("cmd", "CLIPBOARD_SET")
                put("text", text)
                put("paste", letCompanionPaste)
            })
            if (paste && !letCompanionPaste && AtvRemoteV2Client.isConnected()) {
                AtvRemoteV2Client.sendText(text, submit = false)
            }
        } else if (paste && AtvRemoteV2Client.isConnected()) {
            AtvRemoteV2Client.sendText(text, submit = false)
        }
    }

    fun requestTvClipboard() {
        enqueue(JSONObject().put("cmd", "CLIPBOARD_GET"))
    }

    fun openAccessibilitySettingsOnTv() {
        enqueue(JSONObject().put("cmd", "OPEN_ACC_SETTINGS"))
    }

    fun sendCastMedia(type: String, url: String, title: String, mime: String = "", audioUrl: String = "") {
        enqueue(JSONObject().apply {
            put("cmd", "CAST_MEDIA")
            put("type", type)
            put("url", url)
            put("audioUrl", audioUrl)
            put("title", title)
            put("mime", mime)
        })
    }

    fun sendCastControl(control: String) {
        enqueue(JSONObject().apply {
            put("cmd", "CAST_CONTROL")
            put("control", control)
        })
    }

    fun sendCastStop() {
        enqueue(JSONObject().put("cmd", "CAST_STOP"))
    }

    fun sendTvBanner(text: String) {
        enqueue(JSONObject().apply {
            put("cmd", "TV_BANNER")
            put("text", text)
        })
    }

    fun sendTimerWarning(mode: String, seconds: Int) {
        enqueue(JSONObject().apply {
            put("cmd", "TIMER_WARNING")
            put("mode", mode)
            put("seconds", seconds)
        })
    }

    fun sendTimerHide() {
        enqueue(JSONObject().put("cmd", "TIMER_HIDE"))
    }

    fun openUrlOnTv(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        val normalized = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        if (isConnected()) {
            enqueue(JSONObject().apply {
                put("cmd", "OPEN_URL")
                put("url", normalized)
            })
        } else if (AtvRemoteV2Client.isConnected()) {
            AtvRemoteV2Client.launchAppLink(normalized)
        }
    }

    fun getLocalWifiIp(): String? {
        val ips = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase(Locale.ROOT)
                val preferred = name.startsWith("wlan") || name.startsWith("ap") ||
                    name.startsWith("swlan") || name.startsWith("eth")
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (preferred) ips.add(0, host) else ips.add(host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ips.firstOrNull()
    }

    suspend fun fetchAppIcon(pkg: String): Bitmap? = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext null
        try {
            val encodedPkg = URLEncoder.encode(pkg, "UTF-8")
            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/app-icon?pkg=$encodedPkg")
                .header("X-TVLink-Pin", conn.pin)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val bytes = resp.body?.bytes() ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun moveMouse(dx: Float, dy: Float) {
        enqueue(JSONObject().apply {
            put("cmd", "MOUSE_MOVE")
            put("dx", dx.toDouble())
            put("dy", dy.toDouble())
        })
    }

    fun clickMouse(longClick: Boolean = false) {
        enqueue(JSONObject().apply {
            put("cmd", "MOUSE_CLICK")
            put("longClick", longClick)
        })
    }

    fun scrollMouse(dy: Float) {
        enqueue(JSONObject().apply {
            put("cmd", "MOUSE_SCROLL")
            put("dy", dy.toDouble())
        })
    }

    fun hideMouse() {
        enqueue(JSONObject().put("cmd", "MOUSE_HIDE"))
    }

    fun requestApps() {
        enqueue(JSONObject().put("cmd", "GET_APPS"))
    }

    fun launchApp(pkg: String) {
        enqueue(JSONObject().apply {
            put("cmd", "LAUNCH_APP")
            put("pkg", pkg)
        })
    }

    fun refreshStatus() {
        enqueue(JSONObject().put("cmd", "GET_STATUS"))
    }

    // ---- HTTP File Transfer Operations ----

    private fun connectedInfo(): ConnectionStatus.Connected? =
        _connectionStatus.value as? ConnectionStatus.Connected

    fun cancelActiveTransfer() {
        cancelTransferFlag.set(true)
        try {
            currentTransferCall?.cancel()
        } catch (_: Exception) {
        }
    }

    suspend fun fetchRemoteFiles(): Result<List<TvFileItem>> = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext Result.failure(IllegalStateException("Откройте RemoteTV-TV на телевизоре для передачи файлов"))
        try {
            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/files")
                .header("X-TVLink-Pin", conn.pin)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                }
                val body = resp.body?.string() ?: "{}"
                val arr = JSONObject(body).optJSONArray("files")
                val list = mutableListOf<TvFileItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        list.add(
                            TvFileItem(
                                name = o.optString("name", ""),
                                size = o.optLong("size", 0L),
                                lastModified = o.optLong("lastModified", 0L),
                                mime = o.optString("mime", "application/octet-stream")
                            )
                        )
                    }
                }
                Result.success(list)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadFileFromUri(context: Context, uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext Result.failure(IllegalStateException("Откройте RemoteTV-TV на телевизоре"))
        cancelTransferFlag.set(false)

        val (fileName, fileSize) = queryUriMeta(context, uri)
        if (fileSize < 0L) {
            return@withContext Result.failure(Exception("Не удалось определить размер файла"))
        }

        _transferProgress.value = TransferProgress(
            active = true,
            title = "Отправка на ТВ: $fileName",
            transferredBytes = 0L,
            totalBytes = fileSize,
            bytesPerSec = 0L
        )

        try {
            val encodedName = URLEncoder.encode(fileName, "UTF-8")
            val body = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = fileSize
                override fun writeTo(sink: BufferedSink) {
                    val ins = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Не удалось открыть файл")
                    ins.use { input ->
                        val buf = ByteArray(65536)
                        var sent = 0L
                        val startMs = System.currentTimeMillis()
                        var lastEmit = 0L
                        while (true) {
                            if (cancelTransferFlag.get()) {
                                throw InterruptedException("Отменено пользователем")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            sink.write(buf, 0, n)
                            sent += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L || sent == fileSize) {
                                lastEmit = now
                                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                                val speed = (sent / elapsedSec).toLong()
                                _transferProgress.value = TransferProgress(
                                    active = true,
                                    title = "Отправка на ТВ: $fileName",
                                    transferredBytes = sent,
                                    totalBytes = fileSize,
                                    bytesPerSec = speed
                                )
                            }
                        }
                    }
                }
            }

            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/upload")
                .header("X-TVLink-Pin", conn.pin)
                .header("X-File-Name", encodedName)
                .post(body)
                .build()

            val call = httpClient.newCall(req)
            currentTransferCall = call
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("Ошибка загрузки (HTTP ${resp.code})"))
                }
                val respJson = JSONObject(resp.body?.string() ?: "{}")
                Result.success(respJson.optString("name", fileName))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            currentTransferCall = null
            _transferProgress.value = TransferProgress(active = false)
        }
    }

    suspend fun downloadFileToPhone(context: Context, fileItem: TvFileItem): Result<String> = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext Result.failure(IllegalStateException("Откройте RemoteTV-TV на телевизоре"))
        cancelTransferFlag.set(false)

        _transferProgress.value = TransferProgress(
            active = true,
            title = "Скачивание с ТВ: ${fileItem.name}",
            transferredBytes = 0L,
            totalBytes = fileItem.size,
            bytesPerSec = 0L
        )

        try {
            val encodedName = URLEncoder.encode(fileItem.name, "UTF-8")
            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/download?name=$encodedName")
                .header("X-TVLink-Pin", conn.pin)
                .get()
                .build()

            val call = httpClient.newCall(req)
            currentTransferCall = call
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("Ошибка скачивания (HTTP ${resp.code})"))
                }
                val body = resp.body ?: return@withContext Result.failure(Exception("Пустой ответ"))
                val total = if (body.contentLength() > 0) body.contentLength() else fileItem.size

                val (os, finish) = openLocalDownloadStream(context, fileItem.name, fileItem.mime)
                var ok = false
                try {
                    body.byteStream().use { ins ->
                        val buf = ByteArray(65536)
                        var received = 0L
                        val startMs = System.currentTimeMillis()
                        var lastEmit = 0L
                        while (true) {
                            if (cancelTransferFlag.get()) {
                                throw InterruptedException("Отменено пользователем")
                            }
                            val n = ins.read(buf)
                            if (n <= 0) break
                            os.write(buf, 0, n)
                            received += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L || received == total) {
                                lastEmit = now
                                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                                val speed = (received / elapsedSec).toLong()
                                _transferProgress.value = TransferProgress(
                                    active = true,
                                    title = "Скачивание с ТВ: ${fileItem.name}",
                                    transferredBytes = received,
                                    totalBytes = total,
                                    bytesPerSec = speed
                                )
                            }
                        }
                    }
                    ok = true
                } finally {
                    finish(ok)
                }
                Result.success(fileItem.name)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            currentTransferCall = null
            _transferProgress.value = TransferProgress(active = false)
        }
    }

    suspend fun deleteRemoteFile(fileName: String): Result<Unit> = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext Result.failure(IllegalStateException("Не подключено"))
        try {
            val encodedName = URLEncoder.encode(fileName, "UTF-8")
            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/file?name=$encodedName")
                .header("X-TVLink-Pin", conn.pin)
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) Result.success(Unit)
                else Result.failure(Exception("HTTP ${resp.code}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun openRemoteFile(fileName: String): Result<Unit> = withContext(Dispatchers.IO) {
        val conn = connectedInfo() ?: return@withContext Result.failure(IllegalStateException("Не подключено"))
        try {
            val encodedName = URLEncoder.encode(fileName, "UTF-8")
            val req = Request.Builder()
                .url("http://${conn.ip}:${conn.httpPort}/api/open?name=$encodedName")
                .header("X-TVLink-Pin", conn.pin)
                .post(ByteArray(0).toRequestBody(null))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) Result.success(Unit)
                else Result.failure(Exception("HTTP ${resp.code}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun queryUriMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0) c.getString(nIdx)?.let { if (it.isNotBlank()) name = it }
                        if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                    }
                }
        } catch (_: Exception) {
        }
        if (size < 0L) {
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0L) size = afd.length
                }
            } catch (_: Exception) {
            }
        }
        return name to size
    }

    private fun openLocalDownloadStream(
        context: Context,
        fileName: String,
        mime: String
    ): Pair<OutputStream, (Boolean) -> Unit> {
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TV-Link/")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val os = resolver.openOutputStream(uri)
                if (os != null) {
                    return os to { ok ->
                        try {
                            os.flush()
                            os.close()
                        } catch (_: Exception) {
                        }
                        if (ok) {
                            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                            try {
                                resolver.update(uri, done, null, null)
                            } catch (_: Exception) {
                            }
                        } else {
                            try {
                                resolver.delete(uri, null, null)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        }

        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "TV-Link"
        ).let { pub ->
            if (pub.exists() || pub.mkdirs()) pub
            else File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "TV-Link").apply { mkdirs() }
        }
        val outFile = File(dir, safeName)
        val fos = FileOutputStream(outFile)
        return fos to { ok ->
            try {
                fos.flush()
                fos.close()
            } catch (_: Exception) {
            }
            if (ok) {
                try {
                    MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), null, null)
                } catch (_: Exception) {
                }
            } else {
                try {
                    outFile.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f МБ", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f ГБ", gb)
    }
}
