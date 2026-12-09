package com.avestv.protocol

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private sealed interface QueueItem {
    class Data(val bytes: ByteArray) : QueueItem
    data object Fin : QueueItem
    data object Rst : QueueItem
}

private class TunnelSession(
    val streamId: Int,
) {
    val queue = LinkedBlockingQueue<QueueItem>(32)
    val localReadEof = AtomicBoolean(false)
    val remoteFin = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    @Volatile
    var closeable: Closeable? = null
    @Volatile
    var readTimeoutMs: Long = 0L
}

private class SessionInputStream(
    private val session: TunnelSession,
) : InputStream() {
    private var current: ByteArray? = null
    private var offset: Int = 0
    private var eof: Boolean = false

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n == -1) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (eof) return -1
        while (current == null || offset >= current!!.size) {
            if (session.closed.get()) {
                eof = true
                return -1
            }
            val item = try {
                val timeoutMs = session.readTimeoutMs
                if (timeoutMs > 0L) {
                    session.queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
                        ?: throw java.net.SocketTimeoutException("USB tunnel stream idle timeout")
                } else {
                    session.queue.take()
                }
            } catch (_: InterruptedException) {
                eof = true
                return -1
            }
            when (item) {
                is QueueItem.Data -> {
                    if (item.bytes.isNotEmpty()) {
                        current = item.bytes
                        offset = 0
                    }
                }
                QueueItem.Fin -> {
                    session.remoteFin.set(true)
                    eof = true
                    return -1
                }
                QueueItem.Rst -> {
                    eof = true
                    return -1
                }
            }
        }
        val buf = current!!
        val count = minOf(len, buf.size - offset)
        System.arraycopy(buf, offset, b, off, count)
        offset += count
        if (offset >= buf.size) {
            current = null
        }
        return count
    }
}

private class SessionOutputStream(
    private val session: TunnelSession,
    private val sendData: (ByteArray, Int, Int) -> Boolean,
    private val sendFin: () -> Unit,
) : OutputStream() {
    override fun write(b: Int) {
        val single = byteArrayOf(b.toByte())
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (session.closed.get()) throw IOException("USB tunnel session closed")
        var pos = off
        var remaining = len
        while (remaining > 0) {
            val chunk = minOf(remaining, UsbFrameCodec.MAX_PAYLOAD_BYTES)
            if (!sendData(b, pos, chunk)) {
                throw IOException("USB tunnel write failed")
            }
            pos += chunk
            remaining -= chunk
        }
    }

    override fun close() {
        if (!session.closed.get() && session.localReadEof.compareAndSet(false, true)) {
            sendFin()
        }
    }
}

/**
 * Shared multiplexed stream engine over a bidirectional USB byte stream.
 */
