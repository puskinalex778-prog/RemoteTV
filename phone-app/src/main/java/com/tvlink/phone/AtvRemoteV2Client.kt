package com.tvlink.phone

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

sealed class NativeRemoteState {
    data object Idle : NativeRemoteState()
    data class Connecting(val ip: String) : NativeRemoteState()
    data class NeedsPairing(val ip: String) : NativeRemoteState()
    data class PairingCodeShown(val ip: String) : NativeRemoteState()
    data class Connected(val ip: String, val tvModel: String) : NativeRemoteState()
    data class Disconnected(val ip: String) : NativeRemoteState()
    data class Unavailable(val ip: String, val reason: String) : NativeRemoteState()
}

/**
 * Full implementation of Google Android TV Remote Protocol v2:
 * - Pairing over mTLS on TCP port 6467 (Polo protobuf + SHA-256 secret with 6-hex-char PIN shown on TV)
 * - Remote Control over mTLS on TCP port 6466 (RemoteMessage protobuf: hardware keycodes + IME text + Voice)
 */
object AtvRemoteV2Client {

    const val PORT_REMOTE = 6466
    const val PORT_PAIRING = 6467

    private const val FEATURE_PING = 1
    private const val FEATURE_KEY = 2
    private const val FEATURE_IME = 4
    private const val FEATURE_VOICE = 8
    private const val FEATURE_POWER = 32
    private const val FEATURE_VOLUME = 64
    private const val FEATURE_APP_LINK = 512
    private const val DESIRED_FEATURES =
        FEATURE_PING or FEATURE_KEY or FEATURE_IME or FEATURE_VOICE or FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<NativeRemoteState>(NativeRemoteState.Idle)
    val state: StateFlow<NativeRemoteState> = _state

    private val outgoingQueue = LinkedBlockingQueue<ByteArray>()
    private val running = AtomicBoolean(false)
    private var remoteSocket: SSLSocket? = null

    @Volatile
    private var imeCounter: Int = 0
    @Volatile
    private var imeFieldCounter: Int = 0
    @Volatile
    private var hasImeCounter: Boolean = false
    @Volatile
    private var hasImeFieldCounter: Boolean = false
    @Volatile
    var currentIp: String = ""
        private set

    // Voice session coordination
    @Volatile
    private var pendingVoiceBegin: CompletableDeferred<Int>? = null
    @Volatile
    private var activeVoiceSessionId: Int? = null

    // Active pairing session state
    private var pairingSocket: SSLSocket? = null
    private var pairingInput: BufferedInputStream? = null
    private var pairingOutput: BufferedOutputStream? = null
    private var pairingClientCert: X509Certificate? = null
    private var pairingServerCert: X509Certificate? = null
    private var pairingIp: String = ""
    private var pairingUseFixed4: Boolean = false

    @Volatile
    var activePairingProtocol: Int = 2 // 1 = Polo JSON v1 (4-char HEX), 2 = Protobuf v2 (6-char HEX)
        private set

    fun isConnected(): Boolean =
        _state.value is NativeRemoteState.Connected || AtvRemoteV1Client.isConnected()

    fun connect(context: Context, ip: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) return
        val appCtx = context.applicationContext
        disconnect()
        currentIp = cleanIp
        _state.value = NativeRemoteState.Connecting(cleanIp)
        running.set(true)

        // If previously paired with v1, connect directly with v1 immediately!
        if (PhonePrefs.getAtvProtocolForIp(appCtx, cleanIp) == 1) {
            tryConnectV1(appCtx, cleanIp)
            return
        }

