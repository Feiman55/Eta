package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import io.github.mangi.eta.agent.voice.audio.SpeechPcmOutput
import io.github.mangi.eta.agent.voice.audio.validateSpeechSettings
import io.github.mangi.eta.agent.voice.tts.SpeechAudioOutput
import io.github.mangi.eta.agent.voice.tts.SpeechText
import io.github.mangi.eta.agent.voice.tts.SystemSpeechPlayback
import io.github.mangi.eta.agent.voice.tts.synthesizeSpeech
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * [Eta-Fork][LocalVision] 读屏专用分块 TTS：按块边界暂停/继续，沿用 Eta 的 TTS 设置，音量随系统铃声音量。
 *
 * 刻意不申请/不监听音频焦点：消息提示音等短通知到来时不会打断朗读、也不会丢掉后续队列。
 * 未配置 TTS（TtsProvider.NONE 或凭据不全）时静默不读，文字已由 [ScreenReadStore] 落库。
 */
internal class ScreenReadPlayback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onFinished: () -> Unit,
) {
    private var chunks: List<String> = emptyList()
    private var chunkIndex = 0
    private var generation = 0L
    private var active = false
    private var paused = false
    private var job: Job? = null
    private var output: SpeechAudioOutput? = null

    val isActive: Boolean get() = active

    fun start(text: String) {
        stop(notify = false)
        val readable = SpeechText.readable(text)
        if (readable.isBlank()) {
            onFinished()
            return
        }
        chunks = ScreenReadText.readableChunks(readable)
        if (chunks.isEmpty()) {
            onFinished()
            return
        }
        chunkIndex = 0
        active = true
        paused = false
        val session = generation
        job = scope.launch(Dispatchers.IO) {
            try {
                val settings = SpeechSettingsRepository.settings()
                if (settings.tts == TtsProvider.NONE) {
                    AndroidAgentLogger.info("LocalVision screen read: TTS not configured, record only")
                    if (session == generation) finish()
                    return@launch
                }
                val (config, secrets) = SpeechSettingsRepository.resolveDeepSeekFallback(
                    settings,
                    SpeechSettingsRepository.credentials(context),
                )
                val cloudAvailable = runCatching { validateSpeechSettings(config, secrets, synthesis = true) }
                    .onFailure {
                        AndroidAgentLogger.info("LocalVision screen read: cloud TTS unavailable, trying system: ${it.message}")
                    }.isSuccess
                while (session == generation && !paused && chunkIndex < chunks.size) {
                    playChunk(config, secrets, chunks[chunkIndex], cloudAvailable) {
                        session == generation && !paused
                    }
                    if (session != generation || paused) break
                    chunkIndex++
                }
                if (session == generation && !paused && chunkIndex >= chunks.size) finish()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AndroidAgentLogger.warn("LocalVision screen read playback failed: ${error.javaClass.simpleName} ${error.message}")
                if (session == generation) finish()
            }
        }
    }

    private suspend fun playChunk(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        chunk: String,
        cloudAvailable: Boolean,
        isActive: () -> Boolean,
    ) {
        if (!cloudAvailable || config.tts == TtsProvider.SYSTEM) {
            val ok = SystemSpeechPlayback.play(
                context = context,
                text = chunk,
                audioUsage = AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
                isActive = isActive,
            )
            if (!ok) {
                AndroidAgentLogger.info("LocalVision screen read: system TTS unavailable, record only")
            }
            return
        }
        val player = SpeechPcmOutput(
            audioUsage = AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            audioStreamType = AudioManager.STREAM_RING,
        )
        output = player
        try {
            var hasAudio = false
            withTimeout(90_000) {
                synthesizeSpeech(config, secrets, chunk) { bytes ->
                    if (bytes.isNotEmpty()) {
                        hasAudio = true
                        player.write(bytes)
                    }
                }
            }
            if (!hasAudio) return
            player.finish()
            withTimeout(180_000) {
                while (!player.drained()) delay(20)
            }
        } finally {
            runCatching { player.close() }
            if (output === player) output = null
        }
    }

    fun pause() {
        if (!active || paused) return
        paused = true
        generation++
        // 被暂停时当前短句已播了一部分，继续应从下一句开始；
        // 只有一块时保留游标，避免「继续」无事发生。
        if (chunkIndex < chunks.size - 1) chunkIndex++
        runCatching { output?.close() }
        output = null
        job?.cancel()
        job = null
    }

    fun resume() {
        if (!active || !paused) return
        paused = false
        val session = generation
        job = scope.launch(Dispatchers.IO) {
            try {
                val settings = SpeechSettingsRepository.settings()
                if (settings.tts == TtsProvider.NONE) {
                    if (session == generation) finish()
                    return@launch
                }
                val (config, secrets) = SpeechSettingsRepository.resolveDeepSeekFallback(
                    settings,
                    SpeechSettingsRepository.credentials(context),
                )
                val cloudAvailable = runCatching { validateSpeechSettings(config, secrets, synthesis = true) }
                    .isSuccess
                while (session == generation && !paused && chunkIndex < chunks.size) {
                    playChunk(config, secrets, chunks[chunkIndex], cloudAvailable) {
                        session == generation && !paused
                    }
                    if (session != generation || paused) break
                    chunkIndex++
                }
                if (session == generation && !paused && chunkIndex >= chunks.size) finish()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AndroidAgentLogger.warn("LocalVision screen read resume failed: ${error.javaClass.simpleName} ${error.message}")
                if (session == generation) finish()
            }
        }
    }

    fun stop(notify: Boolean = true) {
        generation++
        active = false
        paused = false
        chunks = emptyList()
        chunkIndex = 0
        runCatching { output?.close() }
        output = null
        job?.cancel()
        job = null
        if (notify) onFinished()
    }

    private fun finish() {
        active = false
        paused = false
        chunks = emptyList()
        chunkIndex = 0
        output = null
        job = null
        onFinished()
    }
}
