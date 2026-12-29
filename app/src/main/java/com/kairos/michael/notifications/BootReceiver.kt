package com.kairos.michael.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kairos.michael.data.EncryptedVaultStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = EncryptedVaultStore.loadPreferences(context.applicationContext)
            if (prefs.notificationsEnabled) {
                LocalNotificationScheduler.scheduleNext(context.applicationContext, prefs)
            }
            if (com.kairos.michael.sync.SyncCredentialsStore.hasCredentialsFile(context.applicationContext)) {
                val syncCreds = com.kairos.michael.sync.SyncCredentialsStore.loadCredentials(context.applicationContext)
                if (syncCreds == null || syncCreds.enabled) {
                    com.kairos.michael.sync.SyncJobService.scheduleNextDaily(
                        context.applicationContext,
                        syncCreds?.syncHourUtcOrLocal ?: 21
                    )
                }
            }
        }
    }
}
