package dev.blowunlock.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.network.BluetoothUnlockServer
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.ui.MainActivity
import dev.blowunlock.protocol.ProtocolJson
import dev.blowunlock.protocol.WakeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class ConnectionStatus {
    STOPPED,
    CONNECTING,
    CONNECTED,
    OFFLINE,
    ERROR
}

class RelayWakeService : Service() {

    companion object {
        const val ACTION_START = "dev.blowunlock.START"
        const val ACTION_STOP = "dev.blowunlock.STOP"
        const val ACTION_RECONNECT = "dev.blowunlock.RECONNECT"
        const val ACTION_SYNC = "dev.blowunlock.SYNC"
        const val ACTION_RETRY_BT = "dev.blowunlock.RETRY_BT"

        private const val CHANNEL_SERVICE = "blowunlock_service"
        private const val NOTIF_SERVICE_ID = 101

        val isRunning = MutableStateFlow(false)
        val status = MutableStateFlow(ConnectionStatus.STOPPED)
        val statusDetail = MutableStateFlow("Stopped")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: DeviceStore
    private val sessionClient = RelaySessionClient()
    private lateinit var btServer: BluetoothUnlockServer

    // Rely on server-side pings (BLOWUNLOCK_WS_PING_SECONDS) to avoid double-waking the 4G modem.
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val wsLock = Any()

    @Volatile
    private var activeWs: WebSocket? = null
    private var connectJob: Job? = null
    @Volatile
    private var waitingBackoff = false
    private var backoffMs = 2_000L

    private lateinit var connectivityManager: ConnectivityManager
    private var netRegistered = false
    private var receiversRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val transport = describeNetwork(network)
            EventLogStore.log("NET", "Network available ($transport)")
            if (store.loadConfig().serviceEnabled && status.value != ConnectionStatus.CONNECTED) {
                backoffMs = 1_000L
                scheduleConnect(immediate = true)
            }
        }

