package com.loglife.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.loglife.app.R
import com.loglife.app.data.RecordingStore
import com.loglife.app.ui.MainActivity
import com.loglife.app.util.AudioRecorder
import com.loglife.app.work.UploadScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground service that owns the microphone while a voice entry is being
 * recorded, so recording keeps going with the screen off or the phone in a
 * pocket. Android shows a notification with a Stop button the whole time.
 */
class RecordingService : Service() {

    sealed class State {
        object Idle : State()
        data class Recording(val id: String, val startedAtElapsedRealtime: Long) : State()
        data class Saved(val id: String, val durationMs: Long) : State()
        data class Failed(val message: String) : State()
    }

    private lateinit var recorder: AudioRecorder
    private lateinit var store: RecordingStore
    private var currentId: String? = null

    override fun onCreate() {
        super.onCreate()
        recorder = AudioRecorder(this)
        store = RecordingStore.getInstance(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> stopRecording()
            else -> if (!recorder.isRecording) stopSelf()
        }
        // If Android kills the service, don't restart it with no intent:
        // the half-written file is handled by RecordingStore.recoverInterrupted.
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (recorder.isRecording) return
        // Must be called within a few seconds of startForegroundService.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val recording = store.begin()
        try {
            recorder.start(store.audioFile(recording.id), MAX_DURATION_MS) { stopRecording() }
            currentId = recording.id
            _state.value = State.Recording(recording.id, recorder.startedAtElapsedRealtime)
        } catch (e: Exception) {
            store.discard(recording.id)
            _state.value = State.Failed(getString(R.string.error_recording_failed))
            shutdown()
        }
    }

    private fun stopRecording() {
        val id = currentId ?: run { shutdown(); return }
        currentId = null
        val durationMs = recorder.stop()
        if (durationMs == null) {
            store.discard(id)
            _state.value = State.Failed(getString(R.string.recording_too_short))
        } else {
            store.finish(id, durationMs)
            UploadScheduler.enqueue(this, id)
            _state.value = State.Saved(id, durationMs)
        }
        shutdown()
    }

    private fun shutdown() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Service torn down while recording (e.g. app swiped away): save what we have.
        if (currentId != null) stopRecording()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_recording),
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.notification_recording_title))
            .setContentText(getString(R.string.notification_recording_stop_hint))
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.btn_stop_recording), stop)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val ACTION_START = "com.loglife.app.action.START_RECORDING"
        private const val ACTION_STOP = "com.loglife.app.action.STOP_RECORDING"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1001

        /** Long enough for a rambling entry; stops a forgotten recording running all day. */
        private const val MAX_DURATION_MS = 30 * 60 * 1000

        private val _state = MutableStateFlow<State>(State.Idle)
        val state: StateFlow<State> = _state.asStateFlow()

        /** Id of the recording in progress, if any. */
        val activeRecordingId: String?
            get() = (_state.value as? State.Recording)?.id

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RecordingService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_STOP))
        }

        /** Clears a Saved or Failed message once the screen has shown it. */
        fun acknowledge() {
            if (_state.value !is State.Recording) _state.value = State.Idle
        }
    }
}
