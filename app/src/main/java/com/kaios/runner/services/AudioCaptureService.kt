package com.kaios.runner.services

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Records PCM audio from the device microphone using Android's [MediaRecorder]
 * and saves the output as a compressed audio file (M4A/AAC on API 26+, 3GP
 * otherwise). Designed to be called from the KaiOS bridge — one session at a
 * time.
 *
 * Typical flow:
 * 1. Web page JS calls [startCapture] → returns recording session info
 * 2. Web page JS calls [stopCapture] → finalises the file, returns metadata
 * 3. The recorded file path is returned so the page can serve it to the user
 *    or upload it.
 */
class AudioCaptureService(private val context: Context) {

    private val TAG = "AudioCaptureService"

    /** Directory where recorded audio files are stored. */
    private var audioDir: File = File(context.cacheDir, "audio_capture").apply { mkdirs() }

    private var mediaRecorder: MediaRecorder? = null
    private var currentOutputFile: File? = null
    private var currentSessionId: String? = null
    private var startTimeMs: Long = 0L
    private val isRecording = AtomicBoolean(false)

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    /** Result holder populated on the background thread when recording finishes. */
    private data class CaptureResult(
        val sessionId: String,
        val filename: String,
        val filePath: String,
        val durationMs: Long,
        val fileSizeBytes: Long,
        val mimeType: String
    )

    fun setAudioDirectory(dir: File) {
        audioDir = dir
        audioDir.mkdirs()
    }

    /**
     * Returns a recorded audio [File] by filename if it exists in the audio directory.
     * Used by the loopback server to serve captured audio files to the web page.
     */
    fun getAudioFile(filename: String): File? {
        val safeName = filename.replace("..", "").replace("/", "").replace("\\", "")
        if (safeName.isBlank()) return null
        val file = File(audioDir, safeName)
        return if (file.isFile && file.canonicalPath.startsWith(audioDir.canonicalPath)) file else null
    }

    /**
     * Starts audio capture. Always returns a result map; check the "success"
     * key to determine whether recording actually started (e.g. it will be
     * false when the mic permission is missing).
     *
     * @param options Optional map of recording parameters:
     *   - maxDurationSec: maximum recording duration in seconds (default 300)
     *   - quality: "low" | "high" (default "high")
     */
    fun startCapture(options: Map<String, Any> = emptyMap()): Map<String, Any> {
        if (isRecording.get()) {
            Log.w(TAG, "Already recording")
            return mapOf(
                "success" to false,
                "sessionId" to (currentSessionId ?: ""),
                "error" to "Already recording"
            )
        }

        try {
            val maxDurationSec = (options["maxDurationSec"] as? Number)?.toInt()?.coerceIn(1, 600) ?: 300
            val quality = (options["quality"] as? String) ?: "high"
            val sampleRate = if (quality == "high") 44100 else 22050
            val bitRate = if (quality == "high") 128000 else 64000

            val sessionId = UUID.randomUUID().toString().take(8)
            val filename = "audio_${sessionId}_${System.currentTimeMillis()}.m4a"
            val outputFile = File(audioDir, filename)
            currentOutputFile = outputFile
            currentSessionId = sessionId

            startBackgroundThread()

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioSamplingRate(sampleRate)
                setAudioEncodingBitRate(bitRate)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(outputFile.absolutePath)
                setMaxDuration(maxDurationSec * 1000)

                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        Log.d(TAG, "Max duration reached, stopping recording")
                        stopCaptureInternal()
                    }
                }

                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaRecorder error: what=$what extra=$extra")
                    isRecording.set(false)
                }

                prepare()
                start()
            }

            mediaRecorder = recorder
            isRecording.set(true)
            startTimeMs = System.currentTimeMillis()

            Log.d(TAG, "Recording started: $filename (quality=$quality, sampleRate=$sampleRate)")
            return mapOf(
                "success" to true,
                "sessionId" to sessionId,
                "filename" to filename,
                "filePath" to outputFile.absolutePath,
                "mimeType" to "audio/mp4",
                "maxDurationSec" to maxDurationSec,
                "quality" to quality
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Microphone permission denied", e)
            return mapOf("success" to false, "error" to "Microphone permission denied")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            return mapOf("success" to false, "error" to "Failed to start recording: ${e.message}")
        }
    }

    /**
     * Stops the current recording session and returns the captured file metadata.
     * Safe to call even if no recording is in progress.
     */
    fun stopCapture(): Map<String, Any> {
        if (!isRecording.get()) {
            return mapOf(
                "success" to false,
                "error" to "No recording in progress"
            )
        }
        return stopCaptureInternal()
    }

    /**
     * Returns the current capture status without stopping.
     */
    fun getStatus(): Map<String, Any> {
        val recording = isRecording.get()
        val elapsed = if (recording) (System.currentTimeMillis() - startTimeMs) else 0L
        return mapOf(
            "recording" to recording,
            "sessionId" to (currentSessionId ?: ""),
            "elapsedMs" to elapsed,
            "outputFile" to (currentOutputFile?.name ?: "")
        )
    }

    private fun stopCaptureInternal(): Map<String, Any> {
        val sessionId = currentSessionId ?: ""
        val outputFile = currentOutputFile
        val durationMs = if (startTimeMs > 0) System.currentTimeMillis() - startTimeMs else 0L

        try {
            val recorder = mediaRecorder
            if (recorder != null) {
                runCatching {
                    recorder.setOnInfoListener(null)
                    recorder.setOnErrorListener(null)
                    recorder.stop()
                }.onFailure { e ->
                    Log.w(TAG, "MediaRecorder.stop() failed (expected if no data)", e)
                }
                recorder.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recorder", e)
        } finally {
            mediaRecorder = null
            isRecording.set(false)
            stopBackgroundThread()
        }

        val fileSize = outputFile?.length() ?: 0L
        val filename = outputFile?.name ?: ""
        val filePath = outputFile?.absolutePath ?: ""

        Log.d(TAG, "Recording stopped: $filename ($durationMs ms, $fileSize bytes)")

        return mapOf(
            "success" to true,
            "sessionId" to sessionId,
            "filename" to filename,
            "filePath" to filePath,
            "durationMs" to durationMs,
            "fileSizeBytes" to fileSize,
            "mimeType" to "audio/mp4"
        )
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("AudioBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null
    }
}