        override fun onLost(network: Network) {
            if (!hasInternet()) {
                EventLogStore.log("NET", "All internet lost; pausing WebSocket retries")
                if (store.loadConfig().serviceEnabled) {
                    synchronized(wsLock) {
                        connectJob?.cancel()
                        connectJob = null
                        waitingBackoff = false
                        activeWs?.cancel()
                        activeWs = null
                    }
                    status.value = ConnectionStatus.OFFLINE
                    statusDetail.value = "Offline (paused)"
                    refreshServiceNotification()
                }
            }
        }
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val prevState = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.ERROR)
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    val enabled = store.loadConfig().btFallbackEnabled
                    EventLogStore.log(
                        "BT",
                        "System Bluetooth state ${BluetoothUnlockServer.adapterStateName(prevState)} -> ${BluetoothUnlockServer.adapterStateName(state)} (fallback=$enabled)"
                    )
                    if (!enabled) return
                    when (state) {
                        BluetoothAdapter.STATE_ON -> {
                            btServer.restart("system Bluetooth ON")
                            refreshServiceNotification()
                        }
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                            btServer.pause("system Bluetooth ${BluetoothUnlockServer.adapterStateName(state)}")
                            refreshServiceNotification()
                        }
                    }
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    EventLogStore.log("SYS", "Doze idle mode=${pm.isDeviceIdleMode}")
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    EventLogStore.log("SYS", "Battery saver=${pm.isPowerSaveMode}")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        EventLogStore.init(applicationContext)
        store = DeviceStore(applicationContext)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        btServer = BluetoothUnlockServer(
            context = applicationContext,
            store = store,
            scope = scope,
            onStatusChanged = { refreshServiceNotification() }
        ) { session ->
            UnlockPromptLauncher.present(applicationContext, store, session)
        }
        createChannels()
        isRunning.value = true
        EventLogStore.log("SVC", "RelayWakeService created (pid=${Process.myPid()})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val actionName = intent?.action ?: "null/STICKY"
        EventLogStore.log("SVC", "onStartCommand(action=$actionName, startId=$startId)")
        when (intent?.action) {
            ACTION_STOP -> {
                store.setServiceEnabled(false)
                store.setBtFallbackEnabled(false)
                teardownAll("ACTION_STOP")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                backoffMs = 1_000L
                stopWebSocketOnly(reason = "reconnecting")
                syncTransports(actionName = actionName)
            }
            ACTION_RETRY_BT -> {
                EventLogStore.log("BT", "Manual Bluetooth listener retry requested")
                syncTransports(actionName = actionName, forceBtRestart = true)
            }
            ACTION_START -> {
                store.setServiceEnabled(true)
                syncTransports(actionName = actionName)
            }
            ACTION_SYNC, null -> {
                syncTransports(actionName = actionName)
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        EventLogStore.log("SVC", "Foreground service timeout (startId=$startId); stopping cleanly")
        teardownAll("FGS timeout")
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        EventLogStore.log("SVC", "Foreground service timeout (startId=$startId, fgsType=$fgsType); stopping cleanly")
        teardownAll("FGS timeout")
        stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val cfg = store.loadConfig()
        EventLogStore.log(
            "SVC",
            "App task removed from recents (ws=${cfg.serviceEnabled}, bt=${cfg.btFallbackEnabled}, btStatus=${BluetoothUnlockServer.btStatus.value})"
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val cfg = store.loadConfig()
        EventLogStore.log("SVC", "RelayWakeService destroyed (ws=${cfg.serviceEnabled}, bt=${cfg.btFallbackEnabled})")
        isRunning.value = false
        teardownAll("service destroyed")
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncTransports(actionName: String = "sync", forceBtRestart: Boolean = false) {
        val cfg = store.loadConfig()
        if (!cfg.serviceEnabled && !cfg.btFallbackEnabled) {
            EventLogStore.log("SVC", "No background transport active; stopping service")
            teardownAll("no transport enabled")
            stopSelf()
            return
        }

        if (!startForegroundCompat(cfg.serviceEnabled, cfg.btFallbackEnabled, actionName)) {
            teardownAll("startForeground failed")
            stopSelf()
            return
        }
        registerSystemReceivers()

        if (cfg.btFallbackEnabled) {
            if (forceBtRestart) {
                btServer.restart("manual retry")
            } else {
                btServer.start(reason = actionName)
            }
        } else {
            btServer.stop("disabled")
        }

        if (cfg.serviceEnabled) {
            backoffMs = 1_000L
            scheduleConnect(immediate = true)
            registerNetworkWatcher()
        } else {
            stopWebSocketOnly()
            unregisterNetworkWatcher()
        }
        refreshServiceNotification()
    }

    private fun stopWebSocketOnly(reason: String = "disabled") {
        val hadActive = synchronized(wsLock) {
            val active = activeWs != null || connectJob != null || status.value != ConnectionStatus.STOPPED
            connectJob?.cancel()
            connectJob = null
            waitingBackoff = false
            activeWs?.close(1000, "stopped")
            activeWs = null
            active
        }
        status.value = ConnectionStatus.STOPPED
        statusDetail.value = "Stopped"
        if (hadActive) {
            EventLogStore.log("WS", "Disconnected ($reason)")
        }
    }

    private fun teardownAll(reason: String = "teardown") {
        stopWebSocketOnly(reason = reason)
        btServer.stop(reason = reason)
        unregisterNetworkWatcher()
        unregisterSystemReceivers()
    }

    private fun registerNetworkWatcher() {
        if (netRegistered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivityManager.registerNetworkCallback(req, networkCallback)
            netRegistered = true
        } catch (e: Exception) {
            EventLogStore.log("NET", "Failed registering network callback: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun unregisterNetworkWatcher() {
        if (!netRegistered) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        netRegistered = false
    }

    private fun registerSystemReceivers() {
        if (receiversRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(systemReceiver, filter)
            }
            receiversRegistered = true
        } catch (e: Exception) {
            EventLogStore.log("SVC", "Failed registering system receivers: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun unregisterSystemReceivers() {
        if (!receiversRegistered) return
        try {
            unregisterReceiver(systemReceiver)
        } catch (_: Exception) {
        }
        receiversRegistered = false
    }

    private fun hasInternet(): Boolean {
        val net = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun describeNetwork(network: Network?): String {
        val caps = network?.let { connectivityManager.getNetworkCapabilities(it) } ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "other"
        }
    }

    private fun scheduleConnect(immediate: Boolean) {
        synchronized(wsLock) {
            if (immediate && (activeWs != null || (connectJob?.isActive == true && !waitingBackoff))) {
                return
            }
            connectJob?.cancel()
            waitingBackoff = !immediate
            connectJob = scope.launch {
                if (!immediate) {
                    if (!hasInternet()) {
                        waitingBackoff = false
                        status.value = ConnectionStatus.OFFLINE
                        statusDetail.value = "Offline (paused)"
                        refreshServiceNotification()
                        EventLogStore.log("WS", "Skipped retry while offline")
                        return@launch
                    }
                    delay(backoffMs)
                    backoffMs = min(backoffMs * 2, 60_000L)
                }
                waitingBackoff = false
                if (!isActive || !store.loadConfig().serviceEnabled) return@launch
                connectNow()
            }
        }
    }

    private fun connectNow() {
        val cfg = store.loadConfig()
        if (!cfg.serviceEnabled) return
        if (cfg.vpsUrl.isBlank() || cfg.adminSecret.isBlank()) {
            status.value = ConnectionStatus.ERROR
            statusDetail.value = "Set VPS URL and secret first"
            refreshServiceNotification()
            return
        }
        if (!hasInternet()) {
            status.value = ConnectionStatus.OFFLINE
            statusDetail.value = "Offline (paused)"
            refreshServiceNotification()
            EventLogStore.log("WS", "No internet; waiting for network")
            return
        }

        val wsBase = cfg.vpsUrl
            .replaceFirst("https://", "wss://", ignoreCase = true)
            .replaceFirst("http://", "ws://", ignoreCase = true)
            .trimEnd('/')
        val encodedPhoneId = URLEncoder.encode(cfg.phoneId, "UTF-8")
        val url = "$wsBase/api/phone/ws?phoneId=$encodedPhoneId"

        status.value = ConnectionStatus.CONNECTING
        statusDetail.value = "Connecting to relay..."
        refreshServiceNotification()
        EventLogStore.log("WS", "Connecting (${describeNetwork(connectivityManager.activeNetwork)})")

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.adminSecret}")
            .build()

        synchronized(wsLock) {
            if (!store.isServiceEnabled()) return
            activeWs?.cancel()
            activeWs = wsClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(wsLock) {
                        if (webSocket !== activeWs) {
                            webSocket.close(1000, "superseded")
                            return
                        }
                    }
                    backoffMs = 2_000L
                    status.value = ConnectionStatus.CONNECTED
                    statusDetail.value = "Connected"
                    refreshServiceNotification()
                    EventLogStore.log("WS", "Connected to relay")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text == "pong") return
                    try {
                        val wake = ProtocolJson.codec.decodeFromString<WakeMessage>(text)
                        if (wake.type == "unlock_wake" && wake.sessionId.isNotBlank()) {
                            handleWake(wake)
                        }
                    } catch (_: Exception) {
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    synchronized(wsLock) {
                        if (webSocket !== activeWs) return
                        activeWs = null
                    }
                    val code = response?.code
                    val reason = t.message ?: t.javaClass.simpleName
                    EventLogStore.log("WS", "Failure (http=${code ?: "none"}): $reason")
                    status.value = if (!hasInternet()) ConnectionStatus.OFFLINE else ConnectionStatus.ERROR
                    statusDetail.value = when {
                        code == 401 -> "Unauthorized (check secret)"
                        !hasInternet() -> "Offline (paused)"
                        else -> "Disconnected, retrying..."
                    }
                    refreshServiceNotification()
                    if (code != 401 && store.loadConfig().serviceEnabled) {
                        scheduleConnect(immediate = false)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(wsLock) {
                        if (webSocket !== activeWs) return
                        activeWs = null
                    }
                    EventLogStore.log("WS", "Closed (code=$code, reason=${reason.ifBlank { "none" }})")
                    if (store.loadConfig().serviceEnabled) {
                        status.value = ConnectionStatus.CONNECTING
                        statusDetail.value = "Reconnecting..."
                        refreshServiceNotification()
                        scheduleConnect(immediate = false)
                    }
                }
            })
        }
    }

    fun handleWake(wake: WakeMessage) {
        EventLogStore.log("WS", "Unlock wake received (sid=${wake.sessionId.take(8)}...)")
        scope.launch {
            UnlockPromptLauncher.withPartialWakeLock(applicationContext, "blowunlock:ws_wake", 10_000L) {
                try {
                    val session = sessionClient.openUnlockSession(wake) { deviceId ->
                        val pc = store.findByDeviceId(deviceId) ?: return@openUnlockSession null
                        store.decryptEncryptionKey(pc)
                    }
                    UnlockPromptLauncher.present(applicationContext, store, session)
                } catch (e: Exception) {
                    EventLogStore.log("WS", "Unlock session failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun startForegroundCompat(includeWs: Boolean, includeBt: Boolean, actionName: String): Boolean {
        val notif = buildServiceNotification(buildSummaryText())
        var fgsLabel = "default"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var fgsType = 0
                val labels = mutableListOf<String>()
                if (includeWs) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                    labels.add("remoteMessaging")
                }
                if (includeBt && BluetoothUnlockServer.hasConnectPermission(this)) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    labels.add("connectedDevice")
                }
                if (fgsType == 0) {
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                    labels.add("remoteMessaging(fallback)")
                }
                fgsLabel = labels.joinToString("|")
                startForeground(NOTIF_SERVICE_ID, notif, fgsType)
            } else {
                startForeground(NOTIF_SERVICE_ID, notif)
            }
            true
        } catch (e: Exception) {
            EventLogStore.log(
                "SVC",
                "startForeground failed (type=$fgsLabel, action=$actionName): ${e.javaClass.simpleName}: ${e.message}"
            )
            false
        }
    }

    private fun buildSummaryText(): String {
        val cfg = store.loadConfig()
        val parts = mutableListOf<String>()
        if (cfg.serviceEnabled) parts.add("Relay: ${statusDetail.value}")
        if (cfg.btFallbackEnabled) parts.add("BT: ${BluetoothUnlockServer.btStatus.value}")
        return parts.joinToString(" • ").ifBlank { "Active" }
    }

    private fun refreshServiceNotification() {
        if (!isRunning.value) return
        val cfg = store.loadConfig()
        if (!cfg.serviceEnabled && !cfg.btFallbackEnabled) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_SERVICE_ID, buildServiceNotification(buildSummaryText()))
        } catch (_: Exception) {
        }
    }

    private fun buildServiceNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("BlowUnlock")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Background Service", NotificationManager.IMPORTANCE_LOW)
        )
        UnlockPromptLauncher.ensurePromptChannel(this)
    }
}
