package com.kairos.michael.notifications

import android.app.job.JobParameters
import android.app.job.JobService
import com.kairos.michael.data.EncryptedVaultStore

/**
 * Fires a neutral local reflection nudge and schedules the next jittered run.
 * Intentionally never constructs a vault or touches the Master DEK.
 */
class ReflectionJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val prefs = EncryptedVaultStore.loadPreferences(applicationContext)
        if (prefs.notificationsEnabled) {
            LocalNotificationScheduler.showReflectionNotification(applicationContext)
            LocalNotificationScheduler.scheduleNext(applicationContext, prefs)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
