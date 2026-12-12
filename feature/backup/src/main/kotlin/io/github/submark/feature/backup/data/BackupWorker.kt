package io.github.submark.feature.backup.data

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.github.submark.core.database.dao.BackupDao
import io.github.submark.feature.backup.R
import io.github.submark.feature.backup.ui.common.toUiText

/**
 * Runs one profile's backup. Periodic executions skip the run when the profile is not due
 * (timing is best-effort); "Back up now" one-shot work forces the run.
 */
@HiltWorker
class BackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val dao: BackupDao,
    private val runner: BackupRunner,
    private val scheduler: BackupScheduler,
    private val notifier: BackupNotifier,
) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        notifier.ensureChannel()
        val notification = NotificationCompat.Builder(applicationContext, BackupNotifier.CHANNEL_ID)
            .setSmallIcon(io.github.submark.core.ui.R.drawable.ic_stat_submark)
            .setContentTitle(applicationContext.getString(R.string.backup_channel_name))
            .setOngoing(true)
            .build()
        return ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        val profileId = inputData.getString(KEY_PROFILE_ID) ?: return Result.failure()
        val profile = dao.getProfile(profileId) ?: return Result.failure()

        // Periodic work is only a wake-up hint; run only when actually due or on a manual "run now".
        val forced = inputData.getBoolean(KEY_FORCE, false)
        if (!forced && !profile.automatic) return Result.success()
        if (!forced && profile.wifiOnly && !inputData.getBoolean(KEY_WIFI, false)) {
            scheduler.enqueuePeriodic(applicationContext, profile)
            return Result.success()
        }
        val outcome = runner.resumeIfInterrupted(profile)
            ?: if (forced || scheduler.isDue(profile)) runner.runBackup(profile) else return Result.success()
        return when (outcome) {
            is BackupRunner.Outcome.Success -> Result.success()
            is BackupRunner.Outcome.Failed -> {
                val willRetry = runAttemptCount < MAX_RETRIES && isTransient(outcome.error)
                if (!willRetry) {
                    notifier.notifyFailure(profile, errorSummary(outcome.error))
                }
                if (willRetry) Result.retry() else Result.success()
            }
            BackupRunner.Outcome.Busy -> Result.retry()
            BackupRunner.Outcome.Canceled -> Result.success()
        }
    }

    private fun errorSummary(error: BackupRunner.BackupFailure): String =
        error.toUiText().asString(applicationContext)

    private fun isTransient(error: BackupRunner.BackupFailure): Boolean = when (error) {
        is BackupRunner.BackupFailure.Dav -> when (error.error) {
            is WebDavError.Io, WebDavError.Canceled -> true
            is WebDavError.Http -> error.error.code >= 500
            else -> false
        }
        is BackupRunner.BackupFailure.Io -> true
        else -> false
    }

    companion object {
        const val KEY_PROFILE_ID = "profile_id"
        const val KEY_WIFI = "wifi_only"
        const val KEY_FORCE = "force"
        private const val MAX_RETRIES = 3
        private const val FOREGROUND_NOTIFICATION_ID = 0x5342_424B
    }
}
