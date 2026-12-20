package com.tvlink.phone

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object VoiceSearchManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recording = AtomicBoolean(false)
    private var voiceJob: Job? = null

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun start(
        onStateChanged: (active: Boolean, message: String) -> Unit
    ) {
        if (!recording.compareAndSet(false, true)) return

        voiceJob = scope.launch {
            var sessionId: Int? = null
            var audioRecord: AudioRecord? = null
            try {
                withContext(Dispatchers.Main) {
                    onStateChanged(true, "Запуск голосового поиска на ТВ...")
                }
                sessionId = AtvRemoteV2Client.startVoiceSession()
                if (sessionId == null) {
                    withContext(Dispatchers.Main) {
                        onStateChanged(false, "ТВ не ответил на голосовой запрос (проверьте спаривание пульта)")
                    }
                    recording.set(false)
                    return@launch
                }

                val sampleRate = 8000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)

                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )

                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    withContext(Dispatchers.Main) {
                        onStateChanged(false, "Не удалось открыть микрофон")
                    }
                    return@launch
                }

                audioRecord.startRecording()
                withContext(Dispatchers.Main) {
                    onStateChanged(true, "🎙 Говорите... (нажмите ещё раз чтобы остановить)")
                }

                val chunk = ByteArray(10240)
                val maxEnd = System.currentTimeMillis() + 12_000L
                while (recording.get() && isActive && System.currentTimeMillis() < maxEnd) {
                    val read = audioRecord.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        AtvRemoteV2Client.sendVoiceChunk(sessionId, chunk.copyOf(read))
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onStateChanged(false, "Ошибка микрофона: ${e.localizedMessage}")
                }
            } finally {
                recording.set(false)
                try {
                    audioRecord?.stop()
                } catch (_: Exception) {
                }
                try {
                    audioRecord?.release()
                } catch (_: Exception) {
                }
                sessionId?.let { AtvRemoteV2Client.endVoiceSession(it) }
                withContext(Dispatchers.Main) {
                    onStateChanged(false, "")
                }
            }
        }
    }

    fun stop() {
        recording.set(false)
        voiceJob?.cancel()
        voiceJob = null
    }
}
