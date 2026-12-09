package com.avestv.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TvMainActivity : Activity() {

    private companion object {
        const val AUTO_RECLAIM_DELAY_MS = 15_000L
        const val REQ_STORAGE_PERMISSION = 1001
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var serviceMessenger: Messenger? = null
    private var isBound = false
    private var pageLoaded = false
    private var awaitingExternalDialog = false
    private var reclaimProcessOnDestroy = false

    @Volatile
    private var latestStateJson: String? = null

    @Volatile
    private var latestLogsText: String = "暂无日志"

    @Volatile
    private var latestAutoStart: Boolean = true

    @Volatile
    private var latestKeepAlive: Boolean = true

    @Volatile
    private var latestDeviceName: String = "客厅电视"

    @Volatile
    private var latestFirstAlbumName: String? = null

    private val incomingMessenger = Messenger(
        object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    TvServiceProtocol.MSG_STATE_UPDATE -> {
                        val json = bundleToStateJson(msg.data)
                        latestStateJson = json
                        if (pageLoaded) {
                            pushStateToWebView(json)
                        }
                    }
                    TvServiceProtocol.MSG_LOGS_UPDATE -> {
                        val text = msg.data.getString(TvServiceProtocol.KEY_LOGS_TEXT) ?: "暂无日志"
                        latestLogsText = text
                        if (pageLoaded) {
                            pushLogsToWebView(text)
                        }
                    }
                }
            }
        },
    )

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val messenger = Messenger(service)
            serviceMessenger = messenger
            sendToService(TvServiceProtocol.MSG_REGISTER_CLIENT)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
        }
    }

    private val autoReclaimRunnable = Runnable {
        if (UiReclaimPolicy.shouldScheduleAutoReclaim(isFinishing, isChangingConfigurations, awaitingExternalDialog)) {
            reclaimProcessOnDestroy = true
            finish()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("tv_ui") }
        }

        startReceiverService()
        requestLegacyStoragePermissionIfNeeded()

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1220"))
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    safeBrowsingEnabled = false
                }
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageLoaded = true
                    latestStateJson?.let { pushStateToWebView(it) }
                    view?.evaluateJavascript("window.avesFocus && window.avesFocus();", null)
                }
            }
            addJavascriptInterface(TvBridge(), "AvesTvNative")
            loadUrl("file:///android_asset/tv.html")
        }
        webView = wv
        setContentView(
            wv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    override fun onStart() {
        super.onStart()
        mainHandler.removeCallbacks(autoReclaimRunnable)
        reclaimProcessOnDestroy = false
        webView?.onResume()
        webView?.resumeTimers()
        bindToService()
    }

    override fun onResume() {
        super.onResume()
        awaitingExternalDialog = false
    }

    override fun onStop() {
        super.onStop()
        webView?.onPause()
        webView?.pauseTimers()
        unbindFromService()
        if (UiReclaimPolicy.shouldScheduleAutoReclaim(isFinishing, isChangingConfigurations, awaitingExternalDialog)) {
            mainHandler.removeCallbacks(autoReclaimRunnable)
            mainHandler.postDelayed(autoReclaimRunnable, AUTO_RECLAIM_DELAY_MS)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoReclaimRunnable)
        unbindFromService()
        webView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.removeJavascriptInterface("AvesTvNative")
            wv.destroy()
        }
        webView = null
        super.onDestroy()
        if (reclaimProcessOnDestroy) {
            Process.killProcess(Process.myPid())
        }
    }

    private fun startReceiverService() {
        val intent = Intent(this, ReceiverForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun bindToService() {
        if (isBound) return
        val intent = Intent(this, ReceiverForegroundService::class.java)
        isBound = runCatching { bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
    }

    private fun unbindFromService() {
        if (!isBound) return
        sendToService(TvServiceProtocol.MSG_UNREGISTER_CLIENT)
        runCatching { unbindService(serviceConnection) }
        isBound = false
        serviceMessenger = null
    }

    private fun sendToService(what: Int, bundle: Bundle? = null) {
        val target = serviceMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            replyTo = incomingMessenger
            if (bundle != null) data = bundle
        }
        runCatching { target.send(msg) }
    }

    private fun pushStateToWebView(json: String) {
        val wv = webView ?: return
        wv.post {
            wv.evaluateJavascript("window.avesOnState && window.avesOnState($json);", null)
        }
    }

    private fun pushLogsToWebView(text: String) {
        val wv = webView ?: return
        val quoted = JSONObject.quote(text)
        wv.post {
            wv.evaluateJavascript("window.avesOnLogs && window.avesOnLogs($quoted);", null)
        }
    }

    private fun requestLegacyStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return
        awaitingExternalDialog = true
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE_PERMISSION)
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun bundleToStateJson(bundle: Bundle): String {
        val running = bundle.getBoolean(TvServiceProtocol.KEY_RUNNING, false)
        val deviceName = bundle.getString(TvServiceProtocol.KEY_DEVICE_NAME) ?: latestDeviceName
        latestDeviceName = deviceName
        val ips = bundle.getStringArray(TvServiceProtocol.KEY_LOCAL_IPS)?.toList().orEmpty()
        val port = bundle.getInt(TvServiceProtocol.KEY_HTTP_PORT, 53319)
        val albumCount = bundle.getInt(TvServiceProtocol.KEY_ALBUM_COUNT, 0)
        val totalPhotos = bundle.getInt(TvServiceProtocol.KEY_TOTAL_PHOTOS, 0)
        val albumNames = bundle.getStringArray(TvServiceProtocol.KEY_ALBUM_NAMES)?.toList().orEmpty()
        latestFirstAlbumName = albumNames.firstOrNull()
        val albumCounts = bundle.getIntArray(TvServiceProtocol.KEY_ALBUM_COUNTS)?.toList().orEmpty()
        val freeBytes = bundle.getLong(TvServiceProtocol.KEY_FREE_BYTES, 0L)
        val lastEvent = bundle.getString(TvServiceProtocol.KEY_LAST_EVENT) ?: "等待手机推送"
        val autoStart = bundle.getBoolean(TvServiceProtocol.KEY_AUTO_START, latestAutoStart)
        latestAutoStart = autoStart
        val keepAlive = bundle.getBoolean(TvServiceProtocol.KEY_KEEP_ALIVE, latestKeepAlive)
        latestKeepAlive = keepAlive
        val usbConnected = bundle.getBoolean(TvServiceProtocol.KEY_USB_CONNECTED, false)
        val usbStatusText = bundle.getString(TvServiceProtocol.KEY_USB_STATUS_TEXT) ?: "等待手机通过 USB 接入"

        val ipText = if (ips.isEmpty()) {
            "未检测到局域网连接（请确认电视已连 Wi-Fi 或网线）"
        } else {
            ips.joinToString(" / ") { "$it:$port" }
        }
        val albumsJson = JSONArray()
        for (i in albumNames.indices) {
            val count = albumCounts.getOrNull(i) ?: 0
            albumsJson.put(
                JSONObject().apply {
                    put("name", albumNames[i])
                    put("photoCount", count)
                },
            )
        }
        val lanUrls = JSONArray().apply {
            ips.forEach { ip -> put("http://$ip:$port/") }
        }
        return JSONObject().apply {
            put("running", running)
            put("statusText", if (running) "运行中 · 自动可发现" else "启动中...")
            put("deviceName", deviceName)
            put("albumCount", albumCount)
            put("totalPhotos", totalPhotos)
            put("freeBytes", freeBytes)
            put("ipText", ipText)
            put("lanUrls", lanUrls)
            put("usbConnected", usbConnected)
            put("usbStatusText", usbStatusText)
            put("lastEvent", lastEvent)
            put("autoStart", autoStart)
            put("keepAliveWakeLock", keepAlive)
            put("batteryOptIgnored", isIgnoringBatteryOptimizations())
            put("albums", albumsJson)
        }.toString()
    }

    private fun buildFallbackStateJson(): String = JSONObject().apply {
        put("running", false)
        put("statusText", "启动中...")
        put("deviceName", latestDeviceName)
        put("albumCount", 0)
        put("totalPhotos", 0)
        put("freeBytes", 0L)
        put("ipText", "正在获取局域网地址...")
        put("lanUrls", JSONArray())
        put("usbConnected", false)
        put("usbStatusText", "等待手机通过 USB 接入")
        put("lastEvent", "正在连接后台服务...")
        put("autoStart", latestAutoStart)
        put("keepAliveWakeLock", latestKeepAlive)
        put("batteryOptIgnored", isIgnoringBatteryOptimizations())
        put("albums", JSONArray())
    }.toString()

    private fun recordServiceLog(level: String, tag: String, message: String) {
        sendToService(
            TvServiceProtocol.MSG_RECORD_LOG,
            Bundle().apply {
                putString(TvServiceProtocol.KEY_LOG_LEVEL, level)
                putString(TvServiceProtocol.KEY_LOG_TAG, tag)
                putString(TvServiceProtocol.KEY_LOG_MESSAGE, message)
            },
        )
    }

    private fun openAves(requestedAlbum: String? = null): String {
        val targetAlbum = requestedAlbum?.trim()?.takeIf { it.isNotEmpty() } ?: latestFirstAlbumName
        val albumDirPath = targetAlbum?.let { AvesLauncher.resolveAlbumDirectory(it) }
        awaitingExternalDialog = true
        return when (val result = AvesLauncher.open(this, albumDirPath = albumDirPath, logStore = null)) {
            is AvesLauncher.LaunchResult.Launched -> {
                recordServiceLog("INFO", "AVES", "Launched ${result.packageName}")
                ""
            }
            is AvesLauncher.LaunchResult.NotInstalled -> {
                awaitingExternalDialog = false
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                recordServiceLog("WARN", "AVES", result.message)
                result.message
            }
            is AvesLauncher.LaunchResult.Failed -> {
                awaitingExternalDialog = false
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                recordServiceLog("ERROR", "AVES", result.message)
                result.message
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizationsUi(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "当前系统无需电池白名单"
        if (isIgnoringBatteryOptimizations()) return "已豁免系统省电限制"
        awaitingExternalDialog = true
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        if (runCatching { startActivity(direct); true }.getOrDefault(false)) {
            recordServiceLog("INFO", "POWER", "Opened ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
            return ""
        }
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (runCatching { startActivity(fallback); true }.getOrDefault(false)) {
            recordServiceLog("INFO", "POWER", "Opened ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS")
            return ""
        }
        awaitingExternalDialog = false
        return "请在系统设置中允许本应用后台无限制运行"
    }

    private inner class TvBridge {
        @JavascriptInterface
        fun runtimeJson(): String = latestStateJson ?: buildFallbackStateJson()

        @JavascriptInterface
        fun logsText(): String = latestLogsText

        @JavascriptInterface
        fun setLogsVisible(visible: Boolean) {
            sendToService(
                TvServiceProtocol.MSG_REQUEST_LOGS,
                Bundle().apply { putBoolean(TvServiceProtocol.KEY_LOGS_ACTIVE, visible) },
            )
        }

        @JavascriptInterface
        fun clearLogs() {
            latestLogsText = "暂无日志"
            sendToService(TvServiceProtocol.MSG_CLEAR_LOGS)
        }

        @JavascriptInterface
        fun rename(name: String) {
            val clean = name.trim().take(40).ifEmpty { "客厅电视" }
            latestDeviceName = clean
            sendToService(
                TvServiceProtocol.MSG_SET_DEVICE_NAME,
                Bundle().apply { putString(TvServiceProtocol.KEY_DEVICE_NAME, clean) },
            )
        }

        @JavascriptInterface
        fun autoStartEnabled(): Boolean = latestAutoStart

        @JavascriptInterface
        fun setAutoStart(enabled: Boolean) {
            latestAutoStart = enabled
            sendToService(
                TvServiceProtocol.MSG_SET_AUTO_START,
                Bundle().apply { putBoolean(TvServiceProtocol.KEY_AUTO_START, enabled) },
            )
        }

        @JavascriptInterface
        fun setKeepAliveWakeLock(enabled: Boolean) {
            latestKeepAlive = enabled
            sendToService(
                TvServiceProtocol.MSG_SET_KEEP_ALIVE,
                Bundle().apply { putBoolean(TvServiceProtocol.KEY_KEEP_ALIVE, enabled) },
            )
        }

        @JavascriptInterface
        fun openAves(): String = openAvesAlbum("")

        @JavascriptInterface
        fun openAvesAlbum(albumName: String): String {
            var message = ""
            val done = CountDownLatch(1)
            runOnUiThread {
                message = try {
                    this@TvMainActivity.openAves(albumName)
                } catch (e: Throwable) {
                    "打开 Aves 失败：${e.message ?: e.javaClass.simpleName}"
                } finally {
                    done.countDown()
                }
            }
            if (!done.await(3, TimeUnit.SECONDS)) {
                return "打开 Aves 超时，请重试"
            }
            return message
        }

        @JavascriptInterface
        fun requestBatteryWhitelist(): String {
            var message = ""
            val done = CountDownLatch(1)
            runOnUiThread {
                message = try {
                    this@TvMainActivity.requestIgnoreBatteryOptimizationsUi()
                } catch (e: Throwable) {
                    "打开省电设置失败：${e.message ?: e.javaClass.simpleName}"
                } finally {
                    done.countDown()
                }
            }
            if (!done.await(3, TimeUnit.SECONDS)) {
                return "打开省电设置超时，请重试"
            }
            return message
        }
    }
}
