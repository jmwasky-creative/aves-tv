package com.avestv.tv

import com.avestv.protocol.AlbumStore
import com.avestv.protocol.DebugLogStore
import com.avestv.protocol.DiscoveryProtocol
import com.avestv.protocol.StreamingHttpServer
import com.avestv.protocol.UsbLinkStatus
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

class TvHttpServer(
    port: Int = DiscoveryProtocol.HTTP_DEFAULT_PORT,
    store: AlbumStore,
    onMutation: () -> Unit,
    usbStatusProvider: (() -> UsbLinkStatus)? = null,
    logStore: DebugLogStore? = null,
    onActivity: (() -> Unit)? = null,
    staticResourceProvider: ((String) -> ByteArray?)? = null,
) : Closeable {

    private val engine = StreamingHttpServer(
        port = port,
        store = store,
        onMutation = onMutation,
        usbStatusProvider = usbStatusProvider,
        logStore = logStore,
        onActivity = onActivity,
        staticResourceProvider = staticResourceProvider,
    )

    val boundPort: Int
        get() = engine.boundPort

    fun start() = engine.start()

    fun handleStream(
        input: InputStream,
        output: OutputStream,
        remoteIp: String = "usb-aoa",
        setStreamTimeout: ((Int) -> Unit)? = null,
    ) {
        engine.handleStream(input, output, remoteIp, setStreamTimeout)
    }

    override fun close() = engine.close()
}