        scope.launch {
            var sslSocket: SSLSocket? = null
            var handshakeCompleted = false
            try {
                val (sslContext, _) = AtvCertStore.createSslContext(appCtx)
                val rawSocket = Socket()
                rawSocket.tcpNoDelay = true
                rawSocket.keepAlive = true
                rawSocket.connect(InetSocketAddress(cleanIp, PORT_REMOTE), 4000)

                sslSocket = sslContext.socketFactory.createSocket(rawSocket, cleanIp, PORT_REMOTE, true) as SSLSocket
                sslSocket.useClientMode = true
                // Short timeout for initial v2 server greeting so v1 TVs (where client speaks first) switch in 2.5s!
                sslSocket.soTimeout = 2500
                sslSocket.startHandshake()
                handshakeCompleted = true
                remoteSocket = sslSocket

                val input = BufferedInputStream(sslSocket.inputStream)
                val output = BufferedOutputStream(sslSocket.outputStream)

                var activeFeatures = DESIRED_FEATURES
                var tvModel = "Android TV"
                hasImeCounter = false
                hasImeFieldCounter = false
                imeCounter = 0
                imeFieldCounter = 0

                val writerThread = Thread {
                    try {
                        while (running.get() && !sslSocket.isClosed) {
                            val payload = outgoingQueue.poll(4, TimeUnit.SECONDS)
                            if (payload != null) {
                                synchronized(output) {
                                    MiniProto.writeFrame(output, payload)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        try {
                            sslSocket.close()
                        } catch (_: Exception) {
                        }
                    }
                }.apply {
                    name = "AtvRemoteV2-Writer"
                    isDaemon = true
                    start()
                }

                while (running.get() && !sslSocket.isClosed) {
                    val frame = MiniProto.readFrame(input)
                    val msg = MiniProto.parse(frame)

                    when {
                        msg.hasField(1) -> {
                            val cfg = msg.getMessage(1)
                            val serverFeatures = cfg?.getInt(1, DESIRED_FEATURES) ?: DESIRED_FEATURES
                            val devInfo = cfg?.getMessage(2)
                            val model = devInfo?.getString(1).orEmpty()
                            val vendor = devInfo?.getString(2).orEmpty()
                            if (model.isNotBlank()) {
                                tvModel = if (vendor.isNotBlank() && !model.startsWith(vendor, true)) {
                                    "$vendor $model"
                                } else {
                                    model
                                }
                            }
                            activeFeatures = DESIRED_FEATURES and serverFeatures
                            if (activeFeatures == 0) activeFeatures = FEATURE_PING or FEATURE_KEY

                            val reply = MiniProto.build {
                                writeMessageField(1) {
                                    writeVarintField(1, activeFeatures)
                                    writeMessageField(2) {
                                        writeStringField(1, Build.MODEL ?: "Android")
                                        writeStringField(2, Build.MANUFACTURER ?: "Phone")
                                        writeVarintField(3, 1)
                                        writeStringField(4, "1")
                                        writeStringField(5, "atvremote")
                                        writeStringField(6, "3.0.0")
                                    }
                                }
                            }
                            enqueueFrame(reply)
                        }
                        msg.hasField(2) -> {
                            val reply = MiniProto.build {
                                writeMessageField(2) {
                                    writeVarintField(1, activeFeatures)
                                }
                            }
                            enqueueFrame(reply)
                        }
                        msg.hasField(40) -> {
                            sslSocket.soTimeout = 20_000
                            PhonePrefs.setPairedForIp(appCtx, cleanIp, true)
                            PhonePrefs.setAtvProtocolForIp(appCtx, cleanIp, 2)
                            _state.value = NativeRemoteState.Connected(cleanIp, tvModel)
                        }
                        msg.hasField(8) -> {
                            val pingVal = msg.getMessage(8)?.getInt(1, 0) ?: 0
                            val pong = MiniProto.build {
                                writeMessageField(9) {
                                    writeVarintField(1, pingVal)
                                }
                            }
                            enqueueFrame(pong)
                        }
                        msg.hasField(20) -> {
                            val inject = msg.getMessage(20)
                            val c1 = inject?.getMessage(1)?.getInt(1, 0) ?: 0
                            val c2 = inject?.getMessage(2)?.getInt(1, 0) ?: 0
                            imeCounter = c1
                            imeFieldCounter = c2
                            hasImeCounter = c1 != 0
                            hasImeFieldCounter = c2 != 0
                        }
                        msg.hasField(22) -> {
                            val status = msg.getMessage(22)?.getMessage(2)
                            if (status != null) {
                                imeFieldCounter = status.getInt(1, imeFieldCounter)
                                hasImeFieldCounter = true
                            }
                        }
                        msg.hasField(21) -> {
                            val batch = msg.getMessage(21)
                            if (batch != null) {
                                if (!hasImeCounter) imeCounter = batch.getInt(1, imeCounter)
                                if (!hasImeFieldCounter) imeFieldCounter = batch.getInt(2, imeFieldCounter)
                            }
                        }
                        msg.hasField(30) -> {
                            // remote_voice_begin
                            val sessionId = msg.getMessage(30)?.getInt(1, 0) ?: 0
                            pendingVoiceBegin?.complete(sessionId)
                        }
                    }
                }

                writerThread.interrupt()
            } catch (e: Exception) {
                if (running.get()) {
                    // Before giving up on v2, try official Google Android TV Remote v1 binary protocol (port 6466)!
                    if (handshakeCompleted || PhonePrefs.isPairedForIp(appCtx, cleanIp)) {
                        tryConnectV1(appCtx, cleanIp)
                        return@launch
                    }
                    val pairingOpen = isPortOpen(cleanIp, PORT_PAIRING)
                    if (pairingOpen) {
                        if (e is SSLHandshakeException) {
                            PhonePrefs.setPairedForIp(appCtx, cleanIp, false)
                        }
                        _state.value = NativeRemoteState.NeedsPairing(cleanIp)
                    } else {
                        _state.value = NativeRemoteState.Unavailable(
                            cleanIp,
                            e.localizedMessage ?: "Служба Android TV Remote не найдена"
                        )
                    }
                }
            } finally {
                try {
                    sslSocket?.close()
                } catch (_: Exception) {
                }
                if (remoteSocket === sslSocket) remoteSocket = null
                running.set(false)
                outgoingQueue.clear()
                activeVoiceSessionId = null
                pendingVoiceBegin?.cancel()
                pendingVoiceBegin = null
                if (_state.value is NativeRemoteState.Connected || _state.value is NativeRemoteState.Connecting) {
                    _state.value = if (PhonePrefs.isPairedForIp(appCtx, cleanIp)) {
                        NativeRemoteState.Disconnected(cleanIp)
                    } else {
                        NativeRemoteState.NeedsPairing(cleanIp)
                    }
                }
            }
        }
    }

    private fun tryConnectV1(appCtx: Context, cleanIp: String) {
        running.set(false)
        AtvRemoteV1Client.connect(
            context = appCtx,
            ip = cleanIp,
            onConnected = { tvModel ->
                activePairingProtocol = 1
                PhonePrefs.setAtvProtocolForIp(appCtx, cleanIp, 1)
                _state.value = NativeRemoteState.Connected(cleanIp, tvModel)
            },
            onFailed = { wasConfigured ->
                if (wasConfigured) {
                    _state.value = NativeRemoteState.Disconnected(cleanIp)
                } else if (isPortOpen(cleanIp, PORT_PAIRING)) {
                    _state.value = NativeRemoteState.NeedsPairing(cleanIp)
                } else {
                    _state.value = NativeRemoteState.Unavailable(cleanIp, "Нет связи с Android TV Remote")
                }
            }
        )
    }

    fun disconnect() {
        running.set(false)
        outgoingQueue.clear()
        try {
            remoteSocket?.close()
        } catch (_: Exception) {
        }
        remoteSocket = null
        AtvRemoteV1Client.disconnect()
        closePairingSocket()
        _state.value = NativeRemoteState.Idle
    }

    suspend fun startPairing(context: Context, ip: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanIp = ip.trim()
        // 1. Try Google Android TV Remote v2 (Protobuf varint, 6-char HEX PIN)
        val v2Res = attemptStartPairing(context, cleanIp, useFixed4Framing = false)
        if (v2Res.isSuccess) {
            activePairingProtocol = 2
            return@withContext v2Res
        }
        // 2. Try official Google Android TV Remote v1 (Polo JSON, 4-char HEX PIN — used by X96Mini & Android 7-11!)
        val v1Res = AtvRemoteV1Client.startPairing(context, cleanIp)
        if (v1Res.isSuccess) {
            activePairingProtocol = 1
            _state.value = NativeRemoteState.PairingCodeShown(cleanIp)
            return@withContext v1Res
        }
        v1Res
    }

    private fun attemptStartPairing(context: Context, cleanIp: String, useFixed4Framing: Boolean): Result<Unit> {
        closePairingSocket()
        try {
            val (sslContext, clientCert) = AtvCertStore.createSslContext(context.applicationContext)
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(cleanIp, PORT_PAIRING), 5000)

            val ssl = sslContext.socketFactory.createSocket(raw, cleanIp, PORT_PAIRING, true) as SSLSocket
            ssl.useClientMode = true
            ssl.soTimeout = 15_000
            ssl.startHandshake()

            val serverCert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: throw IllegalStateException("Сертификат ТВ не получен")

            val input = BufferedInputStream(ssl.inputStream)
            val output = BufferedOutputStream(ssl.outputStream)

            fun sendFrame(data: ByteArray) {
                if (useFixed4Framing) MiniProto.writeFrameFixed4(output, data)
                else MiniProto.writeFrame(output, data)
            }

            val protoVer = if (useFixed4Framing) 1 else 2
            val clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "RemoteTV" }
            val req = MiniProto.build {
                writeVarintField(1, protoVer)
                writeVarintField(2, 200)
                writeMessageField(10) {
                    writeStringField(1, "atvremote")
                    writeStringField(2, clientName)
                }
            }
            sendFrame(req)

            val ack1 = MiniProto.parse(MiniProto.readFrame(input))
            val status1 = ack1.getInt(2)
            if ((status1 != 200 && status1 != 0) || !ack1.hasField(11)) {
                throw IllegalStateException("ТВ отклонил запрос спаривания (status=$status1)")
            }

            val opt = MiniProto.build {
                writeVarintField(1, protoVer)
                writeVarintField(2, 200)
                writeMessageField(20) {
                    writeMessageField(1) {
                        writeVarintField(1, 3)
                        writeVarintField(2, 6)
                    }
                    writeVarintField(3, 1)
                }
            }
            sendFrame(opt)

            val srvOpt = MiniProto.parse(MiniProto.readFrame(input))
            val status2 = srvOpt.getInt(2)
            if ((status2 != 200 && status2 != 0) || !srvOpt.hasField(20)) {
                throw IllegalStateException("Ошибка согласования параметров спаривания (status=$status2)")
            }

            val cfg = MiniProto.build {
                writeVarintField(1, protoVer)
                writeVarintField(2, 200)
                writeMessageField(30) {
                    writeMessageField(1) {
                        writeVarintField(1, 3)
                        writeVarintField(2, 6)
                    }
                    writeVarintField(2, 1)
                }
            }
            sendFrame(cfg)

            val cfgAck = MiniProto.parse(MiniProto.readFrame(input))
            val status3 = cfgAck.getInt(2)
            if ((status3 != 200 && status3 != 0) || !cfgAck.hasField(31)) {
                throw IllegalStateException("ТВ не подтвердил отображение кода (status=$status3)")
            }

            pairingSocket = ssl
            pairingInput = input
            pairingOutput = output
            pairingClientCert = clientCert
            pairingServerCert = serverCert
            pairingIp = cleanIp
            pairingUseFixed4 = useFixed4Framing
            _state.value = NativeRemoteState.PairingCodeShown(cleanIp)
            return Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            return Result.failure(e)
        }
    }

