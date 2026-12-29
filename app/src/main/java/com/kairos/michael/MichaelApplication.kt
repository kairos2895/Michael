package com.kairos.michael

import android.app.Application
import com.kairos.michael.data.EncryptedVaultStore
import com.kairos.michael.notifications.LocalNotificationScheduler
import com.kairos.michael.state.MichaelController

class MichaelApplication : Application() {
    lateinit var controller: MichaelController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = MichaelController(applicationContext)
        LocalNotificationScheduler.ensureChannel(this)
        val prefs = EncryptedVaultStore.loadPreferences(this)
        if (prefs.notificationsEnabled) {
            LocalNotificationScheduler.scheduleNext(this, prefs)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            controller.onAppTrimmed()
        }
    }
}
