package dev.blowunlock.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.blowunlock.app.data.DeviceStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val cfg = DeviceStore(context.applicationContext).loadConfig()
        if (cfg.serviceEnabled && cfg.vpsUrl.isNotBlank() && cfg.adminSecret.isNotBlank()) {
            val svc = Intent(context, RelayWakeService::class.java).apply {
                action = RelayWakeService.ACTION_START
            }
            ContextCompat.startForegroundService(context, svc)
        }
    }
}
