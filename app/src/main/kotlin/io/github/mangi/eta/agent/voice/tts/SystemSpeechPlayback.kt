package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * [Eta-Fork] 系统语音播报：走手机自带的文字转语音引擎，不需要任何云端 API Key。
 *
 * 语速、音高、音色沿用系统「文字转语音」设置；引擎缺失或不可用时返回 false，
 * 由调用方决定提示或降级，不会抛异常中断原有流程。
 */
internal object SystemSpeechPlayback {
    private const val INIT_TIMEOUT_MS = 8_000L
    private const val UTTERANCE_TIMEOUT_MS = 60_000L

    suspend fun play(
        context: Context,
        text: String,
        audioUsage: Int = AudioAttributes.USAGE_ASSISTANT,
        contentType: Int = AudioAttributes.CONTENT_TYPE_SPEECH,
        onFirstAudio: () -> Unit = {},
        isActive: () -> Boolean = { true },
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        if (!isActive() || text.isBlank()) return@withContext false
        val init = CompletableDeferred<Int>()
        val tts = try {
            TextToSpeech(context.applicationContext) { status ->
                if (init.isActive) init.complete(status)
            }
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("SystemTTS: init failed: ${t.javaClass.simpleName}")
            return@withContext false
        }
        try {
            val status = runCatching { withTimeout(INIT_TIMEOUT_MS) { init.await() } }
                .getOrDefault(TextToSpeech.ERROR)
            val hasEngine = runCatching { !tts.engines.isNullOrEmpty() }.getOrDefault(false)
            if (status != TextToSpeech.SUCCESS || !hasEngine) {
                AndroidAgentLogger.warn("SystemTTS: unavailable status=$status hasEngine=$hasEngine")
                return@withContext false
            }
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(audioUsage)
                    .setContentType(contentType)
                    .build(),
            )
            val locale = listOf(Locale.getDefault(), Locale.SIMPLIFIED_CHINESE, Locale.US)
                .firstOrNull { candidate ->
                    runCatching { tts.isLanguageAvailable(candidate) >= TextToSpeech.LANG_AVAILABLE }
                        .getOrDefault(false)
                }
            if (locale != null) runCatching { tts.language = locale }

            val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }
                .getOrDefault(3_000)
                .coerceAtLeast(256)
            var active: Pair<String, CompletableDeferred<Unit>>? = null
            var firstStarted = false
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (!firstStarted) {
                        firstStarted = true
                        runCatching { onFirstAudio() }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    val current = active ?: return
                    if (current.first == utteranceId) current.second.complete(Unit)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val current = active ?: return
                    if (current.first == utteranceId) {
                        current.second.completeExceptionally(IllegalStateException("system tts error"))
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    val current = active ?: return
                    if (current.first == utteranceId) {
                        current.second.completeExceptionally(IllegalStateException("system tts error $errorCode"))
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    val current = active ?: return
                    if (current.first == utteranceId) current.second.cancel()
                }
            })

            var start = 0
            while (start < text.length) {
                if (!isActive()) return@withContext false
                val end = (start + maxLen).coerceAtMost(text.length)
                val segment = text.substring(start, end)
                start = end
                val id = "eta-sys-tts-" + UUID.randomUUID().toString()
                val done = CompletableDeferred<Unit>()
                active = id to done
                val enqueue = tts.speak(segment, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                if (enqueue != TextToSpeech.SUCCESS) {
                    AndroidAgentLogger.warn("SystemTTS: speak failed code=$enqueue")
                    return@withContext false
                }
                try {
                    withTimeout(UTTERANCE_TIMEOUT_MS) { done.await() }
                } catch (error: CancellationException) {
                    if (error is TimeoutCancellationException) {
                        AndroidAgentLogger.warn("SystemTTS: utterance timed out")
                        return@withContext false
                    }
                    throw error
                } catch (error: Exception) {
                    AndroidAgentLogger.warn("SystemTTS: utterance failed: ${error.javaClass.simpleName}")
                    return@withContext false
                }
            }
            true
        } finally {
            runCatching { tts.stop() }
            runCatching { tts.shutdown() }
        }
    }
}
