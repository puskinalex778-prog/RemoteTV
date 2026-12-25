package com.tvlink.phone

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

/**
 * Full implementation of official Google Android TV Remote Protocol v1
 * (reverse-engineered from Google Android TV Remote Control v1.1.0):
 *  - Pairing: TCP port 6467 over mTLS using Polo JSON (4-byte big-endian length + JSON, 4-hex-char PIN)
 *  - Control: TCP port 6466 over mTLS using binary PacketEncoder (version=1, hardware KeyEvent & IME)
 */
object AtvRemoteV1Client {

    const val PORT_REMOTE = 6466
    const val PORT_PAIRING = 6467

    private val PACKET_PONG = byteArrayOf(1, 21, 0, 0)
    private val PACKET_PING = byteArrayOf(1, 20, 0, 0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val outgoingQueue = LinkedBlockingQueue<ByteArray>()
    private val running = AtomicBoolean(false)
    private var remoteSocket: SSLSocket? = null

    // Active Polo JSON v1 pairing session
    private var pairingSocket: SSLSocket? = null
    private var pairingDis: DataInputStream? = null
    private var pairingDos: DataOutputStream? = null
    private var pairingClientCert: X509Certificate? = null
    private var pairingServerCert: X509Certificate? = null
    private var pairingIp: String = ""

    fun isConnected(): Boolean = _connected.value

    fun connect(context: Context, ip: String, onConnected: (String) -> Unit, onFailed: (Boolean) -> Unit) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) return
        val appCtx = context.applicationContext
        disconnect()
        running.set(true)