    suspend fun finishPairing(context: Context, rawPin: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (activePairingProtocol == 1) {
            val res = AtvRemoteV1Client.finishPairing(context, rawPin)
            if (res.isSuccess) {
                val target = currentIp.ifBlank { PhonePrefs.getLastIp(context) }
                tryConnectV1(context.applicationContext, target)
            }
            return@withContext res
        }
        val code = rawPin.trim().uppercase(Locale.US)
        if (code.length != 6 || !code.all { it in '0'..'9' || it in 'A'..'F' }) {
            return@withContext Result.failure(IllegalArgumentException("Введите ровно 6 символов (0-9, A-F) с экрана ТВ"))
        }

        val input = pairingInput ?: return@withContext Result.failure(IllegalStateException("Сессия спаривания закрыта. Попробуйте снова."))
        val output = pairingOutput ?: return@withContext Result.failure(IllegalStateException("Сессия спаривания закрыта"))
        val clientCert = pairingClientCert ?: return@withContext Result.failure(IllegalStateException("Нет сертификата клиента"))
        val serverCert = pairingServerCert ?: return@withContext Result.failure(IllegalStateException("Нет сертификата ТВ"))
        val targetIp = pairingIp

        try {
            val clientPub = clientCert.publicKey as RSAPublicKey
            val serverPub = serverCert.publicKey as RSAPublicKey

            val md = MessageDigest.getInstance("SHA-256")
            md.update(clientPub.modulus.toUnsignedBytes())
            md.update(clientPub.publicExponent.toUnsignedBytes())
            md.update(serverPub.modulus.toUnsignedBytes())
            md.update(serverPub.publicExponent.toUnsignedBytes())
            md.update(hexToBytes(code.substring(2, 6)))
            val hash = md.digest()

            val expectedByte0 = code.substring(0, 2).toInt(16).toByte()
            if (hash[0] != expectedByte0) {
                return@withContext Result.failure(IllegalArgumentException("Неверный код! Проверьте 6 символов на экране ТВ."))
            }

            val secretMsg = MiniProto.build {
                writeVarintField(1, if (pairingUseFixed4) 1 else 2)
                writeVarintField(2, 200)
                writeMessageField(40) {
                    writeBytesField(1, hash)
                }
            }
            if (pairingUseFixed4) {
                MiniProto.writeFrameFixed4(output, secretMsg)
            } else {
                MiniProto.writeFrame(output, secretMsg)
            }

            val secretAck = MiniProto.parse(MiniProto.readFrame(input))
            val secretStatus = secretAck.getInt(2)
            if ((secretStatus != 200 && secretStatus != 0) || !secretAck.hasField(41)) {
                return@withContext Result.failure(IllegalStateException("ТВ отклонил код спаривания (status=$secretStatus)"))
            }

            closePairingSocket()
            PhonePrefs.setPairedForIp(context.applicationContext, targetIp, true)
            connect(context.applicationContext, targetIp)
            Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            Result.failure(e)
        }
    }

