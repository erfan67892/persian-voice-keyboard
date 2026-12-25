package ir.tinyasr.keyboard

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono PCM from the device microphone and emits normalized float samples in [-1, 1]
 * along with RMS energy for the live waveform visualizer.
 */
class AudioRecorder(
    private val sampleRate: Int = 16000,
    private val chunkSamples: Int = 1600 // 100 ms chunks
) {
    private var running: AtomicBoolean? = null
    private var workerThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        onChunk: (samples: FloatArray, count: Int, rms: Float) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        stop()

        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferBytes <= 0) {
            onError("میکروفون از نرخ ۱۶ کیلوهرتز پشتیبانی نمی‌کند")
            return false
        }

        val bufferBytes = maxOf(minBufferBytes, chunkSamples * 2 * 4)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        } catch (e: Exception) {
            onError("خطا در راه‌اندازی میکروفون: ${e.message}")
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onError("دسترسی به میکروفون برقرار نشد")
            return false
        }

        // Each recording owns its flag, so a slow old thread can never be revived by a new start().
        val active = AtomicBoolean(true)
        running = active

        workerThread = Thread({
            try {
                recorder.startRecording()
                val pcmShort = ShortArray(chunkSamples)
                val pcmFloat = FloatArray(chunkSamples)

                while (active.get()) {
                    val read = recorder.read(pcmShort, 0, pcmShort.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = pcmShort[i] / 32768.0f
                            pcmFloat[i] = s
                            sumSq += (s * s).toDouble()
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        onChunk(pcmFloat.copyOf(read), read, rms)
                    } else if (read < 0) {
                        onError("خطای خواندن صدا ($read)")
                        break
                    }
                }
            } catch (e: Exception) {
                if (active.get()) {
                    onError("خطا در ضبط صدا: ${e.message}")
                }
            } finally {
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Exception) {
                }
                recorder.release()
            }
        }, "TinyAsr-AudioRecord").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        return true
    }

    fun stop() {
        running?.set(false)
        running = null
        val t = workerThread
        workerThread = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(600)
            } catch (_: InterruptedException) {
            }
        }
    }
}
