package dev.blowunlock.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.network.ActiveUnlockSession
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.ui.MainActivity
import dev.blowunlock.app.ui.UnlockPromptActivity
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class ConnectionStatus {
    STOPPED,
    CONNECTING,
    CONNECTED,
    ERROR
}

object PendingUnlockRegistry {
    private val sessions = ConcurrentHashMap<String, ActiveUnlockSession>()

    fun put(session: ActiveUnlockSession) {
        sessions[session.sessionId] = session
    }

    fun take(sessionId: String): ActiveUnlockSession? = sessions.remove(sessionId)

    fun peek(sessionId: String): ActiveUnlockSession? = sessions[sessionId]
}

class RelayWakeService : Service() {

    companion object {
        const val ACTION_START = "dev.blowunlock.START"
        const val ACTION_STOP = "dev.blowunlock.STOP"
        const val ACTION_RECONNECT = "dev.blowunlock.RECONNECT"

        private const val CHANNEL_SERVICE = "blowunlock_service"
        private const val CHANNEL_PROMPT = "blowunlock_prompt"
        private const val NOTIF_SERVICE_ID = 101
        private const val NOTIF_PROMPT_ID = 102

        val status = MutableStateFlow(ConnectionStatus.STOPPED)
        val statusDetail = MutableStateFlow("Stopped")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: DeviceStore
    private val sessionClient = RelaySessionClient()
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(60, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeWs: WebSocket? = null
    private var connectJob: Job? = null
    private var backoffMs = 2_000L

    private lateinit var connectivityManager: ConnectivityManager
    private var netRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (status.value != ConnectionStatus.CONNECTED) {
                backoffMs = 1_000L
                scheduleConnect(immediate = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = DeviceStore(applicationContext)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                store.setServiceEnabled(false)
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                backoffMs = 1_000L
                activeWs?.close(1000, "reconnect")
                activeWs = null
                startForegroundCompat()
                scheduleConnect(immediate = true)
            }
            else -> {
                store.setServiceEnabled(true)
                startForegroundCompat()
                registerNetworkWatcher()
                scheduleConnect(immediate = true)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun teardown() {
        connectJob?.cancel()
        activeWs?.close(1000, "stopped")
        activeWs = null
        if (netRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            netRegistered = false
        }
        status.value = ConnectionStatus.STOPPED
        statusDetail.value = "Stopped"
    }

    private fun registerNetworkWatcher() {
        if (netRegistered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivityManager.registerNetworkCallback(req, networkCallback)
            netRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun scheduleConnect(immediate: Boolean) {
        connectJob?.cancel()
        connectJob = scope.launch {
            if (!immediate) {
                delay(backoffMs)
                backoffMs = min(backoffMs * 2, 60_000L)
            }
            if (!isActive) return@launch
            connectNow()
        }
    }

    private fun connectNow() {
        val cfg = store.loadConfig()
        if (cfg.vpsUrl.isBlank() || cfg.adminSecret.isBlank()) {
            status.value = ConnectionStatus.ERROR
            statusDetail.value = "Set VPS URL and secret first"
            updateServiceNotification("Waiting for VPS configuration")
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
        updateServiceNotification("Connecting to relay...")

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.adminSecret}")
            .build()

        activeWs?.cancel()
        activeWs = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoffMs = 2_000L
                status.value = ConnectionStatus.CONNECTED
                statusDetail.value = "Connected"
                updateServiceNotification("Connected to self-hosted relay")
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

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeWs) return
                val code = response?.code
                status.value = ConnectionStatus.ERROR
                statusDetail.value = if (code == 401) "Unauthorized (check secret)" else "Disconnected, retrying..."
                updateServiceNotification(statusDetail.value)
                if (code != 401) {
                    scheduleConnect(immediate = false)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeWs) return
                if (status.value != ConnectionStatus.STOPPED) {
                    status.value = ConnectionStatus.CONNECTING
                    statusDetail.value = "Reconnecting..."
                    updateServiceNotification("Reconnecting...")
                    scheduleConnect(immediate = false)
                }
            }
        })
    }

    fun handleWake(wake: WakeMessage) {
        scope.launch {
            try {
                val session = sessionClient.openUnlockSession(wake) { deviceId ->
                    val pc = store.findByDeviceId(deviceId) ?: return@openUnlockSession null
                    store.decryptEncryptionKey(pc)
                }
                PendingUnlockRegistry.put(session)
                launchUnlockPrompt(session)
            } catch (_: Exception) {
            }
        }
    }

    private fun launchUnlockPrompt(session: ActiveUnlockSession) {
        val pc = store.findByDeviceId(session.deviceId)
        val intent = Intent(this, UnlockPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(UnlockPromptActivity.EXTRA_SESSION_ID, session.sessionId)
            putExtra(UnlockPromptActivity.EXTRA_PC_NAME, pc?.pcName ?: "PC")
            putExtra(UnlockPromptActivity.EXTRA_PC_OS, pc?.pcOS ?: "")
        }

        val pending = PendingIntent.getActivity(
            this,
            session.sessionId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_PROMPT)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Unlock ${pc?.pcName ?: "PC"}?")
            .setContentText("${session.user} • ${session.program}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setFullScreenIntent(pending, true)
            .setContentIntent(pending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_PROMPT_ID, notif)

        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat() {
        val notif = buildServiceNotification("Starting relay service...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_SERVICE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_SERVICE_ID, notif)
        }
    }

    private fun updateServiceNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_SERVICE_ID, buildServiceNotification(text))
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
            NotificationChannel(CHANNEL_SERVICE, "Relay Connection", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROMPT, "Unlock Requests", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }
}
