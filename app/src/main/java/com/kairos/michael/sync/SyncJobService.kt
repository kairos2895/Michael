package com.kairos.michael.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Daily background sync job with NETWORK_TYPE_ANY + exponential backoff retry.
 * Touches ONLY pre-encrypted MCL1 outbox ciphertext and ECDSA-verified encrypted adapters.
 * Tracks concurrent job IDs separately and never sets setOverrideDeadline.
 */
class SyncJobService : JobService() {
    private class TaskSlot(
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var future: Future<*>? = null
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val activeTasks = ConcurrentHashMap<Int, TaskSlot>()

    override fun onStartJob(params: JobParameters?): Boolean {
        if (params == null) return false
        val jobId = params.jobId
        val appCtx = applicationContext
        val slot = TaskSlot()
        activeTasks.put(jobId, slot)?.let { prev ->
            prev.cancelled.set(true)
            prev.future?.cancel(true)
        }
        slot.future = executor.submit {
            try {
                val outcome = try {
                    DriveSyncClient.runFullSync(appCtx)
                } catch (_: Exception) {
                    SyncOutcome.TransientRetry("Unexpected sync error")
                }
                if (slot.cancelled.get() || activeTasks[jobId] !== slot || Thread.currentThread().isInterrupted) {
                    return@submit
                }
                val needsRetry = outcome is SyncOutcome.TransientRetry
                if (!needsRetry && outcome !is SyncOutcome.AuthExpired) {
                    val creds = SyncCredentialsStore.loadCredentials(appCtx)
                    if (creds != null && creds.enabled) {
                        scheduleNextDaily(appCtx, creds.syncHourUtcOrLocal)
                    }
                }
                jobFinished(params, needsRetry)
            } finally {
                activeTasks.remove(jobId, slot)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        if (params != null) {
            activeTasks.remove(params.jobId)?.let { slot ->
                slot.cancelled.set(true)
                slot.future?.cancel(true)
            }
        }
        return true
    }

    override fun onDestroy() {
        activeTasks.values.forEach { slot ->
            slot.cancelled.set(true)
            slot.future?.cancel(true)
        }
        activeTasks.clear()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID_DAILY = 4301
        private const val JOB_ID_NOW = 4302
        private const val BACKOFF_MS = 15L * 60L * 1000L

        fun scheduleNextDaily(context: Context, targetHour: Int) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val now = System.currentTimeMillis()
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, targetHour.coerceIn(0, 23))
                set(Calendar.MINUTE, 10)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now + 5 * 60_000L) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            val delayMs = (cal.timeInMillis - now).coerceAtLeast(15L * 60L * 1000L)
            val job = JobInfo.Builder(JOB_ID_DAILY, ComponentName(context, SyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(delayMs)
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true)
                .build()
            scheduler.schedule(job)
        }

        fun enqueueSyncSoon(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val job = JobInfo.Builder(JOB_ID_NOW, ComponentName(context, SyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(0L)
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            scheduler.schedule(job)
        }

        fun cancelAll(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.cancel(JOB_ID_DAILY)
            scheduler.cancel(JOB_ID_NOW)
        }
    }
}
