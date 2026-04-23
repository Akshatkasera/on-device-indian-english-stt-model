package com.k2fsa.sherpa.onnx

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.concurrent.thread

private const val TAG = "sherpa-onnx"
private const val REQUEST_RECORD_AUDIO_PERMISSION = 200
private const val REQUEST_READ_CONTACTS_PERMISSION = 201
private const val SAMPLE_RATE = 16000
private const val MODEL_DIR = "svarah-whisper-best-int8"

class MainActivity : AppCompatActivity() {
    private lateinit var recordButton: Button
    private lateinit var clearButton: Button
    private lateinit var statusView: TextView
    private lateinit var transcriptView: TextView

    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private var recordingFile: File? = null
    private var recordingOutput: BufferedOutputStream? = null
    private val audioSource = MediaRecorder.AudioSource.MIC
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    private val audioPermissions = arrayOf(Manifest.permission.RECORD_AUDIO)
    private val contactPermissions = arrayOf(Manifest.permission.READ_CONTACTS)
    private lateinit var offlineRecognizer: OfflineRecognizer
    @Volatile
    private var postCorrectionEngine: PostCorrectionEngine? = null
    private val transcriptHistory = mutableListOf<String>()
    @Volatile
    private var importedContactCount: Int = 0

    @Volatile
    private var isRecording: Boolean = false

    @Volatile
    private var modelReady: Boolean = false

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_RECORD_AUDIO_PERMISSION -> {
                val permissionToRecordAccepted =
                    grantResults.isNotEmpty() &&
                        grantResults[0] == PackageManager.PERMISSION_GRANTED
                if (!permissionToRecordAccepted) {
                    Log.e(TAG, "Audio record is disallowed")
                    statusView.text = getString(R.string.status_permission_required)
                    finish()
                    return
                }

                Log.i(TAG, "Audio record is permitted")
            }

            REQUEST_READ_CONTACTS_PERMISSION -> {
                val permissionAccepted =
                    grantResults.isNotEmpty() &&
                        grantResults[0] == PackageManager.PERMISSION_GRANTED
                if (permissionAccepted) {
                    Log.i(TAG, "Contacts permission granted")
                    refreshContactLexiconInBackground()
                } else {
                    Log.i(TAG, "Contacts permission denied")
                    if (modelReady && !isRecording) {
                        statusView.text = getReadyStatusMessage()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.status_text)
        transcriptView = findViewById(R.id.transcript_text)
        recordButton = findViewById(R.id.record_button)
        clearButton = findViewById(R.id.clear_button)

        recordButton.isEnabled = false
        clearButton.isEnabled = false

        recordButton.setOnClickListener { toggleRecording() }
        clearButton.setOnClickListener { clearTranscript() }

        requestAudioPermissionIfNeeded()
        requestContactsPermissionIfNeeded()
        initializeRecognizerInBackground()
    }

    override fun onDestroy() {
        isRecording = false
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        }
        audioRecord?.release()
        audioRecord = null
        closeRecordingOutput()
        if (this::offlineRecognizer.isInitialized) {
            offlineRecognizer.release()
        }
        super.onDestroy()
    }

