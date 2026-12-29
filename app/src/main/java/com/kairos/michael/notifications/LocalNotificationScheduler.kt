package com.kairos.michael.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.kairos.michael.MainActivity
import com.kairos.michael.R
import com.kairos.michael.model.AppPreferences
import java.util.Calendar
import kotlin.random.Random

/**
 * Purely local, jittered notification scheduler using Android JobScheduler.
 * Zero FCM, zero network, and zero question/answer text ever enters a notification or Intent.
 */
object LocalNotificationScheduler {
    const val CHANNEL_ID = "michael_reflections"
    private const val JOB_ID = 4201
    const val NOTIF_ID = 4202
    const val EXTRA_DECK_MODE = "deck_mode"
    const val MODE_ONE = 1
    const val MODE_TEN = 10
    const val ACTION_SNOOZE = "com.kairos.michael.ACTION_SNOOZE"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_desc)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(channel)
    }

    fun scheduleNext(context: Context, prefs: AppPreferences, forceSnoozeHours: Long? = null) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!prefs.notificationsEnabled) {
            scheduler.cancel(JOB_ID)
            return
        }

        val minLatencyMs = if (forceSnoozeHours != null) {
            forceSnoozeHours * 60L * 60L * 1000L
        } else {
            computeNextJitteredDelayMs(prefs)
        }
        val windowSpreadMs = 45L * 60L * 1000L

        val job = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, ReflectionJobService::class.java)
        )
            .setMinimumLatency(minLatencyMs)
            .setOverrideDeadline(minLatencyMs + windowSpreadMs)
            .setPersisted(true)
            .build()

        scheduler.schedule(job)
    }

    fun cancelAll(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        scheduler.cancel(JOB_ID)
    }

    fun showReflectionNotification(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)

        val openOne = PendingIntent.getActivity(
            context,
            101,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_DECK_MODE, MODE_ONE)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openTen = PendingIntent.getActivity(
            context,
            102,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_DECK_MODE, MODE_TEN)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val snoozeIntent = PendingIntent.getBroadcast(
            context,
            103,
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = ACTION_SNOOZE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_spark)
            .setContentTitle(context.getString(R.string.notif_title))
            .setContentText(context.getString(R.string.notif_body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(openOne)
            .addAction(0, context.getString(R.string.notif_action_one), openOne)
            .addAction(0, context.getString(R.string.notif_action_ten), openTen)
            .addAction(0, context.getString(R.string.notif_action_snooze), snoozeIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(NOTIF_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked mid-flight; ignore cleanly.
        }
    }

    internal fun computeNextJitteredDelayMs(
        prefs: AppPreferences,
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random.Default
    ): Long {
        val startHour = prefs.windowStartHour.coerceIn(0, 22)
        val endHour = prefs.windowEndHour.coerceAtLeast(startHour + 1).coerceAtMost(23)
        val activeWindowHours = (endHour - startHour).coerceAtLeast(1)
        val avgSpacingMinutes = ((activeWindowHours * 60) / prefs.nudgesPerDay.coerceIn(1, 4))
            .coerceAtLeast(90)
        val jitterMinutes = (avgSpacingMinutes * 0.4).toInt().coerceAtLeast(15)
        val chosenMinutes = avgSpacingMinutes + random.nextInt(-jitterMinutes, jitterMinutes + 1)
        val candidateMs = nowMs + chosenMinutes.coerceAtLeast(60) * 60L * 1000L

        val cal = Calendar.getInstance().apply { timeInMillis = candidateMs }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        if (hour < startHour || hour >= endHour) {
            if (hour >= endHour) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            cal.set(Calendar.HOUR_OF_DAY, startHour)
            cal.set(Calendar.MINUTE, random.nextInt(5, 55))
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
        }
        return (cal.timeInMillis - nowMs).coerceAtLeast(30L * 60L * 1000L)
    }
}
