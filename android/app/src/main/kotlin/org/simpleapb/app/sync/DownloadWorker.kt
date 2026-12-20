// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.simpleapb.app.App
import org.simpleapb.app.data.ApiException
import org.simpleapb.app.data.DownloadEntity

/**
 * Downloads one book's files. Each file is written to a .part file and
 * resumed with a range request after any interruption; it only takes its
 * real name once it's complete and the size the server expects.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("book") ?: return Result.failure()
        val app = App.instance
        val repo = app.repo
        val dao = repo.dao
        if (repo.offline.value) return Result.retry() // offline mode: carries on after a resync
        val book = repo.loadBook(id).getOrNull() ?: dao.book(id)
        if (book == null || book.files.isEmpty()) {
            return if (runAttemptCount < 5) Result.retry() else fail(id, "book details unavailable")
        }
        val total = book.files.sumOf { it.sizeBytes }
        var done = 0L
        dao.putDownload(DownloadEntity(id, "running", 0, total))
        try {
            for (f in book.files) {
                val target = repo.localFile(id, f.index)
                if (target.isFile && target.length() == f.sizeBytes) {
                    done += f.sizeBytes
                    continue
                }
                fetch(repo.api.fileUrl(id, f.index), target, f.sizeBytes) { got ->
                    dao.putDownload(DownloadEntity(id, "running", done + got, total))
                }
                done += f.sizeBytes
            }
            repo.ensureCover(book)
        } catch (e: ApiException) {
            return if (e.status in 500..599 && runAttemptCount < 10) Result.retry() else fail(id, e.message ?: e.code)
        } catch (e: IOException) {
            dao.putDownload(DownloadEntity(id, "queued", done, total, e.message ?: ""))
            return Result.retry()
        }
        dao.putDownload(DownloadEntity(id, "done", total, total))
        return Result.success()
    }

    private suspend fun fail(id: String, why: String): Result {
        App.instance.repo.dao.putDownload(DownloadEntity(id, "failed", 0, 0, why))
        return Result.failure()
    }

    private suspend fun fetch(url: String, target: File, size: Long, progress: suspend (Long) -> Unit) =
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, target.name + ".part")
            var have = if (part.isFile) part.length() else 0L
            if (size > 0 && have > size) {
                part.delete()
                have = 0
            }
            val req = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            App.instance.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw ApiException(resp.code, "http_${resp.code}", "download failed: HTTP ${resp.code}")
                val append = resp.code == 206
                if (!append) have = 0
                java.io.FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(64 * 1024)
                    val input = resp.body.byteStream()
                    var lastReport = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        have += n
                        if (have - lastReport > 512 * 1024) {
                            lastReport = have
                            progress(have)
                        }
                    }
                    out.fd.sync()
                }
            }
            if (size > 0 && part.length() != size) throw IOException("incomplete download (${part.length()} of $size bytes)")
            if (!part.renameTo(target)) throw IOException("could not save ${target.name}")
        }

    companion object {
        private fun name(id: String) = "download-$id"

        fun enqueue(context: Context, id: String, wifiOnly: Boolean) {
            val net = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val req =
                OneTimeWorkRequestBuilder<DownloadWorker>()
                    .setInputData(workDataOf("book" to id))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(net).setRequiresStorageNotLow(true).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name(id), ExistingWorkPolicy.KEEP, req)
        }

        fun cancel(context: Context, id: String) {
            WorkManager.getInstance(context).cancelUniqueWork(name(id))
        }
    }
}
