package dev.blowunlock.app

import android.app.Application
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.service.FcmRegistrar

class BlowUnlockApp : Application() {
    override fun onCreate() {
        super.onCreate()
        EventLogStore.init(this)
        FcmRegistrar.ensureInitialized(this)
    }
}