    fun cancelPairing() {
        AtvRemoteV1Client.cancelPairing()
        closePairingSocket()
        if (_state.value is NativeRemoteState.PairingCodeShown) {
            _state.value = NativeRemoteState.NeedsPairing(pairingIp.ifBlank { currentIp })
        }
    }

    private fun closePairingSocket() {
        try {
            pairingSocket?.close()
        } catch (_: Exception) {
        }
        pairingSocket = null
        pairingInput = null
        pairingOutput = null
    }

    private fun enqueueFrame(payload: ByteArray) {
        if (!running.get()) return
        outgoingQueue.offer(payload)
    }

    fun sendKey(keyName: String, direction: Int = 3): Boolean {
        if (AtvRemoteV1Client.isConnected()) {
            return AtvRemoteV1Client.sendKey(keyName, direction)
        }
        if (!isConnected()) return false
        val keyCode = mapKeyNameToAndroidKeyCode(keyName) ?: return false
        val msg = MiniProto.build {
            writeMessageField(10) {
                writeVarintField(1, keyCode)
                writeVarintField(2, direction) // 1=START_LONG, 2=END_LONG, 3=SHORT
            }
        }
        enqueueFrame(msg)
        return true
    }

    fun launchAppLink(url: String): Boolean {
        if (!isConnected() || url.isBlank()) return false
        val msg = MiniProto.build {
            writeMessageField(90) { // remote_app_link_launch_request
                writeStringField(1, url)
            }
        }
        enqueueFrame(msg)
        return true
    }

