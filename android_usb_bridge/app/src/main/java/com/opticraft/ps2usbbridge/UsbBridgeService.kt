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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * OEA v2.2 USB AOA Bridge Service:
 * - Full USB frame reassembly + 512B chunk slicing
 * - Ordered per-socket executors (no scrambled packets on hit/place)
 * - Auto 1.2.5 (raw) / 1.8.9 (Netty) with manual override controls
 * - Toggleable entity/player translation & low-RAM mode
 * - Live timestamped event log for instant diagnostics
 */
class UsbBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.opticraft.ps2usbbridge.START"
        const val ACTION_STOP = "com.opticraft.ps2usbbridge.STOP"
        const val EXTRA_ACCESSORY = "accessory"
        private const val CHANNEL_ID = "opticraft_usb_bridge"
        private const val NOTIF_ID = 1001

        const val PROTO_AUTO = 0
        const val PROTO_FORCE_125 = 1
        const val PROTO_FORCE_189 = 2

        private const val MODE_UNKNOWN = 0
        private const val MODE_125 = 1
        private const val MODE_189 = 2
        private const val USB_OUT_CHUNK = 512

        val isConnected = AtomicBoolean(false)
        val statusText = AtomicReference("غير متصل")
        val rxBytes = AtomicLong(0)
        val txBytes = AtomicLong(0)
        val translatedPackets = AtomicLong(0)
        val activeSockets = AtomicInteger(0)

        // Runtime customization options (editable live from MainActivity)
        val protocolMode = AtomicInteger(PROTO_AUTO)
        val translateEntities = AtomicBoolean(true)
        val lowRamMode = AtomicBoolean(false)

        private val logDeque = ConcurrentLinkedDeque<String>()
        private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val serverModeCache = ConcurrentHashMap<String, Int>()

        fun addLog(msg: String) {
            val line = "[${timeFmt.format(Date())}] $msg"
            logDeque.addFirst(line)
            while (logDeque.size > 10) {
                logDeque.pollLast()
            }
        }

        fun getLogText(): String {
            return if (logDeque.isEmpty()) "لا توجد أحداث بعد..." else logDeque.joinToString("\n")
        }

        fun clearServerCache() {
            serverModeCache.clear()
            addLog("تم مسح ذاكرة السيرفرات المؤقتة")
        }

        fun resetCounters() {
            rxBytes.set(0)
            txBytes.set(0)
            translatedPackets.set(0)
            addLog("تم تصفير عدادات الشبكة")
        }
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
    private val socketExecutors = ConcurrentHashMap<Int, ExecutorService>()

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
            addLog("فشل فتح منفذ USB")
            updateNotification("فشل فتح منفذ USB Accessory")
            return
        }

        pfd = descriptor
        usbIn = FileInputStream(descriptor.fileDescriptor)
        usbOut = FileOutputStream(descriptor.fileDescriptor)
        running.set(true)
        isConnected.set(true)
        statusText.set("OEA v2.2 متصل — يدعم 1.2.5 + 1.8.9")
        addLog("تم الاتصال بـ PS2 عبر USB AOA")
        updateNotification("OEA v2.2 متصل — جاهز للعب")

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
                val stream = accum.toByteArray()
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
                    if (offset + total > stream.size) break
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
        } catch (e: IOException) {
            addLog("انقطع كابل USB: ${e.message ?: "closed"}")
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
                nettyBridges[frame.socketId]?.let { bridge ->
                    val data = frame.payload.copyOf()
                    val ex = socketExecutors.computeIfAbsent(frame.socketId) { Executors.newSingleThreadExecutor() }
                    ex.execute { bridge.feedFromPs2(data) }
                    return
                }
                tcpSockets[frame.socketId]?.let { sock ->
                    val data = frame.payload.copyOf()
                    val ex = socketExecutors.computeIfAbsent(frame.socketId) { Executors.newSingleThreadExecutor() }
                    ex.execute {
                        try {
                            sock.getOutputStream().write(data)
                            sock.getOutputStream().flush()
                        } catch (e: IOException) {
                            addLog("خطأ إرسال TCP #${frame.socketId}: ${e.message ?: "IO"}")
                            closeSocket(frame.socketId)
                            sendFrame(BridgeProtocol.CMD_CLOSE, frame.socketId)
                        }
                    }
                    return
                }
                pendingConns[frame.socketId]?.let { pc ->
                    if (pc.decided.compareAndSet(false, true)) {
                        val firstBytes = frame.payload.copyOf()
                        pool.execute { dispatchTcpFirstPacket(frame.socketId, pc.host, pc.port, firstBytes) }
                    }
                    return
                }
                udpSockets[frame.socketId]?.let { ds ->
                    try {
                        ds.send(DatagramPacket(frame.payload, frame.payload.size))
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
        val key = "${host.lowercase(Locale.US)}:$port"
        val firstPid = if (firstBytes.isNotEmpty()) firstBytes[0].toInt() and 0xFF else -1
        val forced = protocolMode.get()

        if (firstPid == 0xFE) {
            if (forced != PROTO_FORCE_189) {
                val raw125 = tryRaw125Ping(host, port, 7000)
                if (raw125 != null) {
                    serverModeCache[key] = MODE_125
                    statusText.set("متصل • $host [1.2.5 مباشر]")
                    addLog("فحص $host → 1.2.5 مباشر")
                    sendDataChunked(socketId, raw125)
                    closeSocket(socketId)
                    sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                    return
                }
            }
            if (forced != PROTO_FORCE_125) {
                val nettyResp = Netty189Ping.ping(host, port, 10000)
                if (nettyResp != null) {
                    serverModeCache[key] = MODE_189
                    statusText.set("متصل • $host [1.8.9 مترجم]")
                    addLog("فحص $host → 1.8.9 مترجم")
                    sendDataChunked(socketId, nettyResp)
                    closeSocket(socketId)
                    sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                    return
                }
            }
            statusText.set("تعذّر الوصول إلى $host:$port")
            addLog("فشل فحص $host:$port (بطء/إيقاف)")
            closeSocket(socketId)
            sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
            return
        }

        val use189 = when (forced) {
            PROTO_FORCE_189 -> firstPid == 0x02
            PROTO_FORCE_125 -> false
            else -> firstPid == 0x02 && (serverModeCache[key] ?: MODE_UNKNOWN) == MODE_189
        }

        if (use189) {
            statusText.set("دخول مترجم (1.8.9) → $host")
            addLog("بدء ترجمة 1.8.9 → $host:$port")
            val bridge = Netty189PlayBridge(
                socketId = socketId,
                host = host,
                port = port,
                sendToPs2 = { data -> sendDataChunked(socketId, data) },
                onClosed = {
                    nettyBridges.remove(socketId)
                    socketExecutors.remove(socketId)?.shutdownNow()
                    pendingConns.remove(socketId)
                    updateSocketCount()
                    sendFrame(BridgeProtocol.CMD_CLOSE, socketId)
                }
            )
            val ex = Executors.newSingleThreadExecutor()
            socketExecutors[socketId] = ex
            nettyBridges[socketId] = bridge
            pendingConns.remove(socketId)
            updateSocketCount()
            ex.execute { bridge.start(firstBytes) }
            return
        }

        if (firstPid == 0x02) {
            statusText.set("دخول مباشر (1.2.5) → $host")
            addLog("دخول مباشر 1.2.5 → $host:$port")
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
                if (n <= 0) {
                    addLog("أغلق السيرفر الاتصال #$socketId")
                    break
                }
                sendDataChunked(socketId, rx.copyOf(n))
            }
        } catch (e: Exception) {
            addLog("TCP #$socketId: ${e.message ?: "closed"}")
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
        val chunkSize = if (lowRamMode.get()) 384 else USB_OUT_CHUNK
        var off = 0
        while (off < data.size && running.get()) {
            val end = minOf(off + chunkSize, data.size)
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
            }
        }
    }

    private fun closeSocket(socketId: Int) {
        pendingConns.remove(socketId)
        socketExecutors.remove(socketId)?.shutdownNow()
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
        addLog("تم إيقاف الجسر")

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
            .setContentTitle("OEA v2.2 — OptiCraft PS2 Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
