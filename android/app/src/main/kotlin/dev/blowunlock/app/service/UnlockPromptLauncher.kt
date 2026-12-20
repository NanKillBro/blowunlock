package dev.blowunlock.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.network.ActiveUnlockSession
import dev.blowunlock.app.ui.UnlockPromptActivity
import java.util.concurrent.ConcurrentHashMap

object PendingUnlockRegistry {
    private val sessions = ConcurrentHashMap<String, ActiveUnlockSession>()
    private val activeDevices = ConcurrentHashMap<String, Long>()

    fun tryClaimDevice(deviceId: String): Boolean {
        val now = System.currentTimeMillis()
        var claimed = false
        activeDevices.compute(deviceId) { _, prev ->
            if (prev == null || now - prev > 120_000L) {
                claimed = true
                now
            } else {
                prev
            }
        }
        return claimed
    }

    fun releaseDevice(deviceId: String) {
        activeDevices.remove(deviceId)
    }

    fun put(session: ActiveUnlockSession) {
        sessions[session.sessionId] = session
    }

    fun take(sessionId: String): ActiveUnlockSession? = sessions.remove(sessionId)

    fun peek(sessionId: String): ActiveUnlockSession? = sessions[sessionId]
}

object UnlockPromptLauncher {
    const val CHANNEL_PROMPT = "blowunlock_prompt"
    const val NOTIF_PROMPT_ID = 102

    fun ensurePromptChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROMPT, "Unlock Requests", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    fun present(context: Context, store: DeviceStore, session: ActiveUnlockSession) {
        EventLogStore.init(context)
        val pc = store.findByDeviceId(session.deviceId)
        val pcName = pc?.pcName ?: "PC"
        if (!PendingUnlockRegistry.tryClaimDevice(session.deviceId)) {
            EventLogStore.log("UNLOCK", "Deduplicated concurrent ${session.transportName} request for $pcName")
            try {
                session.close()
            } catch (_: Exception) {
            }
            return
        }

        EventLogStore.log("UNLOCK", "Prompting for $pcName (${session.user} / ${session.program}) via ${session.transportName}")
        PendingUnlockRegistry.put(session)
        ensurePromptChannel(context)

        val intent = Intent(context, UnlockPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(UnlockPromptActivity.EXTRA_SESSION_ID, session.sessionId)
            putExtra(UnlockPromptActivity.EXTRA_PC_NAME, pcName)
            putExtra(UnlockPromptActivity.EXTRA_PC_OS, pc?.pcOS ?: "")
            putExtra(UnlockPromptActivity.EXTRA_TRANSPORT, session.transportName)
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

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_PROMPT_ID, notif)

        try {
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }
}