    fun sendText(text: String, submit: Boolean = false): Boolean {
        if (AtvRemoteV1Client.isConnected()) {
            return AtvRemoteV1Client.sendText(text, submit)
        }
        if (!isConnected() || text.isEmpty()) return false
        val msg = MiniProto.build {
            writeMessageField(21) {
                writeVarintField(1, imeCounter)
                writeVarintField(2, imeFieldCounter)
                writeMessageField(3) {
                    writeVarintField(1, 1)
                    writeMessageField(2) {
                        writeVarintField(1, text.length)
                        writeVarintField(2, text.length)
                        writeStringField(3, text)
                    }
                }
            }
        }
        enqueueFrame(msg)
        if (submit) {
            sendKey("ENTER")
        }
        return true
    }

    // ---- Voice Search over Android TV Remote v2 ----

    suspend fun startVoiceSession(): Int? {
        if (!isConnected()) return null
        val deferred = CompletableDeferred<Int>()
        pendingVoiceBegin = deferred
        sendKey("SEARCH")
        val sessionId = withTimeoutOrNull(2500L) { deferred.await() }
        pendingVoiceBegin = null
        if (sessionId != null) {
            activeVoiceSessionId = sessionId
            val beginAck = MiniProto.build {
                writeMessageField(30) {
                    writeVarintField(1, sessionId)
                }
            }
            enqueueFrame(beginAck)
        }
        return sessionId
    }

