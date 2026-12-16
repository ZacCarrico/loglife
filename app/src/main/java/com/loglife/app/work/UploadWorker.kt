package com.loglife.app.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.loglife.app.data.RecordingStore
import com.loglife.app.util.BackendClient
import com.loglife.app.util.GoogleAuthManager
import org.json.JSONException
import java.io.IOException

/**
 * Uploads one recording: asks the backend for a signed URL, PUTs the audio to
 * Cloud Storage, then marks it uploaded and frees the space on the phone.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_RECORDING_ID) ?: return Result.failure()
        val store = RecordingStore.getInstance(applicationContext)
        val recording = store.get(id) ?: return Result.success() // deleted meanwhile
        if (recording.status != RecordingStore.Status.PENDING_UPLOAD) return Result.success()

        val audio = store.audioFile(id)
        if (!audio.exists()) {
            store.markError(id, "Audio file is missing on the phone")
            return Result.failure()
        }

        val backend = BackendClient()
        if (!backend.isConfigured) {
            store.markError(id, "Backend URL isn't set in this build")
            return Result.failure()
        }

        val idToken = try {
            GoogleAuthManager.getInstance(applicationContext).freshIdToken()
        } catch (e: ApiException) {
            return if (e.statusCode == CommonStatusCodes.SIGN_IN_REQUIRED) {
                store.markError(id, "Sign in again to upload")
                Result.failure()
            } else {
                Result.retry()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't get an ID token", e)
            return Result.retry()
        }

        return try {
            val ticket = backend.requestUploadUrl(idToken, recording)
            backend.upload(ticket, audio)
            store.markUploaded(id, ticket.gcsUri)
            Result.success()
        } catch (e: BackendClient.HttpException) {
            Log.w(TAG, "Upload of $id failed", e)
            store.markError(id, e.message ?: "Upload failed")
            if (e.isRetryable) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Log.w(TAG, "Network error uploading $id", e)
            Result.retry()
        } catch (e: JSONException) {
            Log.w(TAG, "Backend sent an answer the app can't read", e)
            store.markError(id, "Backend sent an unexpected answer")
            Result.failure()
        }
    }

    companion object {
        const val KEY_RECORDING_ID = "recording_id"
        private const val TAG = "UploadWorker"
    }
}
