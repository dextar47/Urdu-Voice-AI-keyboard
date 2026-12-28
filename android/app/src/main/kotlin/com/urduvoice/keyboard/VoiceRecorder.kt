package com.urduvoice.keyboard

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class VoiceRecorder {
    companion object {
        private const val TAG = "VoiceRecorder"
        const val SAMPLE_RATE = 16_000
        // 1280 samples = 80 ms (exact multiple of TinyASR's 40 ms / 640-sample frame)
        const val CHUNK_SAMPLES = 1280
    }

    private val running = AtomicBoolean(false)
    private var recordThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        onChunk: (pcm: FloatArray, len: Int, rms: Float) -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        if (!running.compareAndSet(false, true)) return false

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            running.set(false)
            onError("AudioRecord unsupported on this device")
            return false
        }
        val bufferBytes = maxOf(minBuf * 2, CHUNK_SAMPLES * 2 * 4)

        val recorder = createRecorder(bufferBytes)
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            running.set(false)
            onError("Could not initialize microphone")
            return false
        }

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            Log.e(TAG, "startRecording failed", t)
            recorder.release()
            running.set(false)
            onError(t.message ?: "Failed to start recording")
            return false
        }

        val thread = Thread({
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val floatBuf = FloatArray(CHUNK_SAMPLES)
            try {
                while (running.get()) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val v = shortBuf[i] / 32768.0f
                            floatBuf[i] = v
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                        onChunk(floatBuf, read, rms)
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord.read error: $read")
                        break
                    }
                }
            } finally {
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Throwable) {
                }
                recorder.release()
            }
        }, "urdu-voice-mic").apply {
            priority = Thread.NORM_PRIORITY + 1
        }
        recordThread = thread
        thread.start()
        return true
    }

    fun stop() {
        running.set(false)
        val t = recordThread
        recordThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(400)
            } catch (_: InterruptedException) {
            }
        }
    }

    val isRecording: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufferBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioSource $src failed: ${t.message}")
            }
        }
        return null
    }
}
