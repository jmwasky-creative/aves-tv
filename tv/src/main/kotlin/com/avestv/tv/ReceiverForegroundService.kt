package com.avestv.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.util.Log
import com.avestv.protocol.AlbumInfo
import com.avestv.protocol.DebugLogStore
import com.avestv.protocol.DiscoveryProtocol
import com.avestv.protocol.LogEntry
import com.avestv.protocol.UdpDiscoveryResponder
import com.avestv.protocol.UsbLinkStatus
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ReceiverRuntimeState(
    val running: Boolean = false,
    val deviceName: String = "客厅电视",
    val localIps: List<String> = emptyList(),
    val httpPort: Int = DiscoveryProtocol.HTTP_DEFAULT_PORT,
    val albumCount: Int = 0,
    val totalPhotos: Int = 0,
    val albums: List<AlbumInfo> = emptyList(),
    val freeBytes: Long = 0L,
    val lastEvent: String = "等待手机推送",
    val error: String? = null,
    val usbConnected: Boolean = false,
    val usbStatusText: String = "等待手机通过 USB 接入",
)

class ReceiverForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { r ->
        Thread(r, "avestv-svc-worker").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val startingOrStarted = AtomicBoolean(false)
    private val clients = CopyOnWriteArraySet<Messenger>()
    private val logWatchingClients = CopyOnWriteArraySet<Messenger>()
    private val lockMutex = Any()
    @Volatile
    private var nsdUnregisterLatch: CountDownLatch? = null

    private lateinit var prefs: TvPreferences
    private lateinit var repository: MediaStoreAlbumRepository
    private lateinit var cachedNotification: Notification
    @Volatile
    private var logStore: DebugLogStore? = null

    @Volatile
    private var runtimeState = ReceiverRuntimeState()

    private var httpServer: TvHttpServer? = null
    private var udpResponder: UdpDiscoveryResponder? = null
    private var usbHostManager: UsbAoaHostManager? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var isWifiActive = false
    @Volatile
    private var currentIps: List<String> = emptyList()

    private val mutationDebounceRunnable = Runnable {
        worker.execute {
            val now = LocalTime.now().format(TIME_FMT)
            ensureLogStore().info("ALBUM", "Album mutated by phone ($now)")
            refreshState("刚收到手机相册更新 ($now)")
        }
    }

    private val wifiReleaseRunnable = Runnable {
        releaseWifiLock()
    }

