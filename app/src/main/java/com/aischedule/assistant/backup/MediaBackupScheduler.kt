package com.aischedule.assistant.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit

object MediaBackupScheduler {
    private const val PERIODIC_WORK_NAME = "local-media-backup-periodic"
    private const val IMMEDIATE_WORK_NAME = "local-media-backup-now"
    private val runMutex = Mutex()

    /** Periodic and immediate workers share one in-process upload critical section. */
    internal suspend fun <T> runExclusive(block: suspend () -> T): T {
        runMutex.lock()
        return try {
            block()
        } finally {
            runMutex.unlock()
        }
    }

    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<MediaBackupWorker>(
            15,
            TimeUnit.MINUTES
        )
            .setConstraints(wifiConstraints())
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun enqueueNow(context: Context, force: Boolean) {
        val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
            .setInputData(MediaBackupWorker.inputData(force))
            .setConstraints(wifiConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).apply {
            cancelUniqueWork(PERIODIC_WORK_NAME)
            cancelUniqueWork(IMMEDIATE_WORK_NAME)
        }
    }

    private fun wifiConstraints() = Constraints.Builder()
        // UNMETERED prevents the worker from being started on mobile data. The worker
        // still performs an explicit TRANSPORT_WIFI check before opening a file.
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .build()
}
