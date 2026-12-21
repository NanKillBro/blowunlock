package dev.blowunlock.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        EventLogStore.init(context.applicationContext)
        val cfg = DeviceStore(context.applicationContext).loadConfig()
        val needsWs = cfg.serviceEnabled && cfg.vpsUrl.isNotBlank() && cfg.adminSecret.isNotBlank()
        val needsBt = cfg.btFallbackEnabled
        if (needsWs || needsBt) {
            EventLogStore.log("SYS", "Boot completed -> starting service (ws=$needsWs, bt=$needsBt)")
            val svc = Intent(context, RelayWakeService::class.java).apply {
                action = RelayWakeService.ACTION_SYNC
            }
            try {
                ContextCompat.startForegroundService(context, svc)
            } catch (e: Exception) {
                EventLogStore.log("SYS", "Boot service start failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}
