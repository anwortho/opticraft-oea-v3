package com.opticraft.ps2usbbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * OEA v2.1 USB AOA Bridge Service:
 * - Full USB frame stream reassembly (fixes split-frame End of stream)
 * - 512-byte chunk slicing for PS2 USB 1.1 OHCI stability
 * - Non-blocking per-socket protocol detection (1.2.5 raw passthrough vs 1.8.9 Netty bridge)
 * - Higher timeouts (20s connect, keepAlive) for slow/mobile internet
 */
class UsbBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.opticraft.ps2usbbridge.START"
        const val ACTION_STOP = "com.opticraft.ps2usbbridge.STOP"
        const val EXTRA_ACCESSORY = "accessory"
        private const val CHANNEL_ID = "opticraft_usb_bridge"
        private const val NOTIF_ID = 1001

        private const val MODE_UNKNOWN = 0
        private const val MODE_125 = 1
        private const val MODE_189 = 2
        private const val USB_OUT_CHUNK = 512

        val isConnected = AtomicBoolean(false)
        val statusText = AtomicReference("غير متصل")
        val rxBytes = AtomicLong(0)
        val txBytes = AtomicLong(0)
        val activeSockets = AtomicInteger(0)
    }

    private data class PendingConn(
        val host: String,
        val port: Int,
        val decided: AtomicBoolean = AtomicBoolean(false)
    )

    private var pfd: ParcelFileDescriptor? = null
    private var usbIn: FileInputStream? = null
    private var usbOut: FileOutputStream? = null
    private val usbWriteLock = Any()
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    private val tcpSockets = ConcurrentHashMap<Int, Socket>()
    private val udpSockets = ConcurrentHashMap<Int, DatagramSocket>()
    private val pendingConns = ConcurrentHashMap<Int, PendingConn>()
    private val nettyBridges = ConcurrentHashMap<Int, Netty189PlayBridge>()
    private val nettyExecutors = ConcurrentHashMap<Int, java.util.concurrent.ExecutorService>()
    private val serverModeCache = ConcurrentHashMap<String, Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startForeground(NOTIF_ID, buildNotification("في انتظار اتصال PlayStation 2..."))
                val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(EXTRA_ACCESSORY, UsbAccessory::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(EXTRA_ACCESSORY)
                }
                if (accessory != null) {
                    startBridge(accessory)
                }
            }
        }
        return START_STICKY
    }

    private fun startBridge(accessory: UsbAccessory) {
        if (running.get()) return
        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        val descriptor = usbManager.openAccessory(accessory)
        if (descriptor == null) {
            statusText.set("فشل فتح منفذ USB Accessory")
            updateNotification("فشل فتح منفذ USB Accessory")
            return
        }

        pfd = descriptor
        usbIn = FileInputStream(descriptor.fileDescriptor)
        usbOut = FileOutputStream(descriptor.fileDescriptor)
        running.set(true)
        isConnected.set(true)
        statusText.set("OEA v2.1 متصل — يدعم 1.2.5 + 1.8.9")
        updateNotification("OEA v2.1 متصل — تمرير الإنترنت جاهز")

        pool.execute { readUsbLoop() }
    }

    private fun readUsbLoop() {
        val readBuf = ByteArray(2048)
        val accum = ByteArrayOutputStream(8192)
        try {
            while (running.get()) {
                val input = usbIn ?: break
                val n = input.read(readBuf)
                if (n < 0) break
                if (n == 0) continue
                txBytes.addAndGet(n.toLong())

                accum.write(readBuf, 0, n)
                var stream = accum.toByteArray()
                var offset = 0
                while (offset + BridgeProtocol.HEADER_SIZE <= stream.size) {
                    val b0 = stream[offset].toInt() and 0xFF
                    val b1 = stream[offset + 1].toInt() and 0xFF
                    if (b0 != 0x43 || b1 != 0x4F) {
                        offset++
                        continue
                    }
                    val frame = BridgeProtocol.decodeHeader(stream, offset)
                    if (frame == null) {
                        offset++
                        continue
                    }
                    val total = BridgeProtocol.HEADER_SIZE + frame.payload.size
                    if (offset + total > stream.size) {
                        break // Wait for next USB read chunk
                    }
                    System.arraycopy(stream, offset + BridgeProtocol.HEADER_SIZE, frame.payload, 0, frame.payload.size)
                    handlePs2Frame(frame)
                    offset += total
                }

                if (offset > 0) {
                    accum.reset()
                    if (offset < stream.size) {
                        accum.write(stream, offset, stream.size - offset)
                    }
                }
            }
        } catch (_: IOException) {
            // Cable unplugged
        } finally {
            stopBridge()
            stopSelf()
        }
    }

    private fun handlePs2Frame(frame: BridgeProtocol.Frame) {
        when (frame.cmd) {
            BridgeProtocol.CMD_CONNECT_TCP -> {
                val req = BridgeProtocol.decodeConnectPayload(frame.payload)
                if (req == null) {
                    sendFrame(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, byteArrayOf(1))
                    return
                }
                closeSocket(frame.socketId)
                pendingConns[frame.socketId] = PendingConn(req.host, req.port)
                updateSocketCount()
                // Reply OK immediately so PS2 starts sending 0xFE (ping) or 0x02 (join)
                sendFrame(BridgeProtocol.CMD_CONNECT_OK, frame.socketId)
            }
            BridgeProtocol.CMD_CONNECT_UDP -> {
                val req = BridgeProtocol.decodeConnectPayload(frame.payload)
                if (req == null) {
                    sendFrame(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, byteArrayOf(1))
                    return
                }
                pool.execute { openUdp(frame.socketId, req.host, req.port) }
            }
            BridgeProtocol.CMD_DATA -> {
                // 1) Already active Netty 1.8.9 bridge
                nettyBridges[frame.socketId]?.let { bridge ->
                    val data = frame.payload.copyOf()
                    nettyExecutors[frame.socketId]?.execute { bridge.feedFromPs2(data) }
                    return
                }
                // 2) Already active raw TCP socket
                tcpSockets[frame.socketId]?.let { sock ->
                    val data = frame.payload.copyOf()
                    val ex = nettyExecutors.computeIfAbsent(frame.socketId) { Executors.newSingleThreadExecutor() }
                    ex.execute {
                        try {
                            sock.getOutputStream().write(data)
                            sock.getOutputStream().flush()
                        } catch (_: IOException) {
                            closeSocket(frame.socketId)
                            sendFrame(BridgeProtocol.CMD_CLOSE, frame.socketId)
                        }
                    }
                    return
                }
                // 3) First packet on a newly opened virtual TCP socket -> detect ping vs join & 1.2.5 vs 1.8.9
                pendingConns[frame.socketId]?.let { pc ->
                    if (pc.decided.compareAndSet(false, true)) {
                        val firstBytes = frame.payload.copyOf()
                        pool.execute { dispatchTcpFirstPacket(frame.socketId, pc.host, pc.port, firstBytes) }
                    }
                    return
                }
                // 4) Active UDP socket
                udpSockets[frame.socketId]?.let { ds ->
                    try {
                        val pkt = DatagramPacket(frame.payload, frame.payload.size)
                        ds.send(pkt)
                    } catch (_: IOException) {
                        closeSocket(frame.socketId)
                        sendFrame(BridgeProtocol.CMD_CLOSE, frame.socketId)
                    }
                }
            }
            BridgeProtocol.CMD_CLOSE -> closeSocket(frame.socketId)
            BridgeProtocol.CMD_PING -> sendFrame(BridgeProtocol.CMD_PONG, frame.socketId)
        }
    }

    private fun dispatchTcpFirstPacket(socketId: Int, host: String, port: Int, firstBytes: ByteArray) {
        val key = "${host.lowercase()}:$port"
        val firstPid = if (firstBytes.isNotEmpty()) firstBytes[0].toInt() and 0xFF else -1

        // Server List Ping (0xFE)
        if (firstPid == 0xFE) {
            // Try fast raw 1.2.5 ping first so native servers like OCH SMP never get a 1.8.9 handshake
            val raw125 = tryRaw125Ping(host, port, 7000)
            if (raw125 != null) {
                serverModeCache[key] = MODE_125
                statusText.set("متصل • $host [1.2.5 مباشر]")
                sendDataChunked(socketId, raw125)
                closeSocket(socketId)
                sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                return
            }

            // Fallback: try Netty 1.8.9 (proto 47) status ping
            val nettyResp = Netty189Ping.ping(host, port, 10000)
            if (nettyResp != null) {
                serverModeCache[key] = MODE_189
                statusText.set("متصل • $host [1.8.9 مترجم]")
                sendDataChunked(socketId, nettyResp)
                closeSocket(socketId)
                sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                return
            }

            statusText.set("تعذّر الوصول إلى $host:$port")
            closeSocket(socketId)
            sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
            return
        }

        // Join Handshake (0x02) or other TCP traffic
        val cachedMode = serverModeCache[key] ?: MODE_UNKNOWN
        if (firstPid == 0x02 && cachedMode == MODE_189) {
            statusText.set("دخول مترجم (1.8.9) → $host")
            val bridge = Netty189PlayBridge(
                socketId = socketId,
                host = host,
                port = port,
                sendToPs2 = { data -> sendDataChunked(socketId, data) },
                onClosed = {
                    nettyBridges.remove(socketId)
                    pendingConns.remove(socketId)
                    updateSocketCount()
                    sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                }
            )
            val ex = Executors.newSingleThreadExecutor()
            nettyExecutors[socketId] = ex
            nettyBridges[socketId] = bridge
            pendingConns.remove(socketId)
            updateSocketCount()
            ex.execute { bridge.start(firstBytes) }
            return
        }

        // Default: pure raw TCP passthrough (1.2.5 native, e.g., OCH SMP)
        if (firstPid == 0x02) {
            statusText.set("دخول مباشر (1.2.5) → $host")
        }
        openRawTcp(socketId, host, port, firstBytes)
    }

    private fun tryRaw125Ping(host: String, port: Int, timeoutMs: Int): ByteArray? {
        var s: Socket? = null
        return try {
            s = Socket()
            s.tcpNoDelay = true
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(host, port), timeoutMs)
            val out = s.getOutputStream()
            out.write(byteArrayOf(0xFE.toByte()))
            out.flush()
            val inp = DataInputStream(s.getInputStream())
            val pid = inp.read()
            if (pid != 0xFF) return null
            val len = inp.readUnsignedShort()
            if (len > 512) return null
            val strBytes = ByteArray(len * 2)
            inp.readFully(strBytes)
            val resp = ByteArrayOutputStream(3 + strBytes.size)
            resp.write(0xFF)
            resp.write((len ushr 8) and 0xFF)
            resp.write(len and 0xFF)
            resp.write(strBytes)
            resp.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            try { s?.close() } catch (_: IOException) {}
        }
    }

    private fun openRawTcp(socketId: Int, host: String, port: Int, initialBytes: ByteArray) {
        try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 45000
            socket.connect(InetSocketAddress(host, port), 20000)

            pendingConns.remove(socketId)
            tcpSockets[socketId] = socket
            updateSocketCount()

            if (initialBytes.isNotEmpty()) {
                socket.getOutputStream().write(initialBytes)
                socket.getOutputStream().flush()
            }

            val rx = ByteArray(1024)
            val stream = socket.getInputStream()
            while (running.get() && !socket.isClosed) {
                val n = stream.read(rx)
                if (n <= 0) break
                sendDataChunked(socketId, rx.copyOf(n))
            }
        } catch (_: Exception) {
            // Will notify close in finally
        } finally {
            closeSocket(socketId)
            sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
        }
    }

    private fun openUdp(socketId: Int, host: String, port: Int) {
        closeSocket(socketId)
        try {
            val ds = DatagramSocket()
            ds.soTimeout = 20000
            ds.connect(InetAddress.getByName(host), port)
            udpSockets[socketId] = ds
            updateSocketCount()
            sendFrame(BridgeProtocol.CMD_CONNECT_OK, socketId)

            val rx = ByteArray(USB_OUT_CHUNK)
            val pkt = DatagramPacket(rx, rx.size)
            while (running.get() && !ds.isClosed) {
                ds.receive(pkt)
                if (pkt.length > 0) {
                    sendDataChunked(socketId, pkt.data.copyOfRange(0, pkt.length))
                }
            }
        } catch (_: Exception) {
            sendFrame(BridgeProtocol.CMD_CONNECT_ERR, socketId, byteArrayOf(3))
        } finally {
            closeSocket(socketId)
            sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
        }
    }

    private fun sendDataChunked(socketId: Int, data: ByteArray) {
        var off = 0
        while (off < data.size && running.get()) {
            val end = minOf(off + USB_OUT_CHUNK, data.size)
            sendFrame(BridgeProtocol.CMD_DATA, socketId, data.copyOfRange(off, end))
            off = end
        }
    }

    private fun sendFrame(cmd: Byte, socketId: Int, payload: ByteArray = ByteArray(0)) {
        val raw = BridgeProtocol.encodeFrame(cmd, socketId, payload)
        synchronized(usbWriteLock) {
            try {
                val out = usbOut ?: return
                out.write(raw)
                out.flush()
                rxBytes.addAndGet(raw.size.toLong())
            } catch (_: IOException) {
                // Handled by read loop cleanup
            }
        }
    }

    private fun closeSocket(socketId: Int) {
        pendingConns.remove(socketId)
        nettyExecutors.remove(socketId)?.shutdownNow()
        nettyBridges.remove(socketId)?.close()
        tcpSockets.remove(socketId)?.let { try { it.close() } catch (_: IOException) {} }
        udpSockets.remove(socketId)?.let { it.close() }
        updateSocketCount()
    }

    private fun updateSocketCount() {
        activeSockets.set(tcpSockets.size + udpSockets.size + nettyBridges.size + pendingConns.size)
    }

    private fun stopBridge() {
        if (!running.getAndSet(false)) return
        isConnected.set(false)
        statusText.set("تم قطع الاتصال")

        val allIds = (tcpSockets.keys + udpSockets.keys + nettyBridges.keys + pendingConns.keys).toSet()
        allIds.forEach { closeSocket(it) }

        try { usbIn?.close() } catch (_: IOException) {}
        try { usbOut?.close() } catch (_: IOException) {}
        try { pfd?.close() } catch (_: IOException) {}
        usbIn = null
        usbOut = null
        pfd = null
    }

    override fun onDestroy() {
        stopBridge()
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "جسر USB لـ OptiCraft PS2",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OEA v2.1 — OptiCraft PS2 Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
