package com.loglife.app.util

import com.loglife.app.BuildConfig
import com.loglife.app.data.RecordingStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.format.DateTimeFormatter

/**
 * Talks to the LogLife backend (backend/main.py) and to Cloud Storage.
 *
 * The backend only hands out a signed upload URL; the audio itself goes
 * straight from the phone to the bucket.
 */
class BackendClient(private val baseUrl: String = BuildConfig.BACKEND_URL) {

    /** A non-2xx answer. [code] decides whether a retry can help. */
    class HttpException(val code: Int, message: String) : IOException(message) {
        val isRetryable: Boolean get() = code == 408 || code == 429 || code >= 500
    }

    data class UploadTicket(
        val uploadUrl: String,
        val headers: Map<String, String>,
        val gcsUri: String,
    )

    enum class UploadResult {
        UPLOADED,
        /** The bucket already had this recording (an earlier try succeeded). */
        ALREADY_THERE,
    }

    val isConfigured: Boolean get() = baseUrl.isNotBlank()

    suspend fun requestUploadUrl(idToken: String, recording: RecordingStore.Recording): UploadTicket =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("recording_id", recording.id)
                put("recorded_at", recording.recordedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                put("content_type", CONTENT_TYPE)
                put("duration_ms", recording.durationMs)
                put("size_bytes", recording.sizeBytes)
            }.toString().toByteArray()

            val conn = (URL("${baseUrl.trimEnd('/')}/v1/recordings/upload-url").openConnection() as HttpURLConnection)
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.doOutput = true
                conn.setRequestProperty("Authorization", "Bearer $idToken")
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }

                val code = conn.responseCode
                if (code !in 200..299) {
                    throw HttpException(code, "Backend answered $code: ${conn.errorBody()}")
                }
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val headersJson = json.getJSONObject("headers")
                UploadTicket(
                    uploadUrl = json.getString("upload_url"),
                    headers = headersJson.keys().asSequence().associateWith { headersJson.getString(it) },
                    gcsUri = json.getString("gcs_uri"),
                )
            } finally {
                conn.disconnect()
            }
        }

    suspend fun upload(ticket: UploadTicket, file: File): UploadResult = withContext(Dispatchers.IO) {
        val conn = URL(ticket.uploadUrl).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = UPLOAD_READ_TIMEOUT_MS
            conn.doOutput = true
            // Send exactly the headers the URL was signed with.
            ticket.headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            conn.setFixedLengthStreamingMode(file.length())
            file.inputStream().use { input -> conn.outputStream.use { input.copyTo(it) } }

            when (val code = conn.responseCode) {
                in 200..299 -> UploadResult.UPLOADED
                // x-goog-if-generation-match: 0 failed, so the object exists.
                // Names are unique per recording, so it's ours from an earlier try.
                412 -> UploadResult.ALREADY_THERE
                else -> throw HttpException(code, "Storage answered $code: ${conn.errorBody()}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun HttpURLConnection.errorBody(): String =
        try {
            errorStream?.bufferedReader()?.use { it.readText() }?.take(300).orEmpty()
        } catch (e: IOException) {
            ""
        }

    companion object {
        const val CONTENT_TYPE = "audio/mp4"
        private const val TIMEOUT_MS = 20_000
        private const val UPLOAD_READ_TIMEOUT_MS = 120_000
    }
}