private class MultiplexTunnelCore(
    private val usbIn: InputStream,
    private val usbOut: OutputStream,
    private val threadPrefix: String,
    private val onRemoteOpen: (streamId: Int) -> Unit,
    private val onClosed: (() -> Unit)?,
) : Closeable {

    val running = AtomicBoolean(false)
    val sessions = ConcurrentHashMap<Int, TunnelSession>()
    val executor: ExecutorService = ThreadPoolExecutor(
        16,
        16,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
    ) { r ->
        Thread(r, "$threadPrefix-worker").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val writeLock = Any()
    private val writeScratch = ByteArray(UsbFrameCodec.MAX_FRAME_BYTES)
    private val closeNotified = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun startReader() {
        if (!running.compareAndSet(false, true)) return
        readerThread = Thread({
            val headerBuf = ByteArray(UsbFrameCodec.HEADER_SIZE)
            try {
                while (running.get()) {
                    val frame = UsbFrameCodec.readFrame(usbIn, headerBuf) ?: break
                    dispatchFrame(frame)
                }
            } catch (_: Exception) {
                // USB stream closed or reset
            } finally {
                close()
            }
        }, "$threadPrefix-usb-reader").apply {
            isDaemon = true
            start()
        }
    }

    fun sendFrame(type: Byte, streamId: Int, payload: ByteArray = UsbFrame.EMPTY_PAYLOAD): Boolean =
        sendFrameSlice(type, streamId, payload, 0, payload.size)

    fun sendFrameSlice(
        type: Byte,
        streamId: Int,
        payload: ByteArray,
        offset: Int,
        length: Int,
    ): Boolean {
        if (!running.get()) return false
        return try {
            synchronized(writeLock) {
                if (!running.get()) return false
                UsbFrameCodec.writeFrame(usbOut, type, streamId, payload, offset, length, writeScratch)
            }
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    fun attachAndPumpSocket(session: TunnelSession, socket: Socket) {
        if (session.closed.get() || !running.get()) {
            runCatching { socket.close() }
            return
        }
        session.closeable = socket
        executor.execute { pumpSocketReads(session, socket) }
        executor.execute { pumpSocketWrites(session, socket) }
    }

    fun attachAndHandleStream(
        session: TunnelSession,
        streamHandler: (InputStream, OutputStream, (Int) -> Unit) -> Unit,
    ) {
        if (session.closed.get() || !running.get()) {
            closeSessionLocally(session)
            return
        }
        executor.execute {
            val sessIn = SessionInputStream(session)
            val sessOut = SessionOutputStream(
                session = session,
                sendData = { buf, off, len -> sendFrameSlice(UsbFrameCodec.TYPE_DATA, session.streamId, buf, off, len) },
                sendFin = { sendFrame(UsbFrameCodec.TYPE_FIN, session.streamId) },
            )
            try {
                streamHandler(sessIn, sessOut) { ms -> session.readTimeoutMs = ms.toLong() }
                if (!session.closed.get() && session.localReadEof.compareAndSet(false, true)) {
                    sendFrame(UsbFrameCodec.TYPE_FIN, session.streamId)
                }
            } catch (_: Exception) {
                if (!session.closed.get() && running.get()) {
                    resetSession(session.streamId, notifyRemote = true)
                }
            } finally {
                sessions.remove(session.streamId)
                closeSessionLocally(session)
            }
        }
    }

    fun resetSession(streamId: Int, notifyRemote: Boolean) {
        val session = sessions.remove(streamId)
        if (session != null) {
            closeSessionLocally(session)
        }
        if (notifyRemote) {
            sendFrame(UsbFrameCodec.TYPE_RST, streamId)
        }
    }

    private fun dispatchFrame(frame: UsbFrame) {
        when (frame.type) {
            UsbFrameCodec.TYPE_OPEN -> onRemoteOpen(frame.streamId)
            UsbFrameCodec.TYPE_DATA -> offerWithBackpressure(frame.streamId, QueueItem.Data(frame.payload))
            UsbFrameCodec.TYPE_FIN -> offerWithBackpressure(frame.streamId, QueueItem.Fin)
            UsbFrameCodec.TYPE_RST -> resetSession(frame.streamId, notifyRemote = false)
            UsbFrameCodec.TYPE_PING -> sendFrame(UsbFrameCodec.TYPE_PONG, 0)
            UsbFrameCodec.TYPE_PONG -> Unit
        }
    }

    private fun offerWithBackpressure(streamId: Int, item: QueueItem) {
        val session = sessions[streamId] ?: return
        if (session.closed.get()) return
        if (session.queue.offer(item)) return
        val accepted = try {
            session.queue.offer(item, 5L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!accepted && !session.closed.get() && running.get()) {
            resetSession(streamId, notifyRemote = true)
        }
    }

    private fun pumpSocketReads(session: TunnelSession, socket: Socket) {
        val buf = ByteArray(UsbFrameCodec.MAX_PAYLOAD_BYTES)
        try {
            val input = socket.getInputStream()
            while (running.get() && !session.closed.get()) {
                val n = input.read(buf)
                if (n == -1) {
                    sendFrame(UsbFrameCodec.TYPE_FIN, session.streamId)
                    session.localReadEof.set(true)
                    checkBothDirectionsDone(session)
                    return
                }
                if (n > 0) {
                    val sent = sendFrameSlice(UsbFrameCodec.TYPE_DATA, session.streamId, buf, 0, n)
                    if (!sent) return
                }
            }
        } catch (_: IOException) {
            if (!session.closed.get() && running.get()) {
                resetSession(session.streamId, notifyRemote = true)
            }
        }
    }

    private fun pumpSocketWrites(session: TunnelSession, socket: Socket) {
        try {
            val output = socket.getOutputStream()
            while (running.get() && !session.closed.get()) {
                when (val item = session.queue.take()) {
                    is QueueItem.Data -> {
                        output.write(item.bytes)
                        if (session.queue.isEmpty()) output.flush()
                    }
                    QueueItem.Fin -> {
                        output.flush()
                        runCatching { socket.shutdownOutput() }
                        session.remoteFin.set(true)
                        checkBothDirectionsDone(session)
                        return
                    }
                    QueueItem.Rst -> return
                }
            }
        } catch (_: InterruptedException) {
            // shutting down
        } catch (_: IOException) {
            if (!session.closed.get() && running.get()) {
                resetSession(session.streamId, notifyRemote = true)
            }
        }
    }

    private fun checkBothDirectionsDone(session: TunnelSession) {
        if (session.localReadEof.get() && session.remoteFin.get()) {
            sessions.remove(session.streamId)
            closeSessionLocally(session)
        }
    }

    private fun closeSessionLocally(session: TunnelSession) {
        if (!session.closed.compareAndSet(false, true)) return
        session.queue.clear()
        session.queue.offer(QueueItem.Rst)
        runCatching { session.closeable?.close() }
        session.closeable = null
    }

    override fun close() {
        running.set(false)
        val all = sessions.keys.toList()
        for (id in all) {
            sessions.remove(id)?.let { closeSessionLocally(it) }
        }
        runCatching { usbIn.close() }
        runCatching { usbOut.close() }
        executor.shutdownNow()
        if (closeNotified.compareAndSet(false, true)) {
            onClosed?.invoke()
        }
    }
}

/**
 * Phone-side local HTTP proxy that tunnels TCP connections to `127.0.0.1:[localPort]`
 * across a USB AOA stream to the TV's [UsbTunnelHostBridge].
 */
class UsbTunnelClientBridge(
    usbIn: InputStream,
    usbOut: OutputStream,
    bindPort: Int = 0,
    onClosed: (() -> Unit)? = null,
) : Closeable {

    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress("127.0.0.1", bindPort))
    }

    val localPort: Int
        get() = serverSocket.localPort

    private val nextStreamId = AtomicInteger(1)
    private var acceptThread: Thread? = null
    private var pingThread: Thread? = null

    private val core = MultiplexTunnelCore(
        usbIn = usbIn,
        usbOut = usbOut,
        threadPrefix = "avestv-usb-client",
        onRemoteOpen = { streamId -> resetUnknownOpen(streamId) },
        onClosed = {
            runCatching { serverSocket.close() }
            onClosed?.invoke()
        },
    )

    private fun resetUnknownOpen(streamId: Int) {
        core.sendFrame(UsbFrameCodec.TYPE_RST, streamId)
    }

    fun start() {
        core.startReader()
        acceptThread = Thread({
            while (core.running.get()) {
                try {
                    val socket = serverSocket.accept()
                    socket.tcpNoDelay = true
                    socket.soTimeout = 60_000
                    val streamId = nextStreamId.getAndIncrement()
                    val session = TunnelSession(streamId)
                    core.sessions[streamId] = session
                    if (!core.sendFrame(UsbFrameCodec.TYPE_OPEN, streamId)) {
                        core.resetSession(streamId, notifyRemote = false)
                        runCatching { socket.close() }
                        break
                    }
                    core.attachAndPumpSocket(session, socket)
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!core.running.get()) break
                }
            }
        }, "avestv-usb-client-accept").apply {
            isDaemon = true
            start()
        }
        pingThread = Thread({
            while (core.running.get()) {
                try {
                    Thread.sleep(5_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!core.running.get()) break
                core.sendFrame(UsbFrameCodec.TYPE_PING, 0)
            }
        }, "avestv-usb-client-ping").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
        pingThread?.interrupt()
        core.close()
    }
}

/**
 * TV-side tunnel endpoint that receives multiplexed streams from USB AOA
 * and forwards each stream either in-process via [streamHandler] or to `[targetHost]:[targetPort]`.
 */
class UsbTunnelHostBridge private constructor(
    usbIn: InputStream,
    usbOut: OutputStream,
    private val targetPort: Int,
    private val targetHost: String,
    private val streamHandler: ((InputStream, OutputStream, (Int) -> Unit) -> Unit)?,
    onClosed: (() -> Unit)? = null,
) : Closeable {

    constructor(
        usbIn: InputStream,
        usbOut: OutputStream,
        targetPort: Int,
        targetHost: String = "127.0.0.1",
        onClosed: (() -> Unit)? = null,
    ) : this(usbIn, usbOut, targetPort, targetHost, null, onClosed)

    constructor(
        usbIn: InputStream,
        usbOut: OutputStream,
        streamHandler: (InputStream, OutputStream, (Int) -> Unit) -> Unit,
        onClosed: (() -> Unit)? = null,
    ) : this(usbIn, usbOut, 0, "127.0.0.1", streamHandler, onClosed)

    private lateinit var core: MultiplexTunnelCore

    init {
        core = MultiplexTunnelCore(
            usbIn = usbIn,
            usbOut = usbOut,
            threadPrefix = "avestv-usb-host",
            onRemoteOpen = { streamId -> handleOpen(streamId) },
            onClosed = onClosed,
        )
    }

    fun start() {
        core.startReader()
    }

    private fun handleOpen(streamId: Int) {
        val session = TunnelSession(streamId)
        core.sessions[streamId] = session
        val directHandler = streamHandler
        if (directHandler != null) {
            core.attachAndHandleStream(session, directHandler)
            return
        }
        core.executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(targetHost, targetPort), 3_000)
                socket.soTimeout = 60_000
                core.attachAndPumpSocket(session, socket)
            } catch (_: Exception) {
                core.resetSession(streamId, notifyRemote = true)
            }
        }
    }

    override fun close() {
        core.close()
    }
}
