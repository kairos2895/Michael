package com.kairos.michael.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.kairos.michael.data.EncryptedVaultStore

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == LocalNotificationScheduler.ACTION_SNOOZE) {
            NotificationManagerCompat.from(context).cancel(LocalNotificationScheduler.NOTIF_ID)
            val prefs = EncryptedVaultStore.loadPreferences(context.applicationContext)
            LocalNotificationScheduler.scheduleNext(
                context.applicationContext,
                prefs,
                forceSnoozeHours = 4L
            )
        }
    }
}
