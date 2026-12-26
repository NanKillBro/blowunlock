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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.core.app.NotificationCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.data.ServerConfig
import dev.blowunlock.app.network.BluetoothUnlockServer
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.network.UnlockTransport
import dev.blowunlock.app.ui.MainActivity
import dev.blowunlock.protocol.PacketFraming
import dev.blowunlock.protocol.PhoneWsAckMessage
import dev.blowunlock.protocol.PhoneWsInboundMessage
import dev.blowunlock.protocol.PhoneWsRelayCloseMessage
import dev.blowunlock.protocol.PhoneWsRelayFrameMessage
import dev.blowunlock.protocol.ProtocolJson
import dev.blowunlock.protocol.WakeMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

enum class ConnectionStatus {
    STOPPED,
    CONNECTING,
    CONNECTED,
    OFFLINE,
    ERROR
}

private class DirectWsUnlockTransport(
    private val ws: WebSocket,
    private val sessionId: String,
    override val transportName: String = "Cloud"
) : UnlockTransport {
    private val closed = AtomicBoolean(false)

    override fun sendFrame(frame: ByteArray) {
        if (closed.get()) throw IOException("Direct relay session already closed")
        val msg = ProtocolJson.codec.encodeToString(
            PhoneWsRelayFrameMessage(
                sessionId = sessionId,
                dataB64 = Base64.encodeToString(frame, Base64.NO_WRAP)
            )
        )
        if (!ws.send(msg)) {
            throw IOException("Direct WebSocket send failed (connection closed)")
        }
    }

    override fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        val msg = ProtocolJson.codec.encodeToString(
            PhoneWsRelayCloseMessage(
                sessionId = sessionId,
                code = 1000,
                reason = reason
            )
        )
        ws.send(msg)
    }
}

class RelayWakeService : Service() {

