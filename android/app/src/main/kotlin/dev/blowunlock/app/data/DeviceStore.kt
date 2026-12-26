package dev.blowunlock.app.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.blowunlock.app.security.SealedBlob
import dev.blowunlock.app.security.SecureKeyVault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class PairedPc(
    val deviceId: String,
    val pcName: String,
    val pcOS: String,
    val userName: String,
    val cloudToken: String,
    val encKeyCt: String,
    val encKeyIv: String,
    val pwKeyCt: String,
    val pwKeyIv: String,
    val pairedAtMs: Long
)

@Serializable
data class FirebaseClientConfig(
    val projectId: String,
    val projectNumber: String,
    val applicationId: String,
    val apiKey: String
)

enum class PromptPosition(val key: String) {
    TOP("top"),
    CENTER("center"),
    BOTTOM("bottom");

    companion object {
        fun fromKey(key: String?): PromptPosition =
            entries.firstOrNull { it.key == key } ?: TOP
    }
}

data class ServerConfig(
    val vpsUrl: String,
    val adminSecret: String,
    val phoneId: String,
    val serviceEnabled: Boolean,
    val wsWifiOnly: Boolean,
    val btFallbackEnabled: Boolean,
    val fcmEnabled: Boolean,
    val fcmToken: String,
    val instantPopupUnlocked: Boolean,
    val autoBiometricLocked: Boolean,
    val promptPosition: PromptPosition,
    val hideVpsUrl: Boolean,
    val deviceName: String
)

