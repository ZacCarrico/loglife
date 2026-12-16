package com.loglife.app.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Keeps voice recordings on the phone until they are safely in Cloud Storage.
 *
 * Each recording is two files in filesDir/recordings: the audio (<id>.m4a) and
 * a small JSON sidecar (<id>.json) with its metadata and upload status. After a
 * confirmed upload the audio is deleted locally (Cloud Storage keeps it for
 * good) and the sidecar stays with the gs:// path, so phase 2 can find
 * recordings that still need an entry written.
 */
class RecordingStore(context: Context) {

    enum class Status {
        /** Microphone is still writing this file. */
        RECORDING,
        /** Finished; waiting for the upload worker. */
        PENDING_UPLOAD,
        /** In Cloud Storage; local audio removed. */
        UPLOADED,
        /** App was killed mid-recording, so the file may be unreadable. Kept, not uploaded. */
        INTERRUPTED,
    }

    data class Recording(
        val id: String,
        val recordedAt: OffsetDateTime,
        val durationMs: Long,
        val sizeBytes: Long,
        val status: Status,
        val gcsUri: String? = null,
        val lastError: String? = null,
    )

    private val dir = File(context.filesDir, "recordings").apply { mkdirs() }

    fun audioFile(id: String) = File(dir, "$id.m4a")
    private fun metaFile(id: String) = File(dir, "$id.json")

    /** Creates the record for a new recording and returns its id. */
    @Synchronized
    fun begin(recordedAt: OffsetDateTime = OffsetDateTime.now()): Recording {
        val recording = Recording(
            id = UUID.randomUUID().toString(),
            recordedAt = recordedAt,
            durationMs = 0,
            sizeBytes = 0,
            status = Status.RECORDING,
        )
        write(recording)
        return recording
    }

    @Synchronized
    fun finish(id: String, durationMs: Long): Recording? {
        val current = get(id) ?: return null
        val updated = current.copy(
            durationMs = durationMs,
            sizeBytes = audioFile(id).length(),
            status = Status.PENDING_UPLOAD,
        )
        write(updated)
        return updated
    }

    /** Drops a recording that never captured anything (e.g. stopped instantly). */
    @Synchronized
    fun discard(id: String) {
        audioFile(id).delete()
        metaFile(id).delete()
    }

    @Synchronized
    fun markUploaded(id: String, gcsUri: String) {
        val current = get(id) ?: return
        write(current.copy(status = Status.UPLOADED, gcsUri = gcsUri, lastError = null))
        audioFile(id).delete()
    }

    @Synchronized
    fun markError(id: String, message: String) {
        val current = get(id) ?: return
        write(current.copy(lastError = message))
    }

    /**
     * Anything still marked RECORDING when no recording is running was cut off
     * by a crash or a force stop. Keep the file but don't upload it.
     */
    @Synchronized
    fun recoverInterrupted(activeId: String?) {
        all().filter { it.status == Status.RECORDING && it.id != activeId }
            .forEach { write(it.copy(status = Status.INTERRUPTED)) }
    }

    @Synchronized
    fun get(id: String): Recording? {
        val file = metaFile(id)
        if (!file.exists()) return null
        return try {
            fromJson(JSONObject(file.readText()))
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun all(): List<Recording> =
        dir.listFiles { f -> f.extension == "json" }
            .orEmpty()
            .mapNotNull { get(it.nameWithoutExtension) }
            .sortedBy { it.recordedAt }

    fun pendingUploads(): List<Recording> = all().filter { it.status == Status.PENDING_UPLOAD }

    private fun write(recording: Recording) {
        // Write then rename so a crash never leaves a half-written sidecar.
        val tmp = File(dir, "${recording.id}.json.tmp")
        tmp.writeText(toJson(recording).toString())
        if (!tmp.renameTo(metaFile(recording.id))) {
            metaFile(recording.id).writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun toJson(r: Recording) = JSONObject().apply {
        put("id", r.id)
        put("recorded_at", r.recordedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        put("duration_ms", r.durationMs)
        put("size_bytes", r.sizeBytes)
        put("status", r.status.name)
        r.gcsUri?.let { put("gcs_uri", it) }
        r.lastError?.let { put("last_error", it) }
    }

    private fun fromJson(json: JSONObject) = Recording(
        id = json.getString("id"),
        recordedAt = OffsetDateTime.parse(json.getString("recorded_at")),
        durationMs = json.optLong("duration_ms"),
        sizeBytes = json.optLong("size_bytes"),
        status = Status.valueOf(json.getString("status")),
        gcsUri = json.optString("gcs_uri").takeIf { it.isNotEmpty() },
        lastError = json.optString("last_error").takeIf { it.isNotEmpty() },
    )

    companion object {
        @Volatile
        private var INSTANCE: RecordingStore? = null

        fun getInstance(context: Context): RecordingStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RecordingStore(context.applicationContext).also { INSTANCE = it }
            }
    }
}
