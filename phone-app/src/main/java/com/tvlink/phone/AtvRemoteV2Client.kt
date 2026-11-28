package com.tvlink.phone

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import javax.net.ssl.SSLSocket

sealed class NativeRemoteState {
    data object Idle : NativeRemoteState()
    data class Connecting(val ip: String) : NativeRemoteState()
    data class NeedsPairing(val ip: String) : NativeRemoteState()
    data class PairingCodeShown(val ip: String) : NativeRemoteState()
    data class Connected(val ip: String, val tvModel: String) : NativeRemoteState()
    data class Unavailable(val ip: String, val reason: String) : NativeRemoteState()
}

/**
 * Full implementation of Google Android TV Remote Protocol v2:
 * - Pairing over mTLS on TCP port 6467 (Polo protobuf + SHA-256 secret with 6-hex-char PIN shown on TV)
 * - Remote Control over mTLS on TCP port 6466 (RemoteMessage protobuf: hardware keycodes + IME text)
 */
object AtvRemoteV2Client {

    const val PORT_REMOTE = 6466
    const val PORT_PAIRING = 6467

    private const val FEATURE_PING = 1
    private const val FEATURE_KEY = 2
    private const val FEATURE_IME = 4
    private const val FEATURE_POWER = 32
    private const val FEATURE_VOLUME = 64
    private const val FEATURE_APP_LINK = 512
    private const val DESIRED_FEATURES =
        FEATURE_PING or FEATURE_KEY or FEATURE_IME or FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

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

    // Active pairing session state
    private var pairingSocket: SSLSocket? = null
    private var pairingInput: BufferedInputStream? = null
    private var pairingOutput: BufferedOutputStream? = null
    private var pairingClientCert: X509Certificate? = null
    private var pairingServerCert: X509Certificate? = null
    private var pairingIp: String = ""

    fun isConnected(): Boolean = _state.value is NativeRemoteState.Connected

    fun connect(context: Context, ip: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) return
        disconnect()
        currentIp = cleanIp
        _state.value = NativeRemoteState.Connecting(cleanIp)
        running.set(true)

