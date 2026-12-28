/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.worker

import android.content.Context
import android.util.Log
import androidx.work.*
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.manager.ScheduleInterval
import app.morphe.manager.domain.update.EcosystemUpdateCoordinator
import app.morphe.manager.domain.update.UpdateStatus
import app.morphe.manager.notification.UpdateNotifications
import app.morphe.manager.util.LOG_TAG
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * WorkManager worker that periodically checks for updates in the background.
 * The repeat interval is controlled by [ScheduleInterval] and stored in
 * [PreferencesManager.updateCheckInterval] (default: [ScheduleInterval.HOURLY]).
 *
 * Checks for:
 * - Morphe Manager app updates
 * - Patch bundle updates
 */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters,
    private val prefs: PreferencesManager,
    private val coordinator: EcosystemUpdateCoordinator,
    private val notificationManager: UpdateNotifications,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val notificationsEnabled = prefs.backgroundUpdateNotifications.get()
        val automaticDownloadsEnabled = prefs.automaticEcosystemUpdates.get()
        if (!notificationsEnabled && !automaticDownloadsEnabled) {
            Log.d(LOG_TAG, "UpdateCheckWorker: update checks and downloads disabled, skipping")
            return Result.success()
        }

        Log.d(LOG_TAG, "UpdateCheckWorker: starting background update check")

        return try {
            val snapshot = coordinator.refresh(downloadAssets = automaticDownloadsEnabled)
            if (notificationsEnabled) {
                if (snapshot.manager.status in NOTIFIABLE) {
                    notificationManager.showManagerUpdateNotification(snapshot.manager.availableVersion)
                }
                if (snapshot.patches.status == UpdateStatus.UPDATE_AVAILABLE) {
                    notificationManager.showBundleUpdateNotification(snapshot.patches.availableVersion)
                }
                if (snapshot.youtube.status == UpdateStatus.UPDATE_AVAILABLE) {
                    notificationManager.showYouTubeUpdateNotification(snapshot.youtube.availableVersion)
                }
                if (snapshot.microg.status in NOTIFIABLE) {
                    notificationManager.showMicroGUpdateNotification(snapshot.microg.availableVersion)
                }
            }
            Log.d(LOG_TAG, "UpdateCheckWorker: background update check completed")
            if (listOf(snapshot.manager, snapshot.patches, snapshot.microg)
                    .any { it.status == UpdateStatus.ERROR }) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(LOG_TAG, "UpdateCheckWorker: failed to check for updates", e)
            // Retry later; avoids spamming logs on persistent failures (e.g. no internet)
            Result.retry()
        }
    }

    companion object {
        /** Unique name used to identify the periodic work in WorkManager */
        const val WORK_NAME = "morphe_update_check"
        const val IMMEDIATE_WORK_NAME = "morphe_update_check_now"

        /** Check the signed channel immediately after cold start or in-process authorization. */
        fun runNow(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresStorageNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<UpdateCheckWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        /**
         * Schedule (or reschedule) the periodic update check with the given [interval].
         *
         * Uses [ExistingPeriodicWorkPolicy.UPDATE] so that changing the interval in Settings takes effect immediately.
         */
        fun schedule(context: Context, interval: ScheduleInterval = ScheduleInterval.HOURLY) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(
                interval.minutes, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInitialDelay(interval.minutes, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )

            Log.d(LOG_TAG, "UpdateCheckWorker: periodic update check scheduled (every ${interval.minutes}m / ${interval.name})")
        }

        /**
         * Cancel the periodic update check when the user turns off background notifications.
         */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_WORK_NAME)
            Log.d("UpdateCheckWorker", "Periodic update check cancelled")
        }

        private val NOTIFIABLE = setOf(
            UpdateStatus.UPDATE_AVAILABLE,
            UpdateStatus.DOWNLOADED,
        )
    }
}
