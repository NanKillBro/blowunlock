package dev.blowunlock.app.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.network.ActiveUnlockSession
import dev.blowunlock.app.security.SecureKeyVault
import dev.blowunlock.app.ui.UnlockPromptActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher

data class PrewarmedUnlock(
    val deviceId: String,
    val cipher: Deferred<Result<Cipher>>,
    val encryptionKey: Deferred<String?>
) {
    fun cancelUnused() {
        cipher.cancel()
        encryptionKey.cancel()
    }
}

data class PendingUnlockPrompt(
    val session: ActiveUnlockSession,
    val preparedCipher: Deferred<Result<Cipher>>?
)

object PendingUnlockRegistry {
    private val prompts = ConcurrentHashMap<String, PendingUnlockPrompt>()
    private val activeDevices = ConcurrentHashMap<String, Long>()
    private val seenSessions = ConcurrentHashMap<String, Long>()

    fun tryClaim(sessionId: String, deviceId: String): Boolean {
        val now = System.currentTimeMillis()
        // Prune stale session markers opportunistically.
        seenSessions.entries.removeIf { now - it.value > 120_000L }

        if (seenSessions.putIfAbsent(sessionId, now) != null) {
            return false
        }

        var claimed = false
        activeDevices.compute(deviceId) { _, prev ->
            if (prev == null || now - prev > 120_000L) {
                claimed = true
                now
            } else {
                prev
            }
        }
        if (!claimed) {
            seenSessions.remove(sessionId)
        }
        return claimed
    }

    fun releaseDevice(deviceId: String) {
        activeDevices.remove(deviceId)
    }

    fun put(session: ActiveUnlockSession, preparedCipher: Deferred<Result<Cipher>>? = null) {
        prompts[session.sessionId] = PendingUnlockPrompt(session, preparedCipher)
    }

    fun take(sessionId: String): PendingUnlockPrompt? = prompts.remove(sessionId)

    fun peek(sessionId: String): ActiveUnlockSession? = prompts[sessionId]?.session
}

object UnlockPromptLauncher {
    const val CHANNEL_PROMPT = "blowunlock_prompt"
    const val NOTIF_PROMPT_ID = 102

    private val _lastUnlockPerf = MutableStateFlow<String?>(null)
    val lastUnlockPerf: StateFlow<String?> = _lastUnlockPerf.asStateFlow()

    fun recordUnlockPerf(summary: String) {
        _lastUnlockPerf.value = summary
    }

    private val prepScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handoffLock = Any()
    private var handoffWakeLock: PowerManager.WakeLock? = null

    /**
     * When only a single PC is paired, pre-initialize StrongBox Cipher and decrypt encryptionKey
     * immediately on wake arrival so hardware KeyStore latency overlaps network round-trips.
     * Skipped when >1 PC is paired to avoid consuming limited StrongBox operation slots speculatively.
     */
    fun prewarmSinglePc(store: DeviceStore): PrewarmedUnlock? {
        val pcs = store.getPairedPcs()
        if (pcs.size != 1) return null
        val pc = pcs[0]
        val vault = SecureKeyVault()
        val encKeyDeferred = prepScope.async {
            runCatching { store.decryptEncryptionKey(pc) }.getOrNull()
        }
        val cipherDeferred = prepScope.async {
            runCatching {
                vault.createBiometricUnsealCipher(pc.deviceId, pc.pwKeyIv)
            }
        }
        return PrewarmedUnlock(
            deviceId = pc.deviceId,
            cipher = cipherDeferred,
            encryptionKey = encKeyDeferred
        )
    }

