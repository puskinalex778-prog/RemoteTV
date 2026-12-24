package com.tvlink.phone

import com.tvlink.shared.TvLinkProtocol
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency binary TCP server on port 45896 for hardware H.264 screen mirroring.
 * Wire format per frame:
 *   [4 bytes big-endian width]
 *   [4 bytes big-endian height]
 *   [4 bytes big-endian payload length]
 *   [1 byte flags: bit0=CODEC_CONFIG(SPS/PPS), bit1=KEYFRAME]
 *   [N bytes H.264 Annex-B NAL data]
 */
object H264StreamServer {

    const val FLAG_CONFIG = 1
    const val FLAG_KEYFRAME = 2

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<ClientWriter>()

    @Volatile
    private var cachedConfig: ByteArray? = null
    @Volatile
    private var cachedWidth: Int = 720
    @Volatile
    private var cachedHeight: Int = 1280
    @Volatile
    private var onClientConnectedCallback: (() -> Unit)? = null

    private class ClientWriter(val socket: Socket, val dos: DataOutputStream)

    fun start(onClientConnected: () -> Unit) {
        onClientConnectedCallback = onClientConnected
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread {
            try {
                val ss = ServerSocket(TvLinkProtocol.PHONE_H264_PORT)
                ss.reuseAddress = true
                serverSocket = ss
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        sock.tcpNoDelay = true
                        sock.sendBufferSize = 256 * 1024
                        val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 65536))
                        val cw = ClientWriter(sock, dos)
                        clients.add(cw)
                        // Send cached SPS/PPS immediately so decoder initializes right away
                        val cfg = cachedConfig
                        if (cfg != null) {
                            sendToClient(cw, cachedWidth, cachedHeight, FLAG_CONFIG, cfg)
                        }
                        onClientConnectedCallback?.invoke()
                    } catch (_: Exception) {
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.apply {
            name = "RemoteTV-H264Server"
            isDaemon = true
            start()
        }
    }

    fun updateDimensions(width: Int, height: Int) {
        cachedWidth = width
        cachedHeight = height
    }

    fun broadcastFrame(width: Int, height: Int, flags: Int, data: ByteArray) {
        if ((flags and FLAG_CONFIG) != 0) {
            cachedConfig = data.copyOf()
            cachedWidth = width
            cachedHeight = height
        }
        if (clients.isEmpty()) return
        for (cw in clients) {
            if (!sendToClient(cw, width, height, flags, data)) {
                clients.remove(cw)
                try {
                    cw.socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun sendToClient(
        cw: ClientWriter,
        width: Int,
        height: Int,
        flags: Int,
        data: ByteArray
    ): Boolean {
        return try {
            synchronized(cw.dos) {
                cw.dos.writeInt(width)
                cw.dos.writeInt(height)
                cw.dos.writeInt(data.size)
                cw.dos.writeByte(flags)
                cw.dos.write(data)
                cw.dos.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        running.set(false)
        cachedConfig = null
        onClientConnectedCallback = null
        for (cw in clients) {
            try {
                cw.socket.close()
            } catch (_: Exception) {
            }
        }
        clients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }
}