    fun sendVoiceChunk(sessionId: Int, pcmBytes: ByteArray) {
        if (!isConnected()) return
        val minChunk = 8 * 1024
        val payload = if (pcmBytes.size < minChunk) {
            pcmBytes.copyOf(minChunk)
        } else {
            pcmBytes
        }
        val msg = MiniProto.build {
            writeMessageField(31) {
                writeVarintField(1, sessionId)
                writeBytesField(2, payload)
            }
        }
        enqueueFrame(msg)
    }

    fun endVoiceSession(sessionId: Int) {
        val msg = MiniProto.build {
            writeMessageField(32) {
                writeVarintField(1, sessionId)
            }
        }
        enqueueFrame(msg)
        if (activeVoiceSessionId == sessionId) {
            activeVoiceSessionId = null
        }
    }

    private fun mapKeyNameToAndroidKeyCode(key: String): Int? = when (key.uppercase(Locale.US)) {
        "UP" -> 19
        "DOWN" -> 20
        "LEFT" -> 21
        "RIGHT" -> 22
        "OK" -> 23
        "BACK", "ESCAPE" -> 4
        "HOME" -> 3
        "RECENTS" -> 187
        "MENU" -> 82
        "POWER" -> 26
        "VOL_UP" -> 24
        "VOL_DOWN" -> 25
        "MUTE" -> 164
        "PLAY_PAUSE" -> 85
        "NEXT" -> 87
        "PREV" -> 88
        "STOP" -> 86
        "ENTER" -> 66
        "DEL" -> 67
        "SEARCH" -> 84
        "CH_UP" -> 166
        "CH_DOWN" -> 167
        "INFO" -> 165
        "GUIDE" -> 172
        "0" -> 7
        "1" -> 8
        "2" -> 9
        "3" -> 10
        "4" -> 11
        "5" -> 12
        "6" -> 13
        "7" -> 14
        "8" -> 15
        "9" -> 16
        "SLEEP" -> 223
        "BTN_A" -> 96
        "BTN_B" -> 97
        "BTN_X" -> 99
        "BTN_Y" -> 100
        "BTN_L1" -> 102
        "BTN_R1" -> 103
        "BTN_START" -> 108
        "BTN_SELECT" -> 109
        else -> null
    }

    private fun isPortOpen(ip: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), 1500)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun BigInteger.toUnsignedBytes(): ByteArray {
        val raw = toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