    private val logsPushRunnable = Runnable {
        if (logWatchingClients.isNotEmpty()) {
            pushLogsToWatchers()
        }
    }

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                TvServiceProtocol.MSG_REGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    clients.add(replyTo)
                    sendStateTo(replyTo)
                }
                TvServiceProtocol.MSG_UNREGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    clients.remove(replyTo)
                    logWatchingClients.remove(replyTo)
                }
                TvServiceProtocol.MSG_SET_DEVICE_NAME -> {
                    val name = msg.data.getString(TvServiceProtocol.KEY_DEVICE_NAME).orEmpty()
                    if (name.isNotBlank()) {
                        prefs.deviceName = name
                        worker.execute {
                            reregisterNsd()
                            refreshState("已更新电视名称：${prefs.deviceName}")
                        }
                    }
                }
                TvServiceProtocol.MSG_SET_AUTO_START -> {
                    prefs.autoStartEnabled = msg.data.getBoolean(TvServiceProtocol.KEY_AUTO_START, true)
                    broadcastState()
                }
                TvServiceProtocol.MSG_SET_KEEP_ALIVE -> {
                    val enabled = msg.data.getBoolean(TvServiceProtocol.KEY_KEEP_ALIVE, true)
                    prefs.keepAliveWakeLockEnabled = enabled
                    worker.execute {
                        syncWakeLock(enabled)
                        ensureLogStore().info("POWER", if (enabled) "Keep-alive WAKE_LOCK enabled" else "Keep-alive WAKE_LOCK disabled (power-save)")
                        broadcastState()
                    }
                }
                TvServiceProtocol.MSG_REQUEST_LOGS -> {
                    val replyTo = msg.replyTo ?: return
                    val active = msg.data.getBoolean(TvServiceProtocol.KEY_LOGS_ACTIVE, true)
                    if (active) {
                        logWatchingClients.add(replyTo)
                        worker.execute { sendLogsTo(replyTo) }
                    } else {
                        logWatchingClients.remove(replyTo)
                    }
                }
                TvServiceProtocol.MSG_CLEAR_LOGS -> {
                    worker.execute {
                        ensureLogStore().clear()
                        pushLogsToWatchers()
                    }
                }
                TvServiceProtocol.MSG_RECORD_LOG -> {
                    val level = msg.data.getString(TvServiceProtocol.KEY_LOG_LEVEL) ?: "INFO"
                    val tag = msg.data.getString(TvServiceProtocol.KEY_LOG_TAG) ?: "UI"
                    val message = msg.data.getString(TvServiceProtocol.KEY_LOG_MESSAGE).orEmpty()
                    if (message.isNotEmpty()) {
                        worker.execute { ensureLogStore().log(level, tag, message) }
                    }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        prefs = TvPreferences(this)
        repository = MediaStoreAlbumRepository(
            context = this,
            prefs = prefs,
            onExternalChange = {
                mainHandler.removeCallbacks(mutationDebounceRunnable)
                mainHandler.postDelayed(mutationDebounceRunnable, 300L)
            },
        )
        ensureNotificationChannel()
        cachedNotification = buildForegroundNotification()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                worker.execute {
                    reregisterNsd()
                    refreshState("已更新电视名称：${prefs.deviceName}")
                }
            }
            else -> startServersIfNeeded()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            repository.trimMemory()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        stopServers()
        runCatching { repository.close() }
        runCatching { logStore?.close() }
        logStore = null
        worker.shutdownNow()
        runtimeState = runtimeState.copy(running = false, lastEvent = "服务已停止")
        broadcastState()
        super.onDestroy()
    }

    private fun ensureLogStore(): DebugLogStore {
        logStore?.let { return it }
        return synchronized(this) {
            logStore ?: DebugLogStore(
                logFile = File(applicationContext.filesDir, "logs/tv-receiver.log"),
                maxEntries = 200,
                maxFileBytes = 128L * 1024L,
                onLog = { entry ->
                    val text = "[${entry.tag}] ${entry.message}"
                    when (entry.level) {
                        "ERROR" -> Log.e("AvesTV-TV", text)
                        "WARN" -> Log.w("AvesTV-TV", text)
                        else -> Log.i("AvesTV-TV", text)
                    }
                    if (logWatchingClients.isNotEmpty()) {
                        mainHandler.removeCallbacks(logsPushRunnable)
                        mainHandler.postDelayed(logsPushRunnable, 250L)
                    }
                },
            ).also { logStore = it }
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, TvMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tv_launcher)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun startAsForeground() {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                startForeground(NOTIFICATION_ID, cachedNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                startForeground(NOTIFICATION_ID, cachedNotification, 0)
            else ->
                startForeground(NOTIFICATION_ID, cachedNotification)
        }
    }

    private fun startServersIfNeeded() {
        if (!startingOrStarted.compareAndSet(false, true)) {
            if (httpServer != null) {
                worker.execute { refreshState(null) }
            }
            return
        }
        worker.execute {
            try {
                val logger = ensureLogStore()
                syncWakeLock(prefs.keepAliveWakeLockEnabled)
                syncWifiMulticastLock()

                lateinit var server: TvHttpServer
                server = TvHttpServer(
                    port = DiscoveryProtocol.HTTP_DEFAULT_PORT,
                    store = repository,
                    onMutation = {
                        mainHandler.removeCallbacks(mutationDebounceRunnable)
                        mainHandler.postDelayed(mutationDebounceRunnable, 300L)
                    },
                    usbStatusProvider = {
                        val s = runtimeState
                        UsbLinkStatus(s.usbConnected, s.usbStatusText)
                    },
                    logStore = logger,
                    onActivity = { onTransferActivity() },
                    staticResourceProvider = { relPath -> readWebUploadAsset(relPath) },
                )
                server.start()
                httpServer = server
                logger.info("TV", "TvHttpServer started on port ${server.boundPort}")

                val udp = UdpDiscoveryResponder(
                    port = DiscoveryProtocol.UDP_DISCOVERY_PORT,
                    infoProvider = { repository.deviceInfo(server.boundPort) },
                    logStore = logger,
                )
                runCatching { udp.start() }.onFailure { logger.error("UDP", "UDP responder failed", it) }
                udpResponder = udp

                registerNsd(server.boundPort)

                val usbMgr = UsbAoaHostManager(
                    context = this@ReceiverForegroundService,
                    targetHttpPortProvider = { server.boundPort },
                    logStore = logger,
                    streamHandler = { inStream, outStream, setTimeout ->
                        onTransferActivity()
                        server.handleStream(inStream, outStream, "usb-aoa", setTimeout)
                    },
                    onStateChanged = { connected, statusText ->
                        val prev = runtimeState
                        val event = when {
                            connected && !prev.usbConnected -> "手机已通过 USB 直连"
                            !connected && prev.usbConnected -> "USB 连接已断开"
                            else -> prev.lastEvent
                        }
                        runtimeState = prev.copy(
                            usbConnected = connected,
                            usbStatusText = statusText,
                            lastEvent = event,
                        )
                        broadcastState()
                    },
                )
                runCatching { usbMgr.start() }.onFailure { logger.error("USB", "USB host manager failed", it) }
                usbHostManager = usbMgr

                refreshState("服务已就绪，手机打开即可自动搜索连接")
            } catch (e: Exception) {
                startingOrStarted.set(false)
                ensureLogStore().error("TV", "ReceiverForegroundService startup failed", e)
                runtimeState = runtimeState.copy(
                    running = false,
                    error = "启动失败：${e.message}",
                    lastEvent = "启动失败：${e.message}",
                )
                broadcastState()
            }
        }
    }

    private fun stopServers() {
        startingOrStarted.set(false)
        unregisterNsd(waitCallback = false)
        runCatching { usbHostManager?.stop() }
        usbHostManager = null
        runCatching { udpResponder?.close() }
        udpResponder = null
        runCatching { httpServer?.close() }
        httpServer = null
        releaseAllLocks()
    }

    private fun registerNsd(port: Int) {
        unregisterNsd(waitCallback = true)
        runCatching {
            val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = manager
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = "AvesTV-${prefs.deviceId.take(6)}"
                serviceType = DiscoveryProtocol.NSD_SERVICE_TYPE
                setPort(port)
                setAttribute("deviceId", prefs.deviceId)
                setAttribute("deviceName", prefs.deviceName)
            }
            val unregisterLatch = CountDownLatch(1)
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceUnregistered(info: NsdServiceInfo) {
                    unregisterLatch.countDown()
                }
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    unregisterLatch.countDown()
                }
            }
            nsdUnregisterLatch = unregisterLatch
            nsdRegistrationListener = listener
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun reregisterNsd() {
        val port = httpServer?.boundPort ?: DiscoveryProtocol.HTTP_DEFAULT_PORT
        registerNsd(port)
    }

    private fun unregisterNsd(waitCallback: Boolean) {
        val listener = nsdRegistrationListener ?: return
        val latch = nsdUnregisterLatch
        nsdRegistrationListener = null
        nsdUnregisterLatch = null
        runCatching { nsdManager?.unregisterService(listener) }
        if (waitCallback && latch != null) {
            runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun onTransferActivity() {
        if (!isWifiActive) return
        acquireWifiLock()
        mainHandler.removeCallbacks(wifiReleaseRunnable)
        mainHandler.postDelayed(wifiReleaseRunnable, WIFI_IDLE_RELEASE_MS)
    }

    private fun syncWakeLock(enabled: Boolean) {
        synchronized(lockMutex) {
            if (enabled) {
                runCatching {
                    val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    if (wakeLock == null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "avestv:receiver").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                        ensureLogStore().info("POWER", "Acquired PARTIAL_WAKE_LOCK")
                    }
                }
            } else {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock?.release()
                }
                wakeLock = null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        synchronized(lockMutex) {
            runCatching {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                if (wifiLock == null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wifi.createWifiLock(mode, "avestv-wifi").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }
        }
    }

    private fun releaseWifiLock() {
        synchronized(lockMutex) {
            runCatching {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            }
            wifiLock = null
        }
    }

    private fun syncWifiMulticastLock() {
        synchronized(lockMutex) {
            if (isWifiActive) {
                runCatching {
                    val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                    if (multicastLock == null) {
                        multicastLock = wifi.createMulticastLock("avestv-multicast").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }
                }
            } else {
                runCatching {
                    if (multicastLock?.isHeld == true) multicastLock?.release()
                }
                multicastLock = null
                releaseWifiLock()
            }
        }
    }

    private fun releaseAllLocks() {
        synchronized(lockMutex) {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
            wakeLock = null
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock?.release()
            }
            multicastLock = null
            releaseWifiLock()
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        updateNetworkSnapshot(cm)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateNetworkSnapshot(cm)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = updateNetworkSnapshot(cm)
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = updateNetworkSnapshot(cm)
            override fun onLost(network: Network) = updateNetworkSnapshot(cm)
        }
        networkCallback = callback
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, callback) }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
    }

    private fun updateNetworkSnapshot(cm: ConnectivityManager) {
        var wifiUp = false
        val activeNetwork = cm.activeNetwork
        if (activeNetwork != null) {
            val caps = cm.getNetworkCapabilities(activeNetwork)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                wifiUp = true
            }
        }
        val ips = detectLocalLanIpv4s()
        val wifiChanged = wifiUp != isWifiActive
        isWifiActive = wifiUp
        currentIps = ips
        if (wifiChanged) {
            syncWifiMulticastLock()
        }
        if (httpServer != null && ips != runtimeState.localIps) {
            runtimeState = runtimeState.copy(localIps = ips)
            broadcastState()
        }
    }

    private fun refreshState(eventText: String?) {
        val port = httpServer?.boundPort ?: DiscoveryProtocol.HTTP_DEFAULT_PORT
        val (info, albums) = repository.deviceInfoWithAlbums(port)
        val ips = if (currentIps.isNotEmpty()) currentIps else detectLocalLanIpv4s()
        runtimeState = runtimeState.copy(
            running = httpServer != null,
            deviceName = info.deviceName,
            localIps = ips,
            httpPort = port,
            albumCount = albums.size,
            totalPhotos = info.totalPhotos,
            albums = albums,
            freeBytes = info.freeBytes,
            lastEvent = eventText ?: runtimeState.lastEvent,
            error = null,
        )
        broadcastState()
    }

    private fun broadcastState() {
        if (clients.isEmpty()) return
        val dead = ArrayList<Messenger>()
        for (client in clients.toList()) {
            if (!sendStateTo(client)) {
                dead.add(client)
            }
        }
        if (dead.isNotEmpty()) {
            clients.removeAll(dead.toSet())
            logWatchingClients.removeAll(dead.toSet())
        }
    }

    private fun sendStateTo(client: Messenger): Boolean {
        val state = runtimeState
        val bundle = Bundle().apply {
            putBoolean(TvServiceProtocol.KEY_RUNNING, state.running)
            putString(TvServiceProtocol.KEY_DEVICE_NAME, state.deviceName)
            putStringArray(TvServiceProtocol.KEY_LOCAL_IPS, state.localIps.toTypedArray())
            putInt(TvServiceProtocol.KEY_HTTP_PORT, state.httpPort)
            putInt(TvServiceProtocol.KEY_ALBUM_COUNT, state.albumCount)
            putInt(TvServiceProtocol.KEY_TOTAL_PHOTOS, state.totalPhotos)
            putStringArray(TvServiceProtocol.KEY_ALBUM_NAMES, state.albums.map { it.name }.toTypedArray())
            putIntArray(TvServiceProtocol.KEY_ALBUM_COUNTS, state.albums.map { it.photoCount }.toIntArray())
            putLong(TvServiceProtocol.KEY_FREE_BYTES, state.freeBytes)
            putString(TvServiceProtocol.KEY_LAST_EVENT, state.lastEvent)
            putBoolean(TvServiceProtocol.KEY_AUTO_START, prefs.autoStartEnabled)
            putBoolean(TvServiceProtocol.KEY_KEEP_ALIVE, prefs.keepAliveWakeLockEnabled)
            putBoolean(TvServiceProtocol.KEY_USB_CONNECTED, state.usbConnected)
            putString(TvServiceProtocol.KEY_USB_STATUS_TEXT, state.usbStatusText)
        }
        val msg = Message.obtain(null, TvServiceProtocol.MSG_STATE_UPDATE).apply {
            data = bundle
        }
        return runCatching {
            client.send(msg)
            true
        }.getOrDefault(false)
    }

    private fun pushLogsToWatchers() {
        val text = formatLogEntries(ensureLogStore().entries(100))
        val dead = ArrayList<Messenger>()
        for (client in logWatchingClients.toList()) {
            val msg = Message.obtain(null, TvServiceProtocol.MSG_LOGS_UPDATE).apply {
                data = Bundle().apply { putString(TvServiceProtocol.KEY_LOGS_TEXT, text) }
            }
            if (runCatching { client.send(msg) }.isFailure) {
                dead.add(client)
            }
        }
        if (dead.isNotEmpty()) {
            clients.removeAll(dead.toSet())
            logWatchingClients.removeAll(dead.toSet())
        }
    }

    private fun sendLogsTo(client: Messenger) {
        val text = formatLogEntries(ensureLogStore().entries(100))
        val msg = Message.obtain(null, TvServiceProtocol.MSG_LOGS_UPDATE).apply {
            data = Bundle().apply { putString(TvServiceProtocol.KEY_LOGS_TEXT, text) }
        }
        runCatching { client.send(msg) }
    }

    private fun formatLogEntries(entries: List<LogEntry>): String {
        if (entries.isEmpty()) return "暂无日志"
        val sb = StringBuilder(entries.size * 64)
        for (i in entries.indices) {
            if (i > 0) sb.append('\n')
            val e = entries[i]
            val t = java.time.Instant.ofEpochMilli(e.timestampMs)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalTime()
                .format(TIME_FMT)
            sb.append('[').append(t).append("] [").append(e.level).append("] [").append(e.tag).append("] ").append(e.message)
        }
        return sb.toString()
    }

    private fun readWebUploadAsset(relPath: String): ByteArray? {
        val assetName = mapWebUploadAssetPath(relPath) ?: return null
        return runCatching { applicationContext.assets.open(assetName).use { it.readBytes() } }.getOrNull()
    }

    private fun detectLocalLanIpv4s(): List<String> = runCatching {
        val result = mutableListOf<String>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        for (iface in ifaces.toList()) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses.toList()) {
                val ip = (addr as? Inet4Address)?.hostAddress ?: continue
                if (!addr.isLoopbackAddress && DiscoveryProtocol.isPrivateLanIpv4(ip)) {
                    result.add(ip)
                }
            }
        }
        sortPreferredLanIpv4s(result)
    }.getOrDefault(emptyList())

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "avestv_receiver_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WIFI_IDLE_RELEASE_MS = 25_000L
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")

        const val ACTION_START = "com.avestv.tv.ACTION_START"
        const val ACTION_REFRESH = "com.avestv.tv.ACTION_REFRESH"
        const val ACTION_STOP = "com.avestv.tv.ACTION_STOP"

        internal fun mapWebUploadAssetPath(relPath: String): String? = when (relPath) {
            "", "index.html", "phone.html" -> "phone.html"
            "app.css" -> "app.css"
            "api.js" -> "api.js"
            else -> null
        }

        internal fun sortPreferredLanIpv4s(ips: Iterable<String>): List<String> = ips
            .distinct()
            .sortedBy { ip ->
                when {
                    ip.startsWith("192.168.") -> 0
                    ip.startsWith("10.") -> 1
                    ip.startsWith("172.") -> {
                        val second = ip.substringAfter("172.").substringBefore('.').toIntOrNull() ?: -1
                        if (second in 16..31) 2 else 3
                    }
                    else -> 3
                }
            }

        fun start(context: Context) {
            val intent = Intent(context, ReceiverForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun refresh(context: Context) {
            val intent = Intent(context, ReceiverForegroundService::class.java).apply {
                action = ACTION_REFRESH
            }
            context.startForegroundService(intent)
        }
    }
}
