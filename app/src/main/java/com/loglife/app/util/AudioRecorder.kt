package com.loglife.app.util

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File

/**
 * Records the microphone to an .m4a file (AAC in an MP4 container).
 *
 * Mono, 44.1 kHz, 64 kbps: clear speech at roughly half a megabyte a minute,
 * a format Gemini reads directly in phase 2.
 */
class AudioRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var startedAt = 0L
    private var output: File? = null

    val isRecording: Boolean get() = recorder != null

    /** Elapsed-realtime clock value when recording started, for a Chronometer. */
    val startedAtElapsedRealtime: Long get() = startedAt

    /**
     * Starts recording into [output].
     * [onMaxDuration] runs if the recording hits [maxDurationMs] and MediaRecorder stops itself.
     */
    fun start(output: File, maxDurationMs: Int, onMaxDuration: () -> Unit) {
        check(recorder == null) { "Already recording" }
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioChannels(1)
            mr.setAudioSamplingRate(44_100)
            mr.setAudioEncodingBitRate(64_000)
            mr.setMaxDuration(maxDurationMs)
            mr.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onMaxDuration()
            }
            mr.setOutputFile(output.absolutePath)
            mr.prepare()
            mr.start()
        } catch (e: Exception) {
            mr.release()
            throw e
        }
        recorder = mr
        this.output = output
        startedAt = SystemClock.elapsedRealtime()
    }

    /**
     * Stops and finalizes the file. Returns the duration in milliseconds, or
     * null if nothing usable was recorded (MediaRecorder throws when stopped
     * right after starting).
     */
    fun stop(): Long? {
        val mr = recorder ?: return null
        recorder = null
        val duration = SystemClock.elapsedRealtime() - startedAt
        return try {
            mr.stop()
            duration
        } catch (e: RuntimeException) {
            // stop() throws if almost nothing was captured. It can also throw
            // after MediaRecorder already stopped itself at the max duration;
            // the file is complete then, so keep it.
            val file = output
            if (duration >= 1_000 && file != null && file.length() > 0) duration else null
        } finally {
            output = null
            mr.release()
        }
    }
}