        scope.launch {
            var sslSocket: SSLSocket? = null
            try {
                val (sslContext, _) = AtvCertStore.createSslContext(context.applicationContext)
                val rawSocket = Socket()
                rawSocket.tcpNoDelay = true
                rawSocket.keepAlive = true
                rawSocket.connect(InetSocketAddress(cleanIp, PORT_REMOTE), 4000)

                sslSocket = sslContext.socketFactory.createSocket(rawSocket, cleanIp, PORT_REMOTE, true) as SSLSocket
                sslSocket.useClientMode = true
                sslSocket.soTimeout = 20_000
                sslSocket.startHandshake()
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

                // Read loop handles server's initial RemoteConfigure -> RemoteSetActive -> RemoteStart + Pings
                while (running.get() && !sslSocket.isClosed) {
                    val frame = MiniProto.readFrame(input)
                    val msg = MiniProto.parse(frame)

                    when {
                        msg.hasField(1) -> {
                            // remote_configure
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
                                        writeStringField(6, "2.0.0")
                                    }
                                }
                            }
                            enqueueFrame(reply)
                        }
                        msg.hasField(2) -> {
                            // remote_set_active
                            val reply = MiniProto.build {
                                writeMessageField(2) {
                                    writeVarintField(1, activeFeatures)
                                }
                            }
                            enqueueFrame(reply)
                        }
                        msg.hasField(40) -> {
                            // remote_start
                            _state.value = NativeRemoteState.Connected(cleanIp, tvModel)
                        }
                        msg.hasField(8) -> {
                            // remote_ping_request -> immediately reply remote_ping_response
                            val pingVal = msg.getMessage(8)?.getInt(1, 0) ?: 0
                            val pong = MiniProto.build {
                                writeMessageField(9) {
                                    writeVarintField(1, pingVal)
                                }
                            }
                            enqueueFrame(pong)
                        }
                        msg.hasField(20) -> {
                            // remote_ime_key_inject
                            val inject = msg.getMessage(20)
                            val c1 = inject?.getMessage(1)?.getInt(1, 0) ?: 0
                            val c2 = inject?.getMessage(2)?.getInt(1, 0) ?: 0
                            imeCounter = c1
                            imeFieldCounter = c2
                            hasImeCounter = c1 != 0
                            hasImeFieldCounter = c2 != 0
                        }
                        msg.hasField(22) -> {
                            // remote_ime_show_request
                            val status = msg.getMessage(22)?.getMessage(2)
                            if (status != null) {
                                imeFieldCounter = status.getInt(1, imeFieldCounter)
                                hasImeFieldCounter = true
                            }
                        }
                        msg.hasField(21) -> {
                            // remote_ime_batch_edit
                            val batch = msg.getMessage(21)
                            if (batch != null) {
                                if (!hasImeCounter) imeCounter = batch.getInt(1, imeCounter)
                                if (!hasImeFieldCounter) imeFieldCounter = batch.getInt(2, imeFieldCounter)
                            }
                        }
                    }
                }

                writerThread.interrupt()
            } catch (e: Exception) {
                if (running.get()) {
                    // Check if port 6467 (pairing) is open -> means TV supports Google TV Remote v2, just needs pairing!
                    val pairingOpen = isPortOpen(cleanIp, PORT_PAIRING)
                    if (pairingOpen) {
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
                if (_state.value is NativeRemoteState.Connected || _state.value is NativeRemoteState.Connecting) {
                    _state.value = NativeRemoteState.NeedsPairing(cleanIp)
                }
            }
        }
    }

    fun disconnect() {
        running.set(false)
        outgoingQueue.clear()
        try {
            remoteSocket?.close()
        } catch (_: Exception) {
        }
        remoteSocket = null
        closePairingSocket()
        _state.value = NativeRemoteState.Idle
    }

    suspend fun startPairing(context: Context, ip: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanIp = ip.trim()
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

            // 1. Send PairingRequest
            val clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "RemoteTV" }
            val req = MiniProto.build {
                writeVarintField(1, 2) // protocol_version = 2
                writeVarintField(2, 200) // STATUS_OK
                writeMessageField(10) { // pairing_request
                    writeStringField(1, "atvremote")
                    writeStringField(2, clientName)
                }
            }
            MiniProto.writeFrame(output, req)

            // 2. Receive PairingRequestAck (11)
            val ack1 = MiniProto.parse(MiniProto.readFrame(input))
            if (ack1.getInt(2) != 200 || !ack1.hasField(11)) {
                throw IllegalStateException("ТВ отклонил запрос спаривания (status=${ack1.getInt(2)})")
            }

            // 3. Send Options (20): HEXADECIMAL (3), symbol_length = 6, ROLE_TYPE_INPUT (1)
            val opt = MiniProto.build {
                writeVarintField(1, 2)
                writeVarintField(2, 200)
                writeMessageField(20) {
                    writeMessageField(1) {
                        writeVarintField(1, 3) // ENCODING_TYPE_HEXADECIMAL
                        writeVarintField(2, 6) // 6 hex chars
                    }
                    writeVarintField(3, 1) // ROLE_TYPE_INPUT
                }
            }
            MiniProto.writeFrame(output, opt)

            // 4. Receive server Options (20)
            val srvOpt = MiniProto.parse(MiniProto.readFrame(input))
            if (srvOpt.getInt(2) != 200 || !srvOpt.hasField(20)) {
                throw IllegalStateException("Ошибка согласования параметров спаривания")
            }

            // 5. Send Configuration (30) -> TV displays 6-character HEX code on screen!
            val cfg = MiniProto.build {
                writeVarintField(1, 2)
                writeVarintField(2, 200)
                writeMessageField(30) {
                    writeMessageField(1) {
                        writeVarintField(1, 3) // HEXADECIMAL
                        writeVarintField(2, 6)
                    }
                    writeVarintField(2, 1) // ROLE_TYPE_INPUT
                }
            }
            MiniProto.writeFrame(output, cfg)

            // 6. Receive ConfigurationAck (31)
            val cfgAck = MiniProto.parse(MiniProto.readFrame(input))
            if (cfgAck.getInt(2) != 200 || !cfgAck.hasField(31)) {
                throw IllegalStateException("ТВ не подтвердил отображение кода")
            }

            pairingSocket = ssl
            pairingInput = input
            pairingOutput = output
            pairingClientCert = clientCert
            pairingServerCert = serverCert
            pairingIp = cleanIp
            _state.value = NativeRemoteState.PairingCodeShown(cleanIp)
            Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            Result.failure(e)
        }
    }

    suspend fun finishPairing(context: Context, rawPin: String): Result<Unit> = withContext(Dispatchers.IO) {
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
                writeVarintField(1, 2)
                writeVarintField(2, 200)
                writeMessageField(40) {
                    writeBytesField(1, hash)
                }
            }
            MiniProto.writeFrame(output, secretMsg)

            val secretAck = MiniProto.parse(MiniProto.readFrame(input))
            if (secretAck.getInt(2) != 200 || !secretAck.hasField(41)) {
                return@withContext Result.failure(IllegalStateException("ТВ отклонил код спаривания (status=${secretAck.getInt(2)})"))
            }

            closePairingSocket()
            // Now connect to Remote port 6466!
            connect(context.applicationContext, targetIp)
            Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            Result.failure(e)
        }
    }

    fun cancelPairing() {
        closePairingSocket()
        if (_state.value is NativeRemoteState.PairingCodeShown) {
            _state.value = NativeRemoteState.NeedsPairing(pairingIp)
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

    fun sendKey(keyName: String): Boolean {
        if (!isConnected()) return false
        val keyCode = mapKeyNameToAndroidKeyCode(keyName) ?: return false
        val msg = MiniProto.build {
            writeMessageField(10) {
                writeVarintField(1, keyCode)
                writeVarintField(2, 3) // SHORT press
            }
        }
        enqueueFrame(msg)
        return true
    }

    fun sendText(text: String, submit: Boolean = false): Boolean {
        if (!isConnected() || text.isEmpty()) return false
        val msg = MiniProto.build {
            writeMessageField(21) { // remote_ime_batch_edit
                writeVarintField(1, imeCounter)
                writeVarintField(2, imeFieldCounter)
                writeMessageField(3) { // edit_info
                    writeVarintField(1, 1) // insert = 1
                    writeMessageField(2) { // text_field_status (RemoteImeObject)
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

    private fun mapKeyNameToAndroidKeyCode(key: String): Int? = when (key.uppercase(Locale.US)) {
        "UP" -> 19            // KEYCODE_DPAD_UP
        "DOWN" -> 20          // KEYCODE_DPAD_DOWN
        "LEFT" -> 21          // KEYCODE_DPAD_LEFT
        "RIGHT" -> 22         // KEYCODE_DPAD_RIGHT
        "OK" -> 23            // KEYCODE_DPAD_CENTER
        "BACK", "ESCAPE" -> 4 // KEYCODE_BACK
        "HOME" -> 3           // KEYCODE_HOME
        "RECENTS" -> 187      // KEYCODE_APP_SWITCH
        "MENU" -> 82          // KEYCODE_MENU
        "POWER" -> 26         // KEYCODE_POWER
        "VOL_UP" -> 24        // KEYCODE_VOLUME_UP
        "VOL_DOWN" -> 25      // KEYCODE_VOLUME_DOWN
        "MUTE" -> 164         // KEYCODE_VOLUME_MUTE
        "PLAY_PAUSE" -> 85    // KEYCODE_MEDIA_PLAY_PAUSE
        "NEXT" -> 87          // KEYCODE_MEDIA_NEXT
        "PREV" -> 88          // KEYCODE_MEDIA_PREVIOUS
        "STOP" -> 86          // KEYCODE_MEDIA_STOP
        "ENTER" -> 66         // KEYCODE_ENTER
        "DEL" -> 67           // KEYCODE_DEL
        "SEARCH" -> 84        // KEYCODE_SEARCH
        "CH_UP" -> 166        // KEYCODE_CHANNEL_UP
        "CH_DOWN" -> 167      // KEYCODE_CHANNEL_DOWN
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