    inline fun <T> withPartialWakeLock(
        context: Context,
        tag: String,
        timeoutMs: Long = 15_000L,
        block: () -> T
    ): T {
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
        return try {
            block()
        } finally {
            try {
                if (wl.isHeld) wl.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun acquirePromptHandoffWakeLock(context: Context) {
        synchronized(handoffLock) {
            try {
                handoffWakeLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {
            }
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            handoffWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "blowunlock:prompt_handoff").apply {
                setReferenceCounted(false)
                acquire(4_000L)
            }
        }
    }

    fun releasePromptHandoffWakeLock() {
        synchronized(handoffLock) {
            try {
                handoffWakeLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {
            }
            handoffWakeLock = null
        }
    }

    fun ensurePromptChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROMPT, "Unlock Requests", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    fun present(
        context: Context,
        store: DeviceStore,
        session: ActiveUnlockSession,
        prewarmed: PrewarmedUnlock? = null,
        wakeStartElapsedMs: Long = 0L
    ) {
        EventLogStore.init(context)
        val pc = store.findByDeviceId(session.deviceId)
        val pcName = pc?.pcName ?: "PC"
        if (!PendingUnlockRegistry.tryClaim(session.sessionId, session.deviceId)) {
            prewarmed?.cancelUnused()
            EventLogStore.log("UNLOCK", "Deduplicated concurrent ${session.transportName} request for $pcName")
            try {
                session.close()
            } catch (_: Exception) {
            }
            return
        }

        // Reuse the StrongBox Cipher pre-warmed at wake arrival if it matches this PC;
        // otherwise cancel any mismatched speculative handle and initialize in parallel with Activity launch.
        val preparedCipher = if (prewarmed != null && prewarmed.deviceId == session.deviceId) {
            prewarmed.cipher
        } else {
            prewarmed?.cancelUnused()
            pc?.let { matchedPc ->
                prepScope.async {
                    runCatching {
                        SecureKeyVault().createBiometricUnsealCipher(matchedPc.deviceId, matchedPc.pwKeyIv)
                    }
                }
            }
        }

        PendingUnlockRegistry.put(session, preparedCipher)
        ensurePromptChannel(context)

        val intent = Intent(context, UnlockPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(UnlockPromptActivity.EXTRA_SESSION_ID, session.sessionId)
            putExtra(UnlockPromptActivity.EXTRA_PC_NAME, pcName)
            putExtra(UnlockPromptActivity.EXTRA_PC_OS, pc?.pcOS ?: "")
            putExtra(UnlockPromptActivity.EXTRA_TRANSPORT, session.transportName)
            if (wakeStartElapsedMs > 0L) {
                putExtra(UnlockPromptActivity.EXTRA_WAKE_START_ELAPSED_MS, wakeStartElapsedMs)
            }
        }

        val pending = PendingIntent.getActivity(
            context,
            session.sessionId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_PROMPT)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Unlock $pcName? (${session.transportName})")
            .setContentText("${session.user} • ${session.program}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setFullScreenIntent(pending, true)
            .setContentIntent(pending)
            .build()

        // Keep the CPU awake across the async NotificationManager -> SystemUI fullScreenIntent -> Activity handoff.
        acquirePromptHandoffWakeLock(context)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_PROMPT_ID, notif)

        // When locked or screen-off, fullScreenIntent launches UnlockPromptActivity directly;
        // when unlocked, only auto-launch the overlay if the user enabled instant unlocked popups
        // and granted Display over other apps (Android 15 BAL exemption).
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (pm.isInteractive && !km.isKeyguardLocked &&
            store.isInstantPopupUnlockedEnabled() && Settings.canDrawOverlays(context)
        ) {
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
            }
        }

        val timing = buildString {
            if (wakeStartElapsedMs > 0L) {
                val totalMs = SystemClock.elapsedRealtime() - wakeStartElapsedMs
                append(" [wake->prompt=${totalMs}ms")
                if (session.netElapsedMs >= 0L) append(", net=${session.netElapsedMs}ms")
                if (session.decryptElapsedMs >= 0L) append(", dec=${session.decryptElapsedMs}ms")
                append("]")
            }
        }
        EventLogStore.log(
            "UNLOCK",
            "Prompting for $pcName (${session.user} / ${session.program}) via ${session.transportName}$timing"
        )
    }
}
