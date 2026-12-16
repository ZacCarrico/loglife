package com.loglife.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.WorkManager
import com.loglife.app.R
import com.loglife.app.data.PreferencesManager
import com.loglife.app.data.RecordingStore
import com.loglife.app.databinding.ActivityMainBinding
import com.loglife.app.service.RecordingService
import com.loglife.app.util.GoogleAuthManager
import com.loglife.app.util.GoogleDocsManager
import com.loglife.app.util.NetworkUtils
import com.loglife.app.work.UploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Simplified MVP MainActivity
 * Features: Text box + Log button + Google Docs integration
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefsManager: PreferencesManager
    private lateinit var authManager: GoogleAuthManager
    private lateinit var docsManager: GoogleDocsManager
    private lateinit var recordingStore: RecordingStore

    private val recordPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        // Notifications are optional: without them the Stop button only lives in the app.
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            RecordingService.start(this)
        } else {
            Toast.makeText(this, R.string.mic_permission_needed, Toast.LENGTH_LONG).show()
        }
    }

    private val signInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val account = authManager.handleSignInResult(result.data)
        if (account != null) {
            prefsManager.googleAccountEmail = account.email
            UploadScheduler.enqueueAllPending(this)
            updateUI()
            Toast.makeText(this, "Signed in as ${account.email}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Sign-in failed", Toast.LENGTH_SHORT).show()
        }
    }

    private val docPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val docId = result.data?.getStringExtra(DrivePickerActivity.EXTRA_DOC_ID)
            val docName = result.data?.getStringExtra(DrivePickerActivity.EXTRA_DOC_NAME)

            if (docId != null && docName != null) {
                prefsManager.selectedDocId = docId
                prefsManager.selectedDocName = docName
                Toast.makeText(this, "Document changed to: $docName", Toast.LENGTH_SHORT).show()
            }

            updateUI()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsManager = PreferencesManager(this)
        authManager = GoogleAuthManager.getInstance(this)
        docsManager = GoogleDocsManager.getInstance(this)
        recordingStore = RecordingStore.getInstance(this)

        setupUI()
        updateUI()
        observeRecording()
    }

    override fun onResume() {
        super.onResume()
        recordingStore.recoverInterrupted(RecordingService.activeRecordingId)
        // Retries anything that failed earlier, e.g. while signed out.
        UploadScheduler.enqueueAllPending(this)
        refreshUploadStatus()
    }

    private fun setupUI() {
        // Log entry EditText - ensure keyboard appears on tap
        binding.editTextLog.setOnClickListener {
            it.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT)
        }

        // Enable scrolling inside EditText (nested scrolling fix)
        binding.editTextLog.setOnTouchListener { v, event ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            when (event.action and android.view.MotionEvent.ACTION_MASK) {
                android.view.MotionEvent.ACTION_UP -> {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        // Log button
        binding.buttonLog.setOnClickListener {
            handleLogClick()
        }

        // Record / Stop button
        binding.buttonRecord.setOnClickListener {
            if (RecordingService.state.value is RecordingService.State.Recording) {
                RecordingService.stop(this)
            } else {
                startRecordingWithPermission()
            }
        }

        // Sign in button
        binding.buttonSignIn.setOnClickListener {
            signInLauncher.launch(authManager.signInIntent)
        }

        // Pick document button
        binding.buttonPickDoc.setOnClickListener {
            val intent = Intent(this, DrivePickerActivity::class.java)
            docPickerLauncher.launch(intent)
        }

        // Settings button
        binding.buttonSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun updateUI() {
        val isSignedIn = authManager.isSignedIn
        val hasDoc = prefsManager.selectedDocId != null

        // Show/hide sign-in button
        binding.buttonSignIn.visibility = if (isSignedIn) View.GONE else View.VISIBLE
        binding.layoutMain.visibility = if (isSignedIn) View.VISIBLE else View.GONE

        // Update document info
        if (hasDoc) {
            binding.textDocName.text = prefsManager.selectedDocName ?: "Selected document"
            binding.buttonLog.isEnabled = true
        } else {
            binding.textDocName.text = "No document selected"
            binding.buttonLog.isEnabled = false
        }

        // Update account info
        if (isSignedIn) {
            binding.textAccountInfo.text = "Signed in as ${prefsManager.googleAccountEmail}"
        }
    }

    private fun startRecordingWithPermission() {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            RecordingService.start(this)
        } else {
            recordPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun observeRecording() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecordingService.state.collect { renderRecordingState(it) }
            }
        }
        WorkManager.getInstance(this)
            .getWorkInfosByTagLiveData(UploadScheduler.TAG)
            .observe(this) { refreshUploadStatus() }
    }

    private fun renderRecordingState(state: RecordingService.State) {
        val chronometer = binding.chronometerRecording
        when (state) {
            is RecordingService.State.Recording -> {
                binding.buttonRecord.text = getString(R.string.btn_stop_recording)
                binding.buttonRecord.contentDescription = getString(R.string.btn_stop_recording)
                binding.buttonRecord.setIconResource(R.drawable.ic_stop)
                chronometer.base = state.startedAtElapsedRealtime
                chronometer.visibility = View.VISIBLE
                chronometer.start()
                binding.textRecordingStatus.text = getString(R.string.notification_recording_stop_hint)
            }
            else -> {
                binding.buttonRecord.text = getString(R.string.btn_record)
                binding.buttonRecord.contentDescription = getString(R.string.btn_record)
                binding.buttonRecord.setIconResource(R.drawable.ic_mic)
                chronometer.stop()
                chronometer.visibility = View.GONE
                when (state) {
                    is RecordingService.State.Saved -> {
                        Toast.makeText(
                            this,
                            getString(R.string.recording_saved, formatDuration(state.durationMs)),
                            Toast.LENGTH_SHORT,
                        ).show()
                        RecordingService.acknowledge()
                    }
                    is RecordingService.State.Failed -> {
                        Toast.makeText(this, state.message, Toast.LENGTH_LONG).show()
                        RecordingService.acknowledge()
                    }
                    else -> Unit
                }
                refreshUploadStatus()
            }
        }
    }

    private fun refreshUploadStatus() {
        if (RecordingService.state.value is RecordingService.State.Recording) return
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { recordingStore.all() }
            val pending = all.filter { it.status == RecordingStore.Status.PENDING_UPLOAD }
            val lastError = pending.mapNotNull { it.lastError }.lastOrNull()
            binding.textRecordingStatus.text = when {
                all.none { it.status == RecordingStore.Status.UPLOADED } && pending.isEmpty() ->
                    getString(R.string.record_hint)
                pending.isEmpty() -> getString(R.string.uploads_all_done)
                lastError != null -> getString(R.string.uploads_waiting_error, pending.size, lastError)
                else -> getString(R.string.uploads_waiting, pending.size)
            }
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000
        return String.format(Locale.getDefault(), "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    private fun handleLogClick() {
        val text = binding.editTextLog.text.toString().trim()

        if (text.isEmpty()) {
            Toast.makeText(this, "Please enter some text to log", Toast.LENGTH_SHORT).show()
            return
        }

        if (!NetworkUtils.isNetworkAvailable(this)) {
            Toast.makeText(this, "No internet connection", Toast.LENGTH_LONG).show()
            return
        }

        val documentId = prefsManager.selectedDocId
        if (documentId == null) {
            Toast.makeText(this, "No document selected", Toast.LENGTH_SHORT).show()
            return
        }

        // Show loading state
        binding.buttonLog.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            try {
                // Create timestamped entry
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date())
                val logEntry = "[$timestamp]\n$text\n"

                // Prepend to Google Doc
                val result = docsManager.prependToDocument(documentId, logEntry)

                if (result.isSuccess) {
                    // Clear text box and show success
                    binding.editTextLog.text.clear()
                    Toast.makeText(this@MainActivity, "Logged successfully!", Toast.LENGTH_SHORT).show()
                } else {
                    throw result.exceptionOrNull() ?: Exception("Unknown error")
                }

            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "Error logging: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.buttonLog.isEnabled = true
                binding.progressBar.visibility = View.GONE
            }
        }
    }
}