    private fun initializeRecognizerInBackground() {
        statusView.text = getString(R.string.status_loading_model)

        thread(start = true, name = "recognizer-init") {
            try {
                rebuildPostCorrectionEngine(emptyList())
                offlineRecognizer = OfflineRecognizer(
                    assetManager = assets,
                    config = OfflineRecognizerConfig(
                        featConfig = getFeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = createBestModelConfig(),
                    ),
                )
                modelReady = true

                runOnUiThread {
                    recordButton.isEnabled = true
                    statusView.text = getReadyStatusMessage()
                }

                if (hasContactsPermission()) {
                    refreshContactLexiconInBackground()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize recognizer", e)
                runOnUiThread {
                    statusView.text =
                        getString(R.string.status_init_failed, e.message ?: "unknown error")
                }
            }
        }
    }

    private fun toggleRecording() {
        if (isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        if (!modelReady) {
            statusView.text = getString(R.string.status_model_loading)
            return
        }

        if (!hasRecordPermission()) {
            ActivityCompat.requestPermissions(
                this,
                audioPermissions,
                REQUEST_RECORD_AUDIO_PERMISSION
            )
            statusView.text = getString(R.string.status_permission_required)
            return
        }

        val recorder = createAudioRecord()
        if (recorder == null) {
            statusView.text = getString(R.string.status_mic_error)
            return
        }

        try {
            val pcmFile = File.createTempFile("capture-", ".pcm", cacheDir)
            recordingFile = pcmFile
            recordingOutput = BufferedOutputStream(FileOutputStream(pcmFile))
            audioRecord = recorder
            isRecording = true

            recorder.startRecording()
            recordButton.setText(R.string.stop_recording)
            clearButton.isEnabled = false
            statusView.text = getString(R.string.status_recording)

            recordingThread = thread(start = true, name = "audio-capture") {
                captureAudio()
            }
            Log.i(TAG, "Started recording")
        } catch (e: Exception) {
            recorder.release()
            audioRecord = null
            recordingFile = null
            closeRecordingOutput()
            statusView.text = getString(R.string.status_record_failed, e.message ?: "unknown error")
            Log.e(TAG, "Unable to start recording", e)
        }
    }

    private fun stopRecording() {
        if (!isRecording) {
            return
        }

        isRecording = false
        recordButton.isEnabled = false
        statusView.text = getString(R.string.status_transcribing)

        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        }
        audioRecord?.release()
        audioRecord = null

        thread(start = true, name = "audio-decode") {
            try {
                recordingThread?.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                recordingThread = null
            }

            decodeCapturedAudio()
        }
    }

    private fun captureAudio() {
        val buffer = ShortArray(2048)
        while (isRecording) {
            val ret = audioRecord?.read(buffer, 0, buffer.size)
            if (ret != null && ret > 0) {
                try {
                    writePcmChunk(buffer, ret)
                } catch (e: IOException) {
                    Log.e(TAG, "Failed to write PCM chunk", e)
                    isRecording = false
                    audioRecord?.release()
                    audioRecord = null
                    resetAfterDecode(
                        getString(R.string.status_record_failed, e.message ?: "unknown error")
                    )
                }
            }
        }
        closeRecordingOutput()
    }

    @Throws(IOException::class)
    private fun writePcmChunk(buffer: ShortArray, length: Int) {
        val output = recordingOutput ?: return
        val bytes = ByteArray(length * 2)
        var index = 0
        for (i in 0 until length) {
            val sample = buffer[i].toInt()
            bytes[index++] = (sample and 0xFF).toByte()
            bytes[index++] = ((sample shr 8) and 0xFF).toByte()
        }
        output.write(bytes)
    }

    private fun closeRecordingOutput() {
        try {
            recordingOutput?.flush()
            recordingOutput?.close()
        } catch (_: IOException) {
        } finally {
            recordingOutput = null
        }
    }

    private fun decodeCapturedAudio() {
        val pcmFile = recordingFile
        if (pcmFile == null || !pcmFile.exists()) {
            resetAfterDecode(getString(R.string.status_transcribe_failed, "missing audio capture"))
            return
        }

        try {
            val samples = readPcmAsFloatArray(pcmFile)
            if (samples.isEmpty()) {
                resetAfterDecode(getString(R.string.status_no_speech))
                return
            }

            val rawText = runRecognition(samples).trim()
            val correctionEngine = postCorrectionEngine
            if (correctionEngine == null) {
                resetAfterDecode(getString(R.string.status_init_failed, "post-correction unavailable"))
                return
            }
            val correctionResult = correctionEngine.correct(rawText)

            runOnUiThread {
                if (
                    rawText.isBlank() &&
                    correctionResult.cleanedText.isBlank() &&
                    correctionResult.correctedText.isBlank()
                ) {
                    statusView.text = getString(R.string.status_no_speech)
                } else {
                    appendTranscript(correctionResult, rawText)
                    statusView.text = getReadyStatusMessage()
                }
                recordButton.setText(R.string.start_recording)
                recordButton.isEnabled = modelReady
                updateClearButtonState()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Transcription failed", e)
            resetAfterDecode(
                getString(R.string.status_transcribe_failed, e.message ?: "unknown error")
            )
        } finally {
            recordingFile = null
            pcmFile.delete()
        }
    }

    private fun runRecognition(samples: FloatArray): String {
        val stream = offlineRecognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            offlineRecognizer.decode(stream)
            offlineRecognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    private fun readPcmAsFloatArray(file: File): FloatArray {
        val data = FileInputStream(file).use { it.readBytes() }
        if (data.isEmpty()) {
            return FloatArray(0)
        }

        val sampleCount = data.size / 2
        val samples = FloatArray(sampleCount)
        var byteIndex = 0
        for (i in 0 until sampleCount) {
            val low = data[byteIndex++].toInt() and 0xFF
            val high = data[byteIndex++].toInt()
            val shortValue = ((high shl 8) or low).toShort()
            samples[i] = shortValue / 32768.0f
        }
        return samples
    }

    private fun appendTranscript(correctionResult: PostCorrectionResult, rawText: String) {
        val visibleText = correctionResult.correctedText
            .ifBlank { correctionResult.cleanedText }
            .ifBlank { rawText }
        val entryBuilder = StringBuilder()
        entryBuilder.append(transcriptHistory.size + 1).append(". ").append(visibleText)

        if (correctionResult.appliedCorrections.isNotEmpty()) {
            entryBuilder.append("\n\n")
            entryBuilder.append(getString(R.string.label_corrections))
            correctionResult.appliedCorrections.forEach { correction ->
                entryBuilder.append("\n")
                entryBuilder.append("- ")
                entryBuilder.append(correction.original)
                entryBuilder.append(" -> ")
                entryBuilder.append(correction.corrected)
                entryBuilder.append(" (")
                entryBuilder.append(correction.entityType.label)
                entryBuilder.append(", ")
                entryBuilder.append(String.format(Locale.US, "%.2f", correction.confidence))
                entryBuilder.append(")")
            }
        }

        if (rawText.isNotBlank() && visibleText != rawText) {
            entryBuilder.append("\n\n")
            entryBuilder.append(getString(R.string.label_raw))
            entryBuilder.append("\n")
            entryBuilder.append(rawText)
        }

        transcriptHistory += entryBuilder.toString()
        transcriptView.text = transcriptHistory.joinToString("\n\n")
    }

    private fun clearTranscript() {
        transcriptHistory.clear()
        transcriptView.text = getString(R.string.transcript_placeholder)
        updateClearButtonState()
    }

    private fun updateClearButtonState() {
        clearButton.isEnabled = transcriptHistory.isNotEmpty() && !isRecording
    }

    private fun resetAfterDecode(message: String) {
        runOnUiThread {
            statusView.text = message
            recordButton.setText(R.string.start_recording)
            recordButton.isEnabled = modelReady
            updateClearButtonState()
        }
    }

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun createAudioRecord(): AudioRecord? {
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelConfig, audioFormat)
        if (minBufferSize <= 0) {
            return null
        }

        return AudioRecord(
            audioSource,
            SAMPLE_RATE,
            channelConfig,
            audioFormat,
            minBufferSize * 2,
        ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
    }

    private fun createBestModelConfig(): OfflineModelConfig {
        return OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
                encoder = "$MODEL_DIR/encoder.onnx",
                decoder = "$MODEL_DIR/decoder.onnx",
                language = "en",
                task = "transcribe",
            ),
            tokens = "$MODEL_DIR/tokens.txt",
            modelType = "whisper",
            numThreads = 4,
        )
    }

    private fun requestAudioPermissionIfNeeded() {
        if (hasRecordPermission()) {
            return
        }

        ActivityCompat.requestPermissions(
            this,
            audioPermissions,
            REQUEST_RECORD_AUDIO_PERMISSION
        )
    }

    private fun requestContactsPermissionIfNeeded() {
        if (hasContactsPermission()) {
            return
        }

        ActivityCompat.requestPermissions(
            this,
            contactPermissions,
            REQUEST_READ_CONTACTS_PERMISSION
        )
    }

    private fun refreshContactLexiconInBackground() {
        thread(start = true, name = "contacts-lexicon") {
            try {
                val contactNames = ContactsLexiconLoader.loadDisplayNames(contentResolver)
                importedContactCount = contactNames.size
                rebuildPostCorrectionEngine(contactNames)
                Log.i(TAG, "Loaded $importedContactCount contact names into post-correction lexicon")

                runOnUiThread {
                    if (modelReady && !isRecording) {
                        statusView.text = getReadyStatusMessage()
                    }
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "Contacts permission unavailable during lexicon import", e)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load contact lexicon", e)
            }
        }
    }

    @Synchronized
    private fun rebuildPostCorrectionEngine(contactNames: List<String>) {
        postCorrectionEngine = PostCorrectionEngine(
            assetManager = assets,
            dynamicPersonEntries = contactNames,
        )
    }

    private fun getReadyStatusMessage(): String {
        return if (importedContactCount > 0) {
            getString(R.string.status_ready_with_contacts, importedContactCount)
        } else {
            getString(R.string.status_ready)
        }
    }
}