class DeviceStore(
    context: Context,
    private val vault: SecureKeyVault = SecureKeyVault()
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("blowunlock_store", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val KEY_VPS_URL = "vps_url"
        private const val KEY_ADMIN_CT = "admin_ct"
        private const val KEY_ADMIN_IV = "admin_iv"
        private const val KEY_PHONE_ID = "phone_id"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_WS_WIFI_ONLY = "ws_wifi_only"
        private const val KEY_BT_FALLBACK_ENABLED = "bt_fallback_enabled"
        private const val KEY_FCM_ENABLED = "fcm_enabled"
        private const val KEY_FCM_TOKEN = "fcm_token"
        private const val KEY_FIREBASE_CFG = "firebase_client_cfg"
        private const val KEY_DEVICES = "paired_pcs"
        private const val KEY_INSTANT_POPUP_UNLOCKED = "instant_popup_unlocked"
        private const val KEY_AUTO_BIOMETRIC_LOCKED = "auto_biometric_locked"
        private const val KEY_PROMPT_POSITION = "prompt_position"
        private const val KEY_HIDE_VPS_URL = "hide_vps_url"
        private const val KEY_DEVICE_NAME = "device_name"

        private val cacheLock = Any()
        @Volatile
        private var cachedPairedPcs: List<PairedPc>? = null
    }

    fun getOrCreatePhoneId(): String {
        prefs.getString(KEY_PHONE_ID, null)?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_PHONE_ID, generated).apply()
        return generated
    }

    fun getVpsUrl(): String = prefs.getString(KEY_VPS_URL, "") ?: ""

    fun isServiceEnabled(): Boolean = prefs.getBoolean(KEY_SERVICE_ENABLED, false)

    fun isWsWifiOnlyEnabled(): Boolean = prefs.getBoolean(KEY_WS_WIFI_ONLY, false)

    fun isInstantPopupUnlockedEnabled(): Boolean = prefs.getBoolean(KEY_INSTANT_POPUP_UNLOCKED, false)

    fun isAutoBiometricLockedEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_BIOMETRIC_LOCKED, true)

    fun getPromptPosition(): PromptPosition =
        PromptPosition.fromKey(prefs.getString(KEY_PROMPT_POSITION, PromptPosition.TOP.key))

    fun isHideVpsUrlEnabled(): Boolean = prefs.getBoolean(KEY_HIDE_VPS_URL, false)

    fun getDefaultDeviceName(): String {
        val sysName = runCatching {
            Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)?.trim()
        }.getOrNull()
        if (!sysName.isNullOrBlank()) return sysName
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return when {
            model.isBlank() -> mfr.ifBlank { "Android" }
            mfr.isBlank() -> model
            model.startsWith(mfr, ignoreCase = true) -> model
            else -> "$mfr $model"
        }
    }

    fun getCustomDeviceName(): String = prefs.getString(KEY_DEVICE_NAME, "")?.trim().orEmpty()

    fun getEffectiveDeviceName(): String = getCustomDeviceName().ifBlank { getDefaultDeviceName() }

    fun setDeviceName(name: String) {
        val trimmed = name.trim().take(64)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_DEVICE_NAME).apply()
        } else {
            prefs.edit().putString(KEY_DEVICE_NAME, trimmed).apply()
        }
    }

    fun loadConfig(): ServerConfig {
        val url = prefs.getString(KEY_VPS_URL, "") ?: ""
        val ct = prefs.getString(KEY_ADMIN_CT, null)
        val iv = prefs.getString(KEY_ADMIN_IV, null)
        val secret = if (ct != null && iv != null) {
            vault.decryptTransport(SealedBlob(ct, iv)) ?: ""
        } else {
            ""
        }
        return ServerConfig(
            vpsUrl = url,
            adminSecret = secret,
            phoneId = getOrCreatePhoneId(),
            serviceEnabled = prefs.getBoolean(KEY_SERVICE_ENABLED, false),
            wsWifiOnly = prefs.getBoolean(KEY_WS_WIFI_ONLY, false),
            btFallbackEnabled = prefs.getBoolean(KEY_BT_FALLBACK_ENABLED, false),
            fcmEnabled = prefs.getBoolean(KEY_FCM_ENABLED, false),
            fcmToken = prefs.getString(KEY_FCM_TOKEN, "") ?: "",
            instantPopupUnlocked = prefs.getBoolean(KEY_INSTANT_POPUP_UNLOCKED, false),
            autoBiometricLocked = prefs.getBoolean(KEY_AUTO_BIOMETRIC_LOCKED, true),
            promptPosition = getPromptPosition(),
            hideVpsUrl = prefs.getBoolean(KEY_HIDE_VPS_URL, false),
            deviceName = getCustomDeviceName()
        )
    }

    fun saveConfig(vpsUrl: String, adminSecret: String) {
        val normalizedUrl = vpsUrl.trim().trimEnd('/')
        val editor = prefs.edit().putString(KEY_VPS_URL, normalizedUrl)
        if (adminSecret.isNotBlank()) {
            val sealed = vault.encryptTransport(adminSecret.trim())
            editor.putString(KEY_ADMIN_CT, sealed.ciphertextB64)
            editor.putString(KEY_ADMIN_IV, sealed.ivB64)
        } else {
            editor.remove(KEY_ADMIN_CT).remove(KEY_ADMIN_IV)
        }
        editor.apply()
    }

    fun setServiceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
    }

    fun setWsWifiOnlyEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WS_WIFI_ONLY, enabled).apply()
    }

    fun setBtFallbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BT_FALLBACK_ENABLED, enabled).apply()
    }

    fun setFcmEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FCM_ENABLED, enabled).apply()
    }

    fun setFcmToken(token: String) {
        prefs.edit().putString(KEY_FCM_TOKEN, token).apply()
    }

    fun setInstantPopupUnlockedEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INSTANT_POPUP_UNLOCKED, enabled).apply()
    }

    fun setAutoBiometricLockedEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_BIOMETRIC_LOCKED, enabled).apply()
    }

    fun setPromptPosition(position: PromptPosition) {
        prefs.edit().putString(KEY_PROMPT_POSITION, position.key).apply()
    }

    fun setHideVpsUrlEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_VPS_URL, enabled).apply()
    }

    fun getFirebaseConfig(): FirebaseClientConfig? {
        val raw = prefs.getString(KEY_FIREBASE_CFG, null) ?: return null
        return try {
            json.decodeFromString<FirebaseClientConfig>(raw)
        } catch (_: Exception) {
            null
        }
    }

    fun saveFirebaseConfig(config: FirebaseClientConfig) {
        prefs.edit().putString(KEY_FIREBASE_CFG, json.encodeToString(config)).apply()
    }

    fun clearFirebaseConfig() {
        prefs.edit().remove(KEY_FIREBASE_CFG).apply()
    }

    fun getPairedPcs(): List<PairedPc> {
        cachedPairedPcs?.let { return it }
        synchronized(cacheLock) {
            cachedPairedPcs?.let { return it }
            val raw = prefs.getString(KEY_DEVICES, null)
            val parsed = if (raw == null) {
                emptyList()
            } else {
                try {
                    json.decodeFromString<List<PairedPc>>(raw)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            cachedPairedPcs = parsed
            return parsed
        }
    }

    fun findByDeviceId(deviceId: String): PairedPc? =
        getPairedPcs().firstOrNull { it.deviceId == deviceId }

    fun decryptEncryptionKey(pc: PairedPc): String? =
        vault.decryptTransport(SealedBlob(pc.encKeyCt, pc.encKeyIv))

    fun savePairedPc(
        deviceId: String,
        pcName: String,
        pcOS: String,
        userName: String,
        cloudToken: String,
        encryptionKey: String,
        sealedPwKey: SealedBlob
    ) {
        val sealedEncKey = vault.encryptTransport(encryptionKey)
        synchronized(cacheLock) {
            val current = getPairedPcs().filterNot { it.deviceId == deviceId }.toMutableList()
            current.add(
                PairedPc(
                    deviceId = deviceId,
                    pcName = pcName,
                    pcOS = pcOS,
                    userName = userName,
                    cloudToken = cloudToken,
                    encKeyCt = sealedEncKey.ciphertextB64,
                    encKeyIv = sealedEncKey.ivB64,
                    pwKeyCt = sealedPwKey.ciphertextB64,
                    pwKeyIv = sealedPwKey.ivB64,
                    pairedAtMs = System.currentTimeMillis()
                )
            )
            val immutable = current.toList()
            cachedPairedPcs = immutable
            prefs.edit().putString(KEY_DEVICES, json.encodeToString(immutable)).apply()
        }
    }

    fun removePairedPc(deviceId: String): PairedPc? {
        val target: PairedPc?
        synchronized(cacheLock) {
            val list = getPairedPcs()
            target = list.firstOrNull { it.deviceId == deviceId }
            val updated = list.filterNot { it.deviceId == deviceId }
            cachedPairedPcs = updated
            prefs.edit().putString(KEY_DEVICES, json.encodeToString(updated)).apply()
        }
        vault.deleteBiometricKey(deviceId)
        return target
    }
}