        scope.launch {
            var sslSocket: SSLSocket? = null
            var configured = false
            try {
                val (sslContext, _) = AtvCertStore.createSslContext(appCtx)
                val rawSocket = Socket()
                rawSocket.tcpNoDelay = true
                rawSocket.keepAlive = true
                rawSocket.connect(InetSocketAddress(cleanIp, PORT_REMOTE), 4000)

                sslSocket = sslContext.socketFactory.createSocket(rawSocket, cleanIp, PORT_REMOTE, true) as SSLSocket
                sslSocket.useClientMode = true
                sslSocket.soTimeout = 15_000
                sslSocket.startHandshake()
                remoteSocket = sslSocket

                val dis = DataInputStream(BufferedInputStream(sslSocket.inputStream))
                val dos = DataOutputStream(BufferedOutputStream(sslSocket.outputStream))

                // Send v1 Configure packet immediately after TLS handshake
                val cfgPacket = encodeConfigurePacket("RemoteTV")
                dos.write(cfgPacket)
                dos.flush()

                val writerThread = Thread {
                    try {
                        while (running.get() && !sslSocket.isClosed) {
                            val pkt = outgoingQueue.poll(5, TimeUnit.SECONDS)
                            synchronized(dos) {
                                if (pkt != null) {
                                    dos.write(pkt)
                                } else {
                                    dos.write(PACKET_PING)
                                }
                                dos.flush()
                            }
                        }
                    } catch (_: Exception) {
                        try {
                            sslSocket.close()
                        } catch (_: Exception) {
                        }
                    }
                }.apply {
                    name = "AtvRemoteV1-Writer"
                    isDaemon = true
                    start()
                }

                // Read binary v1 packets: [version(1B), type(1B), length(2B big-endian), payload(len B)]
                while (running.get() && !sslSocket.isClosed) {
                    val version = dis.readUnsignedByte()
                    val type = dis.readUnsignedByte()
                    val payloadLen = dis.readUnsignedShort()
                    if (version != 1 || payloadLen > 65536) {
                        // Not a v1 binary server!
                        throw IllegalStateException("Not v1 binary stream (ver=$version)")
                    }
                    if (payloadLen > 0) {
                        val payload = ByteArray(payloadLen)
                        dis.readFully(payload)
                    }
                    when (type) {
                        7 -> {
                            // ENCODED_CONFIGURE_SUCCESS
                            configured = true
                            _connected.value = true
                            PhonePrefs.setPairedForIp(appCtx, cleanIp, true)
                            onConnected("Android TV (v1)")
                        }
                        20 -> {
                            // PING -> reply PONG immediately
                            enqueuePacket(PACKET_PONG)
                        }
                        21 -> {
                            // PONG
                            if (!configured) {
                                configured = true
                                _connected.value = true
                                PhonePrefs.setPairedForIp(appCtx, cleanIp, true)
                                onConnected("Android TV (v1)")
                            }
                        }
                    }
                }
                writerThread.interrupt()
            } catch (_: Exception) {
                if (running.get()) {
                    onFailed(configured)
                }
            } finally {
                try {
                    sslSocket?.close()
                } catch (_: Exception) {
                }
                if (remoteSocket === sslSocket) remoteSocket = null
                running.set(false)
                _connected.value = false
                outgoingQueue.clear()
            }
        }
    }

    fun disconnect() {
        running.set(false)
        _connected.value = false
        outgoingQueue.clear()
        try {
            remoteSocket?.close()
        } catch (_: Exception) {
        }
        remoteSocket = null
        closePairingSocket()
    }

    // ---- Polo JSON v1 Pairing (Port 6467, 4-hex-char PIN) ----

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

            val dis = DataInputStream(BufferedInputStream(ssl.inputStream))
            val dos = DataOutputStream(BufferedOutputStream(ssl.outputStream))

            val clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "RemoteTV" }

            // 1. PAIRING_REQUEST (type=10)
            writeJsonOuter(
                dos,
                type = 10,
                payload = JSONObject().apply {
                    put("service_name", "androidtvremote")
                    put("client_name", clientName)
                }
            )

            // 2. Expect PAIRING_REQUEST_ACK (type=11)
            val ack1 = readJsonOuter(dis)
            if (ack1.optInt("status") != 200 || ack1.optInt("type") != 11) {
                throw IllegalStateException("v1 PAIRING_REQUEST_ACK error: $ack1")
            }

            // 3. OPTIONS (type=20): HEXADECIMAL (3), symbol_length = 4
            val hexEncoding = JSONObject().apply {
                put("type", 3)
                put("symbol_length", 4)
            }
            writeJsonOuter(
                dos,
                type = 20,
                payload = JSONObject().apply {
                    put("input_encodings", JSONArray().put(hexEncoding))
                    put("output_encodings", JSONArray().put(hexEncoding))
                    put("preferred_role", 1) // INPUT
                }
            )

            // 4. Expect server OPTIONS (type=20)
            val srvOpt = readJsonOuter(dis)
            if (srvOpt.optInt("status") != 200 || srvOpt.optInt("type") != 20) {
                throw IllegalStateException("v1 OPTIONS error: $srvOpt")
            }

            // 5. CONFIGURATION (type=30) -> TV displays 4-character HEX PIN!
            writeJsonOuter(
                dos,
                type = 30,
                payload = JSONObject().apply {
                    put("encoding", JSONObject().apply {
                        put("type", 3)
                        put("symbol_length", 4)
                    })
                    put("client_role", 1) // INPUT
                }
            )

            // 6. Expect CONFIGURATION_ACK (type=31)
            val cfgAck = readJsonOuter(dis)
            if (cfgAck.optInt("status") != 200 || cfgAck.optInt("type") != 31) {
                throw IllegalStateException("v1 CONFIGURATION_ACK error: $cfgAck")
            }

            pairingSocket = ssl
            pairingDis = dis
            pairingDos = dos
            pairingClientCert = clientCert
            pairingServerCert = serverCert
            pairingIp = cleanIp
            Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            Result.failure(e)
        }
    }

    suspend fun finishPairing(context: Context, rawPin: String): Result<Unit> = withContext(Dispatchers.IO) {
        val code = rawPin.trim().uppercase(Locale.US)
        if (code.length != 4 || !code.all { it in '0'..'9' || it in 'A'..'F' }) {
            return@withContext Result.failure(IllegalArgumentException("Введите ровно 4 символа (0-9, A-F) с экрана ТВ"))
        }

        val dis = pairingDis ?: return@withContext Result.failure(IllegalStateException("Сессия спаривания закрыта"))
        val dos = pairingDos ?: return@withContext Result.failure(IllegalStateException("Сессия спаривания закрыта"))
        val clientCert = pairingClientCert ?: return@withContext Result.failure(IllegalStateException("Нет сертификата клиента"))
        val serverCert = pairingServerCert ?: return@withContext Result.failure(IllegalStateException("Нет сертификата ТВ"))
        val targetIp = pairingIp

        try {
            val clientPub = clientCert.publicKey as RSAPublicKey
            val serverPub = serverCert.publicKey as RSAPublicKey

            val nonce = hexToBytes(code.substring(2, 4))
            val md = MessageDigest.getInstance("SHA-256")
            md.update(clientPub.modulus.toUnsignedBytes())
            md.update(clientPub.publicExponent.toUnsignedBytes())
            md.update(serverPub.modulus.toUnsignedBytes())
            md.update(serverPub.publicExponent.toUnsignedBytes())
            md.update(nonce)
            val alpha = md.digest()

            val expectedByte0 = code.substring(0, 2).toInt(16).toByte()
            if (alpha[0] != expectedByte0) {
                return@withContext Result.failure(IllegalArgumentException("Неверный 4-значный код! Проверьте экран ТВ."))
            }

            // Send SECRET (type=40) with Base64-encoded alpha
            val secretB64 = Base64.encodeToString(alpha, Base64.NO_WRAP)
            writeJsonOuter(
                dos,
                type = 40,
                payload = JSONObject().put("secret", secretB64)
            )

            // Expect SECRET_ACK (type=41)
            val ack = readJsonOuter(dis)
            if (ack.optInt("status") != 200 || ack.optInt("type") != 41) {
                return@withContext Result.failure(IllegalStateException("ТВ отклонил код спаривания (status=${ack.optInt("status")})"))
            }

            closePairingSocket()
            PhonePrefs.setPairedForIp(context.applicationContext, targetIp, true)
            Result.success(Unit)
        } catch (e: Exception) {
            closePairingSocket()
            Result.failure(e)
        }
    }

    fun cancelPairing() {
        closePairingSocket()
    }

    private fun closePairingSocket() {
        try {
            pairingSocket?.close()
        } catch (_: Exception) {
        }
        pairingSocket = null
        pairingDis = null
        pairingDos = null
    }

    private fun writeJsonOuter(dos: DataOutputStream, type: Int, payload: JSONObject) {
        val outer = JSONObject().apply {
            put("protocol_version", 1)
            put("status", 200)
            put("type", type)
            put("payload", payload)
        }
        val bytes = outer.toString().toByteArray(Charsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
        dos.flush()
    }

    private fun readJsonOuter(dis: DataInputStream): JSONObject {
        val len = dis.readInt()
        if (len <= 0 || len > 1024 * 1024) {
            throw IllegalStateException("Invalid Polo JSON length: $len")
        }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return JSONObject(String(buf, Charsets.UTF_8))
    }

    // ---- Binary PacketEncoder v1 ----

    private fun enqueuePacket(packet: ByteArray) {
        if (!running.get()) return
        outgoingQueue.offer(packet)
    }

    private fun encodeConfigurePacket(descriptor: String): ByteArray {
        val descBytes = descriptor.toByteArray(Charsets.UTF_8)
        val payloadSize = 4 + 4 + 1 + 1 + 1 + 1 + (1 + 4 + descBytes.size)
        val bb = ByteBuffer.allocate(4 + payloadSize)
        bb.put(1) // version
        bb.put(0) // PACKET_TYPE_CONFIGURE
        bb.putShort(payloadSize.toShort())
        bb.putInt(0) // maxWidth
        bb.putInt(0) // maxHeight
        bb.put(32) // maxPointers
        bb.put(3)  // capabilities
        bb.put(0)
        bb.put(0)
        bb.put(0) // not null CharSequence
        bb.putInt(descBytes.size)
        bb.put(descBytes)
        return bb.array()
    }

    private fun encodeKeyEventPacket(action: Int, keyCode: Int): ByteArray {
        val payloadSize = 8 + 4 + 4
        val bb = ByteBuffer.allocate(4 + payloadSize)
        bb.put(1) // version
        bb.put(2) // PACKET_TYPE_KEY_EVENT
        bb.putShort(payloadSize.toShort())
        bb.putLong(SystemClock.uptimeMillis())
        bb.putInt(action) // 0 = ACTION_DOWN, 1 = ACTION_UP
        bb.putInt(keyCode)
        return bb.array()
    }

    fun sendKey(keyName: String, direction: Int = 3): Boolean {
        if (!isConnected()) return false
        val keyCode = mapKeyNameToAndroidKeyCode(keyName) ?: return false
        when (direction) {
            1 -> enqueuePacket(encodeKeyEventPacket(0, keyCode)) // START_LONG -> DOWN
            2 -> enqueuePacket(encodeKeyEventPacket(1, keyCode)) // END_LONG -> UP
            else -> {
                enqueuePacket(encodeKeyEventPacket(0, keyCode)) // DOWN
                enqueuePacket(encodeKeyEventPacket(1, keyCode)) // UP
            }
        }
        return true
    }

    fun sendText(text: String, submit: Boolean = false): Boolean {
        if (!isConnected() || text.isEmpty()) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        val payloadSize = 1 + 1 + 4 + bytes.size + 4
        val bb = ByteBuffer.allocate(4 + payloadSize)
        bb.put(1)  // version
        bb.put(18) // PACKET_TYPE_IME
        bb.putShort(payloadSize.toShort())
        bb.put(3)  // commitText
        bb.put(0)  // non-null CharSequence
        bb.putInt(bytes.size)
        bb.put(bytes)
        bb.putInt(1) // newCursorPosition
        enqueuePacket(bb.array())
        if (submit) {
            sendKey("ENTER")
        }
        return true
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