    companion object {
        const val ACTION_START = "dev.blowunlock.START"
        const val ACTION_STOP = "dev.blowunlock.STOP"
        const val ACTION_RECONNECT = "dev.blowunlock.RECONNECT"
        const val ACTION_SYNC = "dev.blowunlock.SYNC"
        const val ACTION_RETRY_BT = "dev.blowunlock.RETRY_BT"
        const val ACTION_PING = "dev.blowunlock.PING"

        private const val CHANNEL_SERVICE = "blowunlock_service"
        private const val NOTIF_SERVICE_ID = 101

        val isRunning = MutableStateFlow(false)
        val status = MutableStateFlow(ConnectionStatus.STOPPED)
        val statusDetail = MutableStateFlow("Stopped")
        val directRelayActive = MutableStateFlow(false)
        val lastWsPingMs = MutableStateFlow<Long?>(null)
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
    @Volatile
    private var pingSentElapsedMs = 0L

    private val pendingDirectFrames = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()

    private lateinit var connectivityManager: ConnectivityManager
    private var netRegistered = false
    private var receiversRegistered = false

    // Track the active default network so Wi-Fi-only mode disconnects cleanly on 4G handoff
    // or when Wi-Fi loses validation (e.g. Private DNS drop).
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val transport = describeNetwork(network)
            EventLogStore.log("NET", "Default network available ($transport)")
            evaluateNetworkPolicy(network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            evaluateNetworkPolicy(network, networkCapabilities)
        }

        override fun onLost(network: Network) {
            val cfg = store.loadConfig()
            if (!cfg.serviceEnabled) return
            if (!isWsNetworkAllowed(cfg, null)) {
                EventLogStore.log("NET", "Default network lost; pausing WebSocket")
                pauseWebSocketForPolicy(cfg, "network lost")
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
            ACTION_PING -> {
                sendWsPingNow()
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
            "App task removed from recents (ws=${cfg.serviceEnabled}, wifiOnly=${cfg.wsWifiOnly}, bt=${cfg.btFallbackEnabled}, btStatus=${BluetoothUnlockServer.btStatus.value})"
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
            registerNetworkWatcher()
            if (isWsNetworkAllowed(cfg)) {
                backoffMs = 1_000L
                scheduleConnect(immediate = true)
            } else {
                pauseWebSocketForPolicy(cfg, if (cfg.wsWifiOnly) "non-wifi" else "offline")
            }
        } else {
            stopWebSocketOnly()
            unregisterNetworkWatcher()
        }
        refreshServiceNotification()
    }

    private fun evaluateNetworkPolicy(network: Network, explicitCaps: NetworkCapabilities? = null) {
        val cfg = store.loadConfig()
        if (!cfg.serviceEnabled) return
        val caps = explicitCaps ?: connectivityManager.getNetworkCapabilities(network)
        if (isCapsAllowedForWs(cfg, caps)) {
            if (status.value != ConnectionStatus.CONNECTED) {
                backoffMs = 1_000L
                scheduleConnect(immediate = true)
            }
        } else {
            pauseWebSocketForPolicy(cfg, if (cfg.wsWifiOnly) "non-wifi" else "offline")
        }
    }

    private fun pauseWebSocketForPolicy(cfg: ServerConfig, reason: String) {
        val hadActive = synchronized(wsLock) {
            val active = activeWs != null || connectJob != null
            connectJob?.cancel()
            connectJob = null
            waitingBackoff = false
            // Send clean close(1000) so the VPS immediately evicts this WS and falls back to FCM.
            activeWs?.close(1000, reason)
            activeWs = null
            active
        }
        failPendingDirectSessions("WebSocket paused ($reason)")
        directRelayActive.value = false
        lastWsPingMs.value = null
        status.value = ConnectionStatus.OFFLINE
        statusDetail.value = if (cfg.wsWifiOnly && hasInternet()) {
            "Paused (Wi-Fi only)"
        } else {
            "Offline (paused)"
        }
        if (hadActive) {
            EventLogStore.log("WS", "Paused ($reason)")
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
        failPendingDirectSessions("WebSocket stopped ($reason)")
        directRelayActive.value = false
        lastWsPingMs.value = null
        status.value = ConnectionStatus.STOPPED
        statusDetail.value = "Stopped"
        if (hadActive) {
            EventLogStore.log("WS", "Disconnected ($reason)")
        }
    }

    private fun failPendingDirectSessions(reason: String) {
        val err = IllegalStateException(reason)
        val keys = pendingDirectFrames.keys.toList()
        for (k in keys) {
            pendingDirectFrames.remove(k)?.completeExceptionally(err)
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
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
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

    private fun isWsNetworkAllowed(cfg: ServerConfig, network: Network? = connectivityManager.activeNetwork): Boolean {
        val net = network ?: return false
        val caps = connectivityManager.getNetworkCapabilities(net) ?: return false
        return isCapsAllowedForWs(cfg, caps)
    }

    private fun isCapsAllowedForWs(cfg: ServerConfig, caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (!cfg.wsWifiOnly) return true
        // Require validated Wi-Fi (not cellular) so broken/unvalidated Wi-Fi falls back cleanly to FCM.
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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
                    val cfgCheck = store.loadConfig()
                    if (!isWsNetworkAllowed(cfgCheck)) {
                        waitingBackoff = false
                        pauseWebSocketForPolicy(cfgCheck, if (cfgCheck.wsWifiOnly) "non-wifi" else "offline")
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
        if (!isWsNetworkAllowed(cfg)) {
            pauseWebSocketForPolicy(cfg, if (cfg.wsWifiOnly) "non-wifi" else "offline")
            return
        }

        val wsBase = cfg.vpsUrl
            .replaceFirst("https://", "wss://", ignoreCase = true)
            .replaceFirst("http://", "ws://", ignoreCase = true)
            .trimEnd('/')
        val encodedPhoneId = URLEncoder.encode(cfg.phoneId, "UTF-8")
        val url = "$wsBase/api/phone/ws?phoneId=$encodedPhoneId&direct=1"

        status.value = ConnectionStatus.CONNECTING
        statusDetail.value = "Connecting to relay..."
        refreshServiceNotification()
        EventLogStore.log("WS", "Connecting (${describeNetwork(connectivityManager.activeNetwork)}, wifiOnly=${cfg.wsWifiOnly})")

        val req = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${cfg.adminSecret}")
                .build()
        } catch (e: Exception) {
            status.value = ConnectionStatus.ERROR
            statusDetail.value = "Invalid VPS URL"
            refreshServiceNotification()
            EventLogStore.log("WS", "Invalid relay URL: ${e.javaClass.simpleName}")
            return
        }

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
                    val directSupported = response.header("X-Direct-Relay") == "1"
                    backoffMs = 2_000L
                    directRelayActive.value = directSupported
                    status.value = ConnectionStatus.CONNECTED
                    statusDetail.value = if (store.isWsWifiOnlyEnabled()) "Connected (Wi-Fi)" else "Connected"
                    refreshServiceNotification()
                    EventLogStore.log("WS", "Connected to relay (direct=$directSupported)")
                    sendWsPingNow(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text == "pong") {
                        val sentAt = pingSentElapsedMs
                        if (sentAt > 0L) {
                            lastWsPingMs.value = (SystemClock.elapsedRealtime() - sentAt).coerceAtLeast(1L)
                            pingSentElapsedMs = 0L
                        }
                        return
                    }
                    val env = try {
                        ProtocolJson.codec.decodeFromString<PhoneWsInboundMessage>(text)
                    } catch (_: Exception) {
                        return
                    }
                    when (env.type) {
                        "unlock_wake" -> {
                            if (env.sessionId.isBlank() || env.joinToken.isBlank()) return
                            if (env.direct) {
                                handleDirectWake(webSocket, env)
                            } else {
                                val localVps = store.getVpsUrl()
                                if (localVps.isBlank()) return
                                handleWake(
                                    WakeMessage(
                                        type = env.type,
                                        sessionId = env.sessionId,
                                        relayUrl = RelaySessionClient.deriveRelayUrl(localVps),
                                        joinToken = env.joinToken
                                    )
                                )
                            }
                        }
                        "relay_frame" -> {
                            if (env.sessionId.isBlank() || env.dataB64.isBlank() || env.dataB64.length > 200_000) return
                            val raw = runCatching { Base64.decode(env.dataB64, Base64.DEFAULT) }.getOrNull() ?: return
                            pendingDirectFrames.remove(env.sessionId)?.complete(raw)
                        }
                        "relay_close" -> {
                            if (env.sessionId.isBlank()) return
                            pendingDirectFrames.remove(env.sessionId)?.completeExceptionally(
                                IllegalStateException("Relay closed (${env.code}: ${env.reason})")
                            )
                        }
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
                    failPendingDirectSessions("WebSocket failure")
                    directRelayActive.value = false
                    lastWsPingMs.value = null
                    val code = response?.code
                    val reason = t.message ?: t.javaClass.simpleName
                    EventLogStore.log("WS", "Failure (http=${code ?: "none"}): $reason")
                    val curCfg = store.loadConfig()
                    if (!isWsNetworkAllowed(curCfg)) {
                        pauseWebSocketForPolicy(curCfg, if (curCfg.wsWifiOnly) "non-wifi" else "offline")
                        return
                    }
                    status.value = ConnectionStatus.ERROR
                    statusDetail.value = if (code == 401) {
                        "Unauthorized (check secret)"
                    } else {
                        "Disconnected, retrying..."
                    }
                    refreshServiceNotification()
                    if (code != 401 && curCfg.serviceEnabled) {
                        scheduleConnect(immediate = false)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(wsLock) {
                        if (webSocket !== activeWs) return
                        activeWs = null
                    }
                    failPendingDirectSessions("WebSocket closed ($code)")
                    directRelayActive.value = false
                    lastWsPingMs.value = null
                    EventLogStore.log("WS", "Closed (code=$code, reason=${reason.ifBlank { "none" }})")
                    val curCfg = store.loadConfig()
                    if (curCfg.serviceEnabled) {
                        if (!isWsNetworkAllowed(curCfg)) {
                            pauseWebSocketForPolicy(curCfg, if (curCfg.wsWifiOnly) "non-wifi" else "offline")
                        } else {
                            status.value = ConnectionStatus.CONNECTING
                            statusDetail.value = "Reconnecting..."
                            refreshServiceNotification()
                            scheduleConnect(immediate = false)
                        }
                    }
                }
            })
        }
    }

    private fun sendWsPingNow(wsOverride: WebSocket? = null) {
        val ws = wsOverride ?: synchronized(wsLock) { activeWs } ?: return
        pingSentElapsedMs = SystemClock.elapsedRealtime()
        if (!ws.send("ping")) {
            pingSentElapsedMs = 0L
        }
    }

    private fun handleDirectWake(webSocket: WebSocket, env: PhoneWsInboundMessage) {
        val wakeStartMs = SystemClock.elapsedRealtime()
        val frameDeferred = CompletableDeferred<ByteArray>()
        pendingDirectFrames[env.sessionId] = frameDeferred

        // Acknowledge immediately so VPS cancels the 500ms FCM fallback timer and flushes 0xB1 directly.
        val ackJson = ProtocolJson.codec.encodeToString(
            PhoneWsAckMessage(sessionId = env.sessionId, joinToken = env.joinToken)
        )
        if (!webSocket.send(ackJson)) {
            pendingDirectFrames.remove(env.sessionId)
            EventLogStore.log("WS", "Direct wake ACK send failed")
            return
        }

        EventLogStore.log("WS", "Direct unlock wake received (0-RTT relay)")
        scope.launch {
            UnlockPromptLauncher.withPartialWakeLock(applicationContext, "blowunlock:ws_wake", 10_000L) {
                val prewarmed = UnlockPromptLauncher.prewarmSinglePc(store)
                try {
                    val rawFrame = withTimeout(RelaySessionClient.DEFAULT_UNLOCK_TIMEOUT_MS) {
                        frameDeferred.await()
                    }
                    val netElapsedMs = SystemClock.elapsedRealtime() - wakeStartMs
                    val reader = PacketFraming.StreamFrameReader()
                    reader.feed(rawFrame)
                    val frame = reader.poll() ?: throw IllegalStateException("Incomplete direct relay frame")
                    val transport = DirectWsUnlockTransport(webSocket, env.sessionId, "Cloud")
                    val session = RelaySessionClient.decodeUnlockRequestFrame(
                        frame = frame,
                        sessionId = env.sessionId,
                        transport = transport,
                        netElapsedMs = netElapsedMs
                    ) { deviceId ->
                        if (prewarmed != null && prewarmed.deviceId == deviceId) {
                            prewarmed.encryptionKey.await()
                        } else {
                            val pc = store.findByDeviceId(deviceId) ?: return@decodeUnlockRequestFrame null
                            store.decryptEncryptionKey(pc)
                        }
                    }
                    UnlockPromptLauncher.present(
                        context = applicationContext,
                        store = store,
                        session = session,
                        prewarmed = prewarmed,
                        wakeStartElapsedMs = wakeStartMs
                    )
                } catch (e: Exception) {
                    prewarmed?.cancelUnused()
                    pendingDirectFrames.remove(env.sessionId)
                    runCatching {
                        webSocket.send(
                            ProtocolJson.codec.encodeToString(
                                PhoneWsRelayCloseMessage(sessionId = env.sessionId, code = 1000, reason = "error")
                            )
                        )
                    }
                    EventLogStore.log("WS", "Direct unlock failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    fun handleWake(wake: WakeMessage) {
        val wakeStartMs = SystemClock.elapsedRealtime()
        EventLogStore.log("WS", "Unlock wake received")
        scope.launch {
            UnlockPromptLauncher.withPartialWakeLock(applicationContext, "blowunlock:ws_wake", 10_000L) {
                val prewarmed = UnlockPromptLauncher.prewarmSinglePc(store)
                try {
                    val session = sessionClient.openUnlockSession(wake) { deviceId ->
                        if (prewarmed != null && prewarmed.deviceId == deviceId) {
                            prewarmed.encryptionKey.await()
                        } else {
                            val pc = store.findByDeviceId(deviceId) ?: return@openUnlockSession null
                            store.decryptEncryptionKey(pc)
                        }
                    }
                    UnlockPromptLauncher.present(
                        context = applicationContext,
                        store = store,
                        session = session,
                        prewarmed = prewarmed,
                        wakeStartElapsedMs = wakeStartMs
                    )
                } catch (e: Exception) {
                    prewarmed?.cancelUnused()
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
