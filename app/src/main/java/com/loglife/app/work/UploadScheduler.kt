package com.loglife.app.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.loglife.app.data.RecordingStore
import java.util.concurrent.TimeUnit

/** Queues recordings for upload. WorkManager waits for a connection and retries. */
object UploadScheduler {

    const val TAG = "recording-upload"

    fun enqueue(context: Context, recordingId: String) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(workDataOf(UploadWorker.KEY_RECORDING_ID to recordingId))
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        // KEEP: a queued or running upload for this recording is left alone.
        // A failed one is replaced, so reopening the app retries it.
        WorkManager.getInstance(context)
            .enqueueUniqueWork("upload-$recordingId", ExistingWorkPolicy.KEEP, request)
    }

    /** Re-queues every recording still waiting, e.g. after signing in again. */
    fun enqueueAllPending(context: Context) {
        RecordingStore.getInstance(context).pendingUploads().forEach { enqueue(context, it.id) }
    }
}
