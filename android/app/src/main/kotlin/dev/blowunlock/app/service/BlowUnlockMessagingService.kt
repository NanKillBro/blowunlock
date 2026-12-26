package dev.blowunlock.app.service

import android.content.Context
import android.os.SystemClock
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.data.FirebaseClientConfig
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.protocol.WakeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume

object FcmRegistrar {
    private val _fcmStatus = MutableStateFlow("Not configured")
    val fcmStatus: StateFlow<String> = _fcmStatus.asStateFlow()

    fun ensureInitialized(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (isAvailable(appCtx)) return true
        val saved = DeviceStore(appCtx).getFirebaseConfig() ?: return false
        return initializeWithConfig(appCtx, saved)
    }

    fun isAvailable(context: Context): Boolean {
        return try {
            FirebaseApp.getApps(context.applicationContext).isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun parseGoogleServicesJson(rawJson: String, targetPackage: String = "dev.blowunlock.app"): FirebaseClientConfig {
        val root = Json.parseToJsonElement(rawJson).jsonObject
        val projectInfo = root["project_info"]?.jsonObject
            ?: throw IllegalArgumentException("Missing project_info in google-services.json")
        val projectId = projectInfo["project_id"]?.jsonPrimitive?.content.orEmpty().trim()
        val projectNumber = projectInfo["project_number"]?.jsonPrimitive?.content.orEmpty().trim()
        val clients = root["client"]?.jsonArray
            ?: throw IllegalArgumentException("Missing client array in google-services.json")
        val clientObj = clients.map { it.jsonObject }.firstOrNull { c ->
            c["client_info"]?.jsonObject
                ?.get("android_client_info")?.jsonObject
                ?.get("package_name")?.jsonPrimitive?.content == targetPackage
        } ?: clients.firstOrNull()?.jsonObject
            ?: throw IllegalArgumentException("No Android client found in google-services.json")

        val appId = clientObj["client_info"]?.jsonObject
            ?.get("mobilesdk_app_id")?.jsonPrimitive?.content.orEmpty().trim()
        val apiKey = clientObj["api_key"]?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("current_key")?.jsonPrimitive?.content.orEmpty().trim()

        if (projectId.isBlank() || projectNumber.isBlank() || appId.isBlank() || apiKey.isBlank()) {
            throw IllegalArgumentException("Incomplete google-services.json (need project_id, project_number, mobilesdk_app_id, api_key)")
        }
        return FirebaseClientConfig(
            projectId = projectId,
            projectNumber = projectNumber,
            applicationId = appId,
            apiKey = apiKey
        )
    }

    fun importGoogleServicesJson(context: Context, store: DeviceStore, rawJson: String): Result<String> {
        EventLogStore.init(context)
        return try {
            val cfg = parseGoogleServicesJson(rawJson, context.packageName)
            store.saveFirebaseConfig(cfg)
            val appCtx = context.applicationContext
            // Re-initialize default FirebaseApp if already initialized from a previous runtime import.
            try {
                FirebaseApp.getApps(appCtx).forEach { it.delete() }
            } catch (_: Exception) {
            }
            if (!initializeWithConfig(appCtx, cfg)) {
                return Result.failure(IllegalStateException("Failed initializing FirebaseApp"))
            }
            _fcmStatus.value = "Imported (${cfg.projectId}) — enable toggle"
            EventLogStore.log("FCM", "Imported google-services.json for project=${cfg.projectId}")
            Result.success(cfg.projectId)
        } catch (e: Exception) {
            EventLogStore.log("FCM", "Import failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun initializeWithConfig(appCtx: Context, cfg: FirebaseClientConfig): Boolean {
        return try {
            val opts = FirebaseOptions.Builder()
                .setProjectId(cfg.projectId)
                .setGcmSenderId(cfg.projectNumber)
                .setApplicationId(cfg.applicationId)
                .setApiKey(cfg.apiKey)
                .build()
            FirebaseApp.initializeApp(appCtx, opts) != null
        } catch (e: Exception) {
            EventLogStore.log("FCM", "FirebaseApp init failed: ${e.message}")
            false
        }
    }

    suspend fun fetchToken(context: Context): String? {
        if (!isAvailable(context)) return null
        return suspendCancellableCoroutine { cont ->
            try {
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        cont.resume(task.result)
                    } else {
                        EventLogStore.log("FCM", "Token fetch failed: ${task.exception?.message ?: "unknown"}")
                        cont.resume(null)
                    }
                }
            } catch (e: Exception) {
                EventLogStore.log("FCM", "Token fetch error: ${e.message}")
                cont.resume(null)
            }
        }
    }

    suspend fun syncRegistration(
        context: Context,
        store: DeviceStore,
        relayClient: RelaySessionClient
    ): Result<Unit> {
        EventLogStore.init(context)
        if (!isAvailable(context)) {
            _fcmStatus.value = "Not built with google-services.json"
            return Result.failure(IllegalStateException("Firebase not initialized in this build"))
        }
        val cfg = store.loadConfig()
        if (cfg.vpsUrl.isBlank() || cfg.adminSecret.isBlank()) {
            _fcmStatus.value = "Set VPS URL & secret first"
            return Result.failure(IllegalStateException("Missing VPS config"))
        }
        _fcmStatus.value = "Registering with VPS..."
        val token = fetchToken(context)
        if (token.isNullOrBlank()) {
            _fcmStatus.value = "Failed getting FCM token"
            return Result.failure(IllegalStateException("Could not obtain FCM token"))
        }
        store.setFcmToken(token)
        val res = relayClient.registerFcmToken(cfg.vpsUrl, cfg.adminSecret, cfg.phoneId, token)
        if (res.isSuccess) {
            _fcmStatus.value = "Ready (registered with VPS)"
            EventLogStore.log("FCM", "Registered FCM token with VPS")
        } else {
            val msg = res.exceptionOrNull()?.message ?: "Registration failed"
            _fcmStatus.value = msg
            EventLogStore.log("FCM", "VPS registration error: $msg")
        }
        return res
    }

    suspend fun unregister(
        context: Context,
        store: DeviceStore,
        relayClient: RelaySessionClient
    ) {
        EventLogStore.init(context)
        val cfg = store.loadConfig()
        relayClient.unregisterFcmToken(cfg.vpsUrl, cfg.adminSecret, cfg.phoneId)
        _fcmStatus.value = "Off"
        EventLogStore.log("FCM", "Unregistered FCM wake from VPS")
    }
}

class BlowUnlockMessagingService : FirebaseMessagingService() {

    companion object {
        private const val STALE_FCM_WAKE_MAX_AGE_MS = 20_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionClient = RelaySessionClient()

    override fun onNewToken(token: String) {
        EventLogStore.init(applicationContext)
        val store = DeviceStore(applicationContext)
        store.setFcmToken(token)
        EventLogStore.log("FCM", "Received refreshed FCM token")
        val cfg = store.loadConfig()
        if (cfg.fcmEnabled && cfg.vpsUrl.isNotBlank() && cfg.adminSecret.isNotBlank()) {
            scope.launch {
                val res = sessionClient.registerFcmToken(cfg.vpsUrl, cfg.adminSecret, cfg.phoneId, token)
                if (res.isSuccess) {
                    EventLogStore.log("FCM", "Synced refreshed token with VPS")
                } else {
                    EventLogStore.log("FCM", "Failed syncing refreshed token: ${res.exceptionOrNull()?.message}")
                }
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val wakeStartMs = SystemClock.elapsedRealtime()
        EventLogStore.init(applicationContext)
        val data = message.data
        val type = data["type"].orEmpty()
        val sessionId = data["sessionId"].orEmpty()
        val joinToken = data["joinToken"].orEmpty()
        if (type != "unlock_wake" || sessionId.isBlank() || joinToken.isBlank()) {
            return
        }

        val sentTime = message.sentTime
        if (sentTime > 0L) {
            val ageMs = System.currentTimeMillis() - sentTime
            if (ageMs > STALE_FCM_WAKE_MAX_AGE_MS) {
                EventLogStore.log(
                    "FCM",
                    "Ignored stale unlock wake (age=${ageMs / 1000}s)"
                )
                return
            }
        }

        val store = DeviceStore(applicationContext)
        val vpsUrl = store.getVpsUrl()
        if (vpsUrl.isBlank()) {
            EventLogStore.log("FCM", "Ignored wake: VPS URL not configured")
            return
        }
        // Always derive relayUrl from the locally configured VPS URL (never trust relayUrl from FCM data).
        val relayUrl = RelaySessionClient.deriveRelayUrl(vpsUrl)

        EventLogStore.log("FCM", "High-priority unlock wake received")
        val wake = WakeMessage(
            type = type,
            sessionId = sessionId,
            relayUrl = relayUrl,
            joinToken = joinToken
        )

        // Run synchronously on Firebase's background worker thread while holding a bounded
        // PARTIAL_WAKE_LOCK so the kernel cannot suspend the CPU mid-handshake when unplugged.
        UnlockPromptLauncher.withPartialWakeLock(applicationContext, "blowunlock:fcm_wake", 10_000L) {
            // Overlap StrongBox Cipher init & encryptionKey TEE decrypt with the /relay network handshake.
            val prewarmed = UnlockPromptLauncher.prewarmSinglePc(store)
            runBlocking {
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
                    EventLogStore.log("FCM", "Unlock session failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }
}
