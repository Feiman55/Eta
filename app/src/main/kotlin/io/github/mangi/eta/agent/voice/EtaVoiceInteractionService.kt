package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import io.github.mangi.eta.core.AssistantContextFlags

class EtaVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        activeService = this
        if (Build.VERSION.SDK_INT >= 37) {
            setInvocationEffectEnabled(true)
        }
    }

    override fun onShutdown() {
        if (activeService === this) activeService = null
        super.onShutdown()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        startActivity(
            Intent(this, EtaVoiceAssistActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun showEtaSession(continuousDialogue: Boolean) {
        val args = Bundle().apply {
            putBoolean(EXTRA_CONTINUOUS_DIALOGUE, continuousDialogue)
        }
        showSession(args, AssistantContextFlags.forSdk(Build.VERSION.SDK_INT))
    }

    companion object {
        @Volatile
        private var activeService: EtaVoiceInteractionService? = null

        // [Eta-Fork] 与浮层服务共用同一 extra，供 Session 透传连续对话开关
        const val EXTRA_CONTINUOUS_DIALOGUE = "io.github.mangi.eta.extra.CONTINUOUS_DIALOGUE"

        // [Eta-Fork] 默认 false：桥与长按电源键的无参调用行为不变
        internal fun requestSession(continuousDialogue: Boolean = false): Boolean {
            val service = activeService ?: return false
            service.showEtaSession(continuousDialogue)
            return true
        }
    }
}

class EtaVoiceAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!EtaVoiceInteractionService.requestSession()) {
            EtaAssistantOverlayService.show(this, null)
        }
        finish()
    }
}
