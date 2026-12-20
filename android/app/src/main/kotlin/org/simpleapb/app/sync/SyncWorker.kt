// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import org.simpleapb.app.App

/**
 * Sends places and bookmarks to the server. WorkManager keeps it until it
 * succeeds, across restarts and reboots, retrying with backoff. Because the
 * server keeps the newest of everything, running it again is always safe.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = App.instance.repo
        if (!repo.signedIn.value) return Result.success() // waits for the next sign-in
        if (repo.offline.value) return Result.success() // offline mode: waits for the user's resync
        return if (repo.sync().isSuccess) Result.success() else Result.retry()
    }

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        private fun request(delaySec: Long) =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(online)
                .setInitialDelay(delaySec, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

        /** After a change: batches changes made within a few seconds. */
        fun runSoon(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.KEEP, request(5))
        }

        fun runNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, request(0))
        }

        fun schedulePeriodic(context: Context) {
            val req =
                PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES)
                    .setConstraints(online)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("sync-periodic", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
