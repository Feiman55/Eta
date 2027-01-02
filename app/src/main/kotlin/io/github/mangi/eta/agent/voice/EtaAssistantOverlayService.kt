package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.openSpeechSettings
import io.github.mangi.eta.ui.components.SpeechPlaybackErrors
import io.github.mangi.eta.ui.components.LocalSpeechPlayback
import io.github.mangi.eta.ui.components.LocalSpeechPlaybackEnabled
import android.os.PowerManager
import android.Manifest
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentToolProfile
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.conversationHandoffStartMode
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.state.AgentRunEventCoalescer
import io.github.mangi.eta.ui.state.AgentRunMessageProjector
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.UserMessageUi
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import io.github.mangi.eta.agent.voice.ui.EtaSpeechPhase
import io.github.mangi.eta.agent.voice.ui.EtaSpeechState
import io.github.mangi.eta.agent.voice.ui.EtaVoicePanel
import io.github.mangi.eta.agent.voice.ui.EtaVoicePhase
import io.github.mangi.eta.agent.voice.ui.EtaVoiceUiState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.mangi.eta.agent.voice.asr.SpeechInputController
import io.github.mangi.eta.agent.voice.tts.SpeechPlaybackController

/**
 * Eta 数字助理的用户界面窗口。
 *
 * 系统助理会话承接电源键入口并采集上下文；这里固定使用全屏 TYPE_APPLICATION_OVERLAY，
 * 让输入法、动画和厂商助手式浮窗拥有同一个窗口生命周期。
 */
internal class EtaAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancellationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EtaAssistantRuntimeCancel")
    }
    private val runtimeClient = AgentRuntimeClient(this, AndroidAgentLogger)
    private val runMessageProjector = AgentRunMessageProjector()
    private val eventCoalescer = AgentRunEventCoalescer()
    private var deltaFlushJob: Job? = null
    private var speechLevel by mutableFloatStateOf(0f)
    private var speechState by mutableStateOf(EtaSpeechState())
    private var speechSettings by mutableStateOf<SpeechSettings?>(null)
    private var speechHeld = false

    /** [Eta-Fork] 连续对话：仅语音唤醒与快捷开关入口启用，浮层关闭即失效。 */
    private var continuousDialogue = false

    /** [Eta-Fork] 本次唤醒的工具档位：由 :voice 进程经 Intent 传入，主进程静态态读不到。 */
    private var wakeToolProfile: AgentToolProfile = AgentToolProfile.ALL

    /** [Eta-Fork] 连续对话中连续无人说话的轮次，达到上限即停止续听。 */
    private var continuousEmptyRounds = 0
    private val speechForeground by lazy { AssistantSpeechForeground(this) }
    private val playback by lazy {
        SpeechPlaybackController(this, scope, beforePlayback = speechForeground::playback, afterPlayback = speechForeground::stop)
    }
    private val overlayUriHandler = AssistantOverlayUriHandler(
        startActivity = ::startActivity,
        onOpened = ::dismissAndStop,
        onFailed = { throwable ->
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_open_uri_failed") {
                "Eta assistant overlay openUri failed: type=${throwable.javaClass.simpleName}"
            }
            Toast.makeText(this, getString(R.string.chat_sources_open_failed), Toast.LENGTH_SHORT).show()
        },
    )
    private val speechInput by lazy {
        SpeechInputController(
            context = this,
            scope = scope,
            automaticEndpoint = true,
            beforeCapture = speechForeground::recording,
            afterCapture = speechForeground::stop,
            onResult = { text ->
                speechState = EtaSpeechState()
                // [Eta-Fork] 有有效语音输入，重置连续空轮计数
                continuousEmptyRounds = 0
                submitPromptInternal(text, fromSpeech = true)
            },
            // [Eta-Fork] 语音关闭 / 本地读屏命令：在文本精炼/大模型之前本地拦截，不烧 token。
            onLocalCommand = { raw ->
                val screenReadMode = matchesScreenReadCommand(raw)
                if (screenReadMode != null) {
                    AndroidAgentLogger.info("Eta screen read command recognized, mode=$screenReadMode")
                    mainHandler.post {
                        dismissAndStop {
                            io.github.mangi.eta.agent.localvision.ScreenReadController.start(
                                this@EtaAssistantOverlayService,
                                screenReadMode,
                            )
                        }
                    }
                    true
                } else if (matchesCloseCommand(raw)) {
                    AndroidAgentLogger.info("Eta voice close command recognized, dismissing overlay")
                    mainHandler.post { dismissAndStop() }
                    true
                } else {
                    false
                }
            },
        )
    }
    private var conversationKey = newConversationKey()
    private var conversationHistory = emptyList<AgentModelClient.ConversationMessage>()

    private var windowManager: WindowManager? = null
    private var windowView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var detachingWindowView: View? = null
    private val windowDetachCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var backInvokedDispatcher: OnBackInvokedDispatcher? = null
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var runJob: Job? = null
    private var dismissalJob: Job? = null
    private var activeRunId: String? = null
    private var entryGeneration = 0L
    private var presentedEntryGeneration = -1L
    @Volatile
    private var entryShownUptimeMs = 0L
    private var entryInputPending = false
    private var entryEntranceComplete by mutableStateOf(false)
    private var entryContentReady = false
    private var entryScreenContext: EtaAssistantScreenContext? = null
    private var hiddenForForegroundOperation = false
    /**
     * 当前任务的所有权：浮窗持有时可以展示进度，也可以按用户要求取消；
     * 转交 Runtime 之后浮窗只等待最终结果，不再取消任务。
     */
    private var runOwnership = AssistantRunBackgroundPolicy.RunOwnership.RETAINED

    /** 任务已经转交 Runtime：浮窗不再展示进度，也不能再取消它。 */
    private val runHandedToRuntime: Boolean
        get() = runOwnership == AssistantRunBackgroundPolicy.RunOwnership.HANDED_TO_RUNTIME

    private var handoffInProgress by mutableStateOf(false)
    private var handoffExitRequested by mutableStateOf(false)
    private val inputText = TextFieldState()
    private var inputFocusRequestKey by mutableIntStateOf(-1)
    private var uiState by mutableStateOf(EtaVoiceUiState())

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        activeService = this
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        scope.launch(Dispatchers.Main.immediate) {
            SpeechSettingsRepository.settingsFlow().collect { settings ->
                val wasEnabled = speechSettings?.recognitionEnabled == true
                speechSettings = settings
                if (wasEnabled && !settings.recognitionEnabled) {
                    cancelSpeech()
                    if (windowView != null && activeRunId == null) entryInputPending = true
                }
                presentEntryInput()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            speechInput.state.collect { state ->
                speechLevel = state.level
                if (state.preview.isNotBlank() && state.preview != inputText.text.toString()) {
                    inputText.setTextAndPlaceCursorAtEnd(state.preview)
                }
                speechState = EtaSpeechState(
                    phase = state.phase,
                    // 连接、聆听、识别中的阶段播报由语音条目与波形承担，反馈条只保留错误提示，
                    // 避免与语音界面重复叙事。
                    message = state.error,
                    configureAvailable = state.configureAvailable,
                    feedbackIsError = state.error != null,
                    holdToTalk = speechHeld && state.active,
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AssistantSpeechForeground.ACTION_STOP -> { speechInput.cancel(); playback.stop() }
            ACTION_SHOW -> {
                continuousDialogue = intent.getBooleanExtra(EXTRA_CONTINUOUS_DIALOGUE, false)
                // [Eta-Fork] 优先用 Intent extra；系统未透传 showSession args 时回退到 :voice 写的一次性交接文件
                val handoff = io.github.mangi.eta.agent.wake.WakeWordProfileState.takeHandoff(applicationContext)
                val extraProfile = intent.getStringExtra(EXTRA_TOOL_PROFILE)
                wakeToolProfile = extraProfile
                    ?.let { AgentToolProfile.fromWireValue(it) }
                    ?: handoff
                AndroidAgentLogger.info(
                    "WakeWord: overlay profile=${wakeToolProfile.wireValue} " +
                        "extra=$extraProfile handoff=${handoff.wireValue}",
                )
                // [Eta-Fork][临时诊断] 记录浮层最终档位
                io.github.mangi.eta.agent.wake.WakeWordDiagnostics.append(
                    applicationContext,
                    "overlay extra=$extraProfile handoff=${handoff.wireValue} " +
                        "profile=${wakeToolProfile.wireValue}",
                )
                continuousEmptyRounds = 0
                showEntry(intent.getStringExtra(EXTRA_SCREEN_CONTEXT_ID))
            }
            ACTION_HANDOFF_READY -> finishHandoff()
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        wakeToolProfile = AgentToolProfile.ALL
        io.github.mangi.eta.agent.wake.WakeWordProfileState.clearHandoff(applicationContext)
        entryGeneration++
        entryShownUptimeMs = 0L
        entryScreenContext?.let(::releaseEntryScreenContext)
        entryScreenContext = null
        // 服务被销毁不代表任务结束：仍在执行的任务继续由 Runtime 在后台跑完。
        handOverRunToRuntime(keepTracking = false)
        removeWindow()
        scope.cancel()
        cancellationExecutor.shutdown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun showEntry(screenContextId: String?) {
        if (!Settings.canDrawOverlays(this)) {
            EtaAssistantScreenContexts.release(screenContextId)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_permission_missing") {
                "Eta assistant overlay permission is missing"
            }
            stopSelf()
            return
        }
        // 长按电源键的按下/松开或双路派发可能跨越 1s 去重窗后再次到达，
        // 浮窗仍处于刚唤起的初始空闲态时直接合并，避免重建窗口重播入场光效。
        if (isFreshVisibleEntry()) {
            if (entryScreenContext == null && screenContextId != null) {
                entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
            } else if (entryScreenContext?.id != screenContextId) {
                EtaAssistantScreenContexts.release(screenContextId)
            }
            return
        }
        dismissalJob?.cancel()
        dismissalJob = null
        // 新入口接管浮窗：上一轮任务继续在后台执行，浮窗不再跟踪也不再取消它。
        releaseRunToRuntime()
        if (entryScreenContext?.id != screenContextId) {
            entryScreenContext?.let(::releaseEntryScreenContext)
            entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
        }
        removeWindow()
        val generation = ++entryGeneration
        presentedEntryGeneration = -1L
        entryInputPending = true
        entryEntranceComplete = false
        entryContentReady = false
        inputFocusRequestKey = -1
        inputText.clearText()
        conversationKey = newConversationKey()
        conversationHistory = emptyList()
        uiState = EtaVoiceUiState()
        hiddenForForegroundOperation = false
        handoffInProgress = false
        handoffExitRequested = false
        presentEntry(generation)
    }

    private fun presentEntry(generation: Long) {
        if (generation != entryGeneration || presentedEntryGeneration == generation) return
        presentedEntryGeneration = generation
        showWindow()
        if (windowView == null) {
            entryShownUptimeMs = 0L
            stopSelf()
            return
        }
        entryShownUptimeMs = SystemClock.uptimeMillis()
        presentEntryInput()
    }

    private fun isFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
        shouldCoalesceFreshEntry(
            hasWindow = windowView != null,
            isDetaching = detachingWindowView != null,
            isDismissing = dismissalJob != null,
            hiddenForForegroundOperation = hiddenForForegroundOperation,
            handoffInProgress = handoffInProgress,
            handoffExitRequested = handoffExitRequested,
            hasActiveRun = activeRunId != null,
            hasMessages = uiState.messages.isNotEmpty(),
            entryShownUptimeMs = entryShownUptimeMs,
            nowUptimeMs = nowUptimeMs,
        )

    private fun presentEntryInput() {
        if (!entryInputPending || windowView == null || activeRunId != null) return
        val settings = speechSettings ?: return
        val canRecord = settings.recognitionEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // 文字模式先完成唤醒光效和输入栏显现，最后才交接焦点并请求键盘。
        if (!canRecord && (!entryEntranceComplete || !entryContentReady)) return
        entryInputPending = false
        if (canRecord) {
            startSpeech()
        } else {
            if (settings.recognitionEnabled) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            showKeyboard()
        }
    }

    private fun startSpeech(holdToTalk: Boolean = false) {
        if (activeRunId != null || speechSettings?.recognitionEnabled != true) return
        entryInputPending = false
        playback.stop()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                dismissAndStop()
            } catch (_: RuntimeException) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            return
        }
        inputFocusRequestKey = -1
        inputText.clearText()
        updateSoftInput(visible = false)
        windowView?.let { view ->
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
        speechLevel = 0f
        speechHeld = holdToTalk
        speechState = EtaSpeechState(phase = EtaSpeechPhase.STARTING, holdToTalk = holdToTalk)
        speechInput.start(holdToTalk = holdToTalk)
    }

    private fun cancelSpeech() {
        speechInput.cancel()
        speechHeld = false
        speechState = EtaSpeechState()
    }

    private fun switchToKeyboard() {
        speechInput.cancel()
        speechState = EtaSpeechState()
        showKeyboard()
    }

    private fun showWindow() {
        if (windowView != null) return
        val generation = entryGeneration
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = createComposeView {
            val appearance by AppearanceSettingsRepository.settingsFlow()
                .collectAsStateWithLifecycle(initialValue = AppearanceSettings())
            // [Eta-Fork] 语音场景不弹结果卡片，"打开画面"入口随虚拟屏承载的 app 出现。
            val virtualDisplay by VirtualDisplayController.snapshots.collectAsStateWithLifecycle()
            val canOpenVirtualApp = virtualDisplay.active && virtualDisplay.packageName.isNotBlank()
            AgentAppTheme(
                appearance = appearance,
                applyDensityScale = false,
            ) {
                // ColorOS 在 Overlay 窗口切换期间可能短暂使用软件画布；RuntimeShader
                // 无法在该画布绘制，因此浮窗统一使用 Miuix 的圆角回退路径。
                CompositionLocalProvider(
                    LocalSquircleEnabled provides false,
                    LocalSpeechPlayback provides playback,
                    LocalSpeechPlaybackEnabled provides (speechSettings?.let { it.tts != TtsProvider.NONE } == true),
                    LocalUriHandler provides overlayUriHandler,
                ) {
                    SpeechPlaybackErrors(playback)
                    EtaVoicePanel(
                        state = uiState,
                        speech = speechState,
                        // [Eta-Fork] 连续对话：续听开麦时复用首轮语音输入界面
                        continuousDialogue = continuousDialogue,
                        recognitionEnabled = speechSettings?.recognitionEnabled,
                        entranceComplete = entryEntranceComplete,
                        onEntranceFinished = {
                            if (generation == entryGeneration) {
                                entryEntranceComplete = true
                                presentEntryInput()
                            }
                        },
                        onContentReady = {
                            if (generation == entryGeneration) {
                                entryContentReady = true
                                presentEntryInput()
                            }
                        },
                        onInputFocus = {
                            entryInputPending = false
                            if (!speechState.active && speechState.hasFeedback) {
                                speechState = EtaSpeechState()
                            }
                        },
                        speechLevel = { speechLevel },
                        onMicrophone = ::startSpeech,
                        onCancelSpeech = ::cancelSpeech,
                        onFinishSpeech = { speechInput.finish() },
                        onOpenSpeechSettings = {
                            openSpeechSettings(this)
                            dismissAndStop()
                        },
                        onKeyboard = ::switchToKeyboard,
                        input = inputText,
                        inputFocusRequestKey = inputFocusRequestKey,
                        onInputEdited = {
                            if (!speechState.active && speechState.hasFeedback) {
                                speechState = EtaSpeechState()
                            }
                        },
                        onSuggestionClick = ::submitPrompt,
                        onSubmit = ::submitInput,
                        onStop = ::stopCurrentRun,
                        onClose = ::dismissAndStop,
                        canOpenConversation = activeRunId == null &&
                            uiState.messages.any { message ->
                                message is AgentMessageUi && message.content.isNotBlank()
                            },
                        handoffRunning = handoffInProgress,
                        exitRequested = handoffExitRequested,
                        onOpenConversation = ::openConversation,
                        // [Eta-Fork] 虚拟屏 app 移交主屏，替代被跳过的结果卡片"打开画面"按钮
                        canOpenVirtualApp = canOpenVirtualApp,
                        onOpenVirtualApp = ::openVirtualAppOnMainDisplay,
                    )
                }
            }
        }
        // 窗口由 Service 通过 WindowManager 挂载，Activity.setShowWhenLocked 无法作用于该窗口。
        @Suppress("DEPRECATION")
        val showWhenLocked = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                showWhenLocked or
                // [Eta-Fork] 浮层存在期间保持亮屏，避免续听时自动息屏
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            dimAmount = 0f
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "EtaAssistantOverlay"
        }
        runCatching { wm.addView(view, params) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_add_failed") {
                "Eta assistant overlay addView failed: type=${throwable.javaClass.simpleName}"
            }
            return
        }
        windowManager = wm
        windowView = view
        windowParams = params
        registerSystemBackCallback(view)
        view.requestFocus()
    }

    private fun createComposeView(content: @Composable () -> Unit): ComposeView =
        ComposeView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isFocusableInTouchMode = true
            setViewTreeLifecycleOwner(this@EtaAssistantOverlayService)
            setViewTreeSavedStateRegistryOwner(this@EtaAssistantOverlayService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent(content)
        }

    private fun registerSystemBackCallback(view: View) {
        unregisterSystemBackCallback()
        val dispatcher = view.findOnBackInvokedDispatcher()
        if (dispatcher == null) {
            AndroidAgentLogger.warn("Eta assistant overlay back dispatcher unavailable")
            return
        }
        val callback = OnBackInvokedCallback(::dismissAndStop)
        dispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_OVERLAY,
            callback,
        )
        backInvokedDispatcher = dispatcher
        backInvokedCallback = callback
    }

    private fun unregisterSystemBackCallback() {
        val dispatcher = backInvokedDispatcher
        val callback = backInvokedCallback
        backInvokedDispatcher = null
        backInvokedCallback = null
        if (dispatcher != null && callback != null) {
            dispatcher.unregisterOnBackInvokedCallback(callback)
        }
    }

    private fun showKeyboard() {
        entryInputPending = false
        uiState = uiState.copy(phase = EtaVoicePhase.READY)
        updateSoftInput(visible = true)
        inputFocusRequestKey++
    }

    private fun submitInput() {
        val prompt = inputText.text.toString().trim()
        if (prompt.isBlank() || activeRunId != null) return
        submitPrompt(prompt)
    }

    private fun submitPrompt(prompt: String) = submitPromptInternal(prompt, fromSpeech = false)

    private fun submitPromptInternal(prompt: String, fromSpeech: Boolean) {
        val normalized = prompt.trim()
        if (normalized.isBlank() || activeRunId != null) return
        entryInputPending = false
        inputFocusRequestKey = -1
        speechInput.cancel()
        speechState = EtaSpeechState()
        playback.stop()
        val capture = takeEntryScreenContextForTurn()
        val sessionConversationKey = conversationKey
        val priorHistory = conversationHistory
        inputText.clearText()
        activeRunId = UUID.randomUUID().toString()
        val runId = activeRunId ?: return
        uiState = uiState.copy(
            phase = EtaVoicePhase.PROCESSING,
            messages = uiState.messages + UserMessageUi(
                id = "user-$runId",
                content = normalized,
            ),
        )
        updateSoftInput(visible = false)
        runJob = scope.launch {
            val speechConfig = if (fromSpeech) SpeechSettingsRepository.settings() else null
            val screen = consumeEntryScreenContext(capture)
            val runImages = listOfNotNull(screen.image)
            // [Eta-Fork] 语音唤醒档位覆盖本次 RunRequest
            val config = AgentModelClient.loadConfig().copy(
                toolProfile = wakeToolProfile.wireValue,
            )
            AndroidAgentLogger.info(
                "WakeWord: run request profile=${wakeToolProfile.wireValue} fromSpeech=$fromSpeech",
            )
            // [Eta-Fork] 纯聊档位同步落到归档会话：聊天页打开该对话框时显示「纯聊」并沿用，
            // 不触碰「新对话默认档位」与其它会话；快捷开关/电源键入口为全能无需写入
            if (wakeToolProfile == io.github.mangi.eta.agent.model.AgentToolProfile.PURE_CHAT) {
                val conversationId = io.github.mangi.eta.agent.runtime.AgentConversationIdentity
                    .archiveConversationId(
                        io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                        conversationKey,
                    )
                io.github.mangi.eta.agent.model.AgentToolProfileStore
                    .bindNewConversation(conversationId, wakeToolProfile)
            }
            val payload = AgentExternalArchivePayload(
                userText = normalized,
                conversationKey = sessionConversationKey,
                title = normalized.take(40),
            )
            val outcome = runtimeClient.run(
                request = AgentRuntimeWire.RunRequest(
                    runId = runId,
                    prompt = normalized,
                    assistantScreenContext = screen.text,
                    config = config,
                    images = runImages,
                    history = priorHistory,
                    modelSessionId = sessionConversationKey,
                    handoff = AgentRuntimeWire.EntryHandoff(
                        id = "$sessionConversationKey:$runId",
                        source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                        payload = payload.toJson(),
                        dismissEntrySurfaceOnForegroundOperation = true,
                    ),
                ),
                onEvent = { event -> handleRuntimeEvent(runId, event) },
            )
            val result = (outcome as? AgentRuntimeClient.RunOutcome.Completed)?.result
                ?: return@launch
            val shouldStopAfterResult = withContext(Dispatchers.Main.immediate) {
                if (activeRunId != runId) return@withContext false
                flushPendingDelta(runId)
                // 任务转交 Runtime 后浮窗只等最终结果，不再持有取消权。
                val handedToRuntime = runHandedToRuntime
                activeRunId = null
                runJob = null
                runOwnership = AssistantRunBackgroundPolicy.RunOwnership.RETAINED
                if (result.contextSnapshot != null) {
                    conversationHistory = result.contextSnapshot.messages
                } else if (result.ok) {
                    conversationHistory = conversationHistory +
                        AgentModelClient.buildUserHistoryMessage(normalized, runImages) + result.transcript
                }
                if (result.ok) {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.READY,
                        messages = finishRunMessages(runId, result),
                    )
                } else {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.ERROR,
                        messages = finishRunMessages(runId, result),
                    )
                }
                // [Eta-Fork][连续对话] GUI 操作期间收起了浮窗，结果回来后：
                // 连续对话 + 未移交 Runtime 时一律恢复浮窗（成功续听、失败显示错误态可重试），
                // 而不是收尾停服。浮窗身份（conversationKey）与历史都在 Service 实例上，
                // 重建窗口不新建会话。失败不在此处自动开麦，交由 maybeContinueDialogue(false) 跳过。
                val restoreForDialogue = hiddenForForegroundOperation &&
                    continuousDialogue && !handedToRuntime
                if (restoreForDialogue) {
                    hiddenForForegroundOperation = false
                    // 重拉透明桥：为重新开麦时的 microphone 前台服务提供可见 Activity。
                    // singleTask 下若桥仍在只走 onNewIntent、不重置会话。
                    EtaVoiceAssistBridgeActivity.reattach(this@EtaAssistantOverlayService)
                    // 轻量重建原浮窗（220dp / 0.3 半透明面板），不动会话状态与历史消息。
                    if (windowView == null) showWindow()
                }
                // [Eta-Fork] 结果播报不再要求浮窗可见或屏幕点亮：
                // 浮窗已转交 Runtime、或用户已锁屏时同样朗读结果；
                // 播放期间由 AssistantSpeechForeground 把本服务提升为 mediaPlayback 前台服务承载 TTS。
                // GUI 恢复路径下标志已复位，故补播报也能正常触发；真正的 GUI 隐藏（非连续）仍不打断目标应用。
                if (!hiddenForForegroundOperation && result.ok &&
                    speechConfig?.autoSpeak == true && speechConfig.tts != TtsProvider.NONE) {
                    val messageId = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.id ?: runId
                    playback.speak(messageId, result.content, settings = speechConfig)
                    stopAfterSpeakScheduled = true
                }
                if (!hiddenForForegroundOperation) {
                    updateSoftInput(visible = false)
                }
                // [Eta-Fork][连续对话] GUI 隐藏不再作为停服判据；仅移交 Runtime 或非连续对话才收尾。
                handedToRuntime || (!continuousDialogue && hiddenForForegroundOperation)
            }
            runtimeClient.ackResult(runId)
            // [Eta-Fork] 连续对话：任务成功且浮层仍在时，播报结束后自动重新开麦
            if (!shouldStopAfterResult) {
                maybeContinueDialogue(result.ok)
            }
            if (shouldStopAfterResult) {
                withContext(Dispatchers.Main.immediate) {
                    // [Eta-Fork] 正在播报时把收尾推迟到播放状态回到空闲之后，
                    // 否则停服会立刻杀掉 TTS 宿主，浮窗关闭后就听不到结果。
                    if (stopAfterSpeakScheduled) {
                        awaitSpeakThenStop()
                    } else if (activeRunId == null) {
                        removeWindow()
                        stopSelf()
                    }
                }
            }
        }.also { job ->
            if (capture != null) {
                job.invokeOnCompletion { releaseEntryScreenContext(capture) }
            }
        }
    }

    private fun takeEntryScreenContextForTurn(): EtaAssistantScreenContext? {
        val current = entryScreenContext
        entryScreenContext = null
        if (current == null) return null
        if (!shouldAttachEntryScreenContext(
                hasMessages = uiState.messages.isNotEmpty(),
                hasHistory = conversationHistory.isNotEmpty(),
            )
        ) {
            releaseEntryScreenContext(current)
            return null
        }
        return current
    }

    private fun handleRuntimeEvent(runId: String, event: AgentEvent) {
        scope.launch(Dispatchers.Main.immediate) {
            if (activeRunId != runId) return@launch
            if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)) {
                hideForForegroundOperation()
            }
            if (event is AgentEvent.AssistantBlockDelta) {
                if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return@launch
                eventCoalescer.append(runId, event)?.let { ready ->
                    uiState = projectRuntimeEvent(runId, ready, uiState)
                }
                if (deltaFlushJob?.isActive != true) {
                    deltaFlushJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(50)
                        deltaFlushJob = null
                        if (activeRunId == runId) flushPendingDelta(runId)
                    }
                }
            } else {
                flushPendingDelta(runId)
                uiState = projectRuntimeEvent(runId, event, uiState)
            }
        }
    }

    private fun flushPendingDelta(runId: String) {
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        eventCoalescer.flush(runId)?.let { event ->
            uiState = projectRuntimeEvent(runId, event, uiState)
        }
    }

    private fun projectRuntimeEvent(
        runId: String,
        event: AgentEvent,
        state: EtaVoiceUiState,
    ): EtaVoiceUiState {
        var messages = runMessageProjector.applyEvent(runId, event, state.messages)
        var phase = state.phase
        when (event) {
            is AgentEvent.UserSupplementReceived -> {
                if (event.displayInUi) {
                    val id = "user-$runId-supplement-${event.index}"
                    if (messages.none { it.id == id }) {
                        messages = messages + UserMessageUi(id = id, content = event.text)
                    }
                }
            }
            is AgentEvent.RunFailed -> phase = EtaVoicePhase.ERROR
            else -> Unit
        }
        return state.copy(messages = messages, phase = phase)
    }

    private fun finishRunMessages(
        runId: String,
        result: AgentRuntimeWire.RunResult,
    ): List<AgentChatMessageUi> {
        var messages = runMessageProjector.finalizeText(
            runId,
            runMessageProjector.finalizeThinking(runId, uiState.messages),
        )
        if (!result.ok) {
            messages = runMessageProjector.failRunningTools(
                result.error ?: SYNTHETIC_RUNTIME_FAILED,
                messages,
            )
        }
        val notice = when {
            result.ok && result.content.isBlank() -> SystemNoticeCode.EmptyResult
            !result.ok && (
                result.error == LEGACY_STOPPED_ERROR ||
                    result.error == SYNTHETIC_STOPPED ||
                    result.error == "Stopped" ||
                    result.error == getString(R.string.runtime_err_stopped)
                ) -> SystemNoticeCode.Stopped
            !result.ok -> SystemNoticeCode.RuntimeFailed
            else -> null
        }
        messages = AgentRunMessageProjector.applyResult(
            runId, messages, result.content, notice,
            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
        )
        runMessageProjector.clearRun(runId)
        return messages
    }

    private fun stopCurrentRun() {
        val runId = activeRunId
        if (runId != null && AssistantRunBackgroundPolicy.canCancelRuntimeRun(runOwnership)) {
            flushPendingDelta(runId)
            activeRunId = null
            requestRuntimeCancellation(runId)
            runJob?.cancel()
            runJob = null
            uiState = uiState.copy(
                phase = EtaVoicePhase.READY,
                messages = runMessageProjector.failRunningTools(
                    SYNTHETIC_STOPPED,
                    runMessageProjector.finalizeText(
                        runId,
                        runMessageProjector.finalizeThinking(runId, uiState.messages),
                    ),
                ),
            )
            runMessageProjector.clearRun(runId)
            updateSoftInput(visible = true)
            inputFocusRequestKey++
        } else {
            dismissAndStop()
        }
    }

    /**
     * 浮窗退出前台时，把正在执行的任务转交 Runtime。
     *
     * 浮窗只是任务的前台窗口，不是任务的宿主：关闭浮窗、重新唤起入口或服务被销毁
     * 都不应该终止已经在执行的任务。Runtime 侧本来就支持入口断开后继续执行，
     * 因此这里只解除浮窗对任务的取消权，让它在后台跑完并归档结果。
     *
     * @param keepTracking 为 true 时浮窗继续等待最终结果，拿到结果后再退出服务；
     * 为 false 时浮窗完全放手，任务由 Runtime 自己收尾。
     * @return 是否确实有一项正在执行的任务被转交。
     */
    private fun handOverRunToRuntime(keepTracking: Boolean): Boolean {
        playback.stop()
        speechInput.cancel()
        speechState = EtaSpeechState()
        val runId = activeRunId ?: return false
        flushPendingDelta(runId)
        runOwnership = AssistantRunBackgroundPolicy.ownershipOnSurfaceExit(hasActiveRun = true)
        if (!keepTracking) {
            activeRunId = null
            runJob = null
        }
        AndroidAgentLogger.info("Eta assistant run continues in background: runId=$runId")
        return true
    }

    /**
     * 浮窗不再跟踪当前任务：任务继续在 Runtime 后台执行，浮窗可以开始新的入口。
     */
    private fun releaseRunToRuntime() {
        val runId = activeRunId ?: return
        flushPendingDelta(runId)
        activeRunId = null
        runJob = null
        runOwnership = AssistantRunBackgroundPolicy.RunOwnership.RETAINED
        AndroidAgentLogger.info("Eta assistant run handed to runtime: runId=$runId")
    }

    private fun requestRuntimeCancellation(runId: String) {
        runCatching {
            cancellationExecutor.execute { runtimeClient.cancelRun(runId) }
        }
    }

    private fun updateSoftInput(visible: Boolean) {
        val wm = windowManager ?: return
        val view = windowView ?: return
        val params = windowParams ?: return
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            if (visible) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun hideForForegroundOperation(onComplete: ((Boolean) -> Unit)? = null) {
        hiddenForForegroundOperation = true
        EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
        removeWindow(onComplete)
    }

    private fun removeWindow(onComplete: ((Boolean) -> Unit)? = null) {
        entryShownUptimeMs = 0L
        entryInputPending = false
        playback.stop()
        speechInput.cancel()
        speechState = EtaSpeechState()
        unregisterSystemBackCallback()
        detachingWindowView?.let { detachingView ->
            onComplete?.let(windowDetachCallbacks::add)
            if (!detachingView.isAttachedToWindow) {
                finishWindowDetach(success = true)
            }
            return
        }

        val view = windowView
        val wm = windowManager
        if (view == null || wm == null || !view.isAttachedToWindow) {
            windowView = null
            windowParams = null
            windowManager = null
            onComplete?.invoke(true)
            return
        }

        onComplete?.let(windowDetachCallbacks::add)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                finishWindowDetach(success = true)
            }
        }
        detachingWindowView = view
        view.addOnAttachStateChangeListener(attachListener)

        val removed = runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            wm.removeView(view)
            view.disposeComposition()
            true
        }.getOrElse { throwable ->
            view.removeOnAttachStateChangeListener(attachListener)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_remove_failed") {
                "Eta assistant overlay removeView failed: type=${throwable.javaClass.simpleName}"
            }
            false
        }
        if (!removed) {
            finishWindowDetach(success = false)
            return
        }

        windowView = null
        windowParams = null
        windowManager = null
        if (!view.isAttachedToWindow) {
            view.removeOnAttachStateChangeListener(attachListener)
            finishWindowDetach(success = true)
        }
    }

    private fun finishWindowDetach(success: Boolean) {
        detachingWindowView = null
        val callbacks = windowDetachCallbacks.toList()
        windowDetachCallbacks.clear()
        callbacks.forEach { callback -> callback(success) }
    }

    private fun dismissAndStop(afterDismiss: (() -> Unit)? = null) {
        if (dismissalJob?.isActive == true) {
            // [Eta-Fork][LocalVision] 收起流程已在进行时不能丢掉读屏启动回调。
            if (afterDismiss != null) {
                val pendingView = detachingWindowView ?: windowView
                if (pendingView == null || !pendingView.isAttachedToWindow) {
                    mainHandler.post(afterDismiss)
                } else {
                    windowDetachCallbacks.add { afterDismiss() }
                }
            }
            return
        }
        // [Eta-Fork] 浮层关闭即结束连续对话，下次唤醒仍是全新会话
        wakeToolProfile = AgentToolProfile.ALL
        io.github.mangi.eta.agent.wake.WakeWordProfileState.clearHandoff(applicationContext)
        continuousDialogue = false
        continuousEmptyRounds = 0
        entryGeneration++
        entryScreenContext?.let(::releaseEntryScreenContext)
        entryScreenContext = null
        // 关闭浮窗只是收起前台窗口：正在执行的任务继续留在 Runtime 后台跑完。
        val handedOver = handOverRunToRuntime(keepTracking = true)
        handoffExitRequested = true
        dismissalJob = scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            removeWindow { afterDismiss?.invoke() }
            // [Eta-Fork] 通知语音唤醒服务：浮层已关闭，可以恢复监听
            sendBroadcast(
                Intent("io.github.mangi.eta.action.VOICE_OVERLAY_CLOSED")
                    .setPackage(packageName),
            )
            // 任务仍在后台执行时先保留服务，等结果确认后再退出。
            if (!handedOver) stopSelf()
        }
    }

    /** [Eta-Fork] 本次结果已安排“播报结束再收尾”，用于推迟 stopSelf。 */
    private var stopAfterSpeakScheduled = false

    /**
     * [Eta-Fork] 连续对话续听：任务成功后，等播报结束再自动开麦。
     *
     * 只在语音唤醒 / 快捷开关入口启用（由 Intent extra 传入）；
     * 用户不说话时识别器按静音自动结束且不会再次提交任务，循环自然终止。
     */
    private fun maybeContinueDialogue(runSucceeded: Boolean) {
        if (!continuousDialogue || !runSucceeded) return
        scope.launch(Dispatchers.Main.immediate) {
            // 若开启了结果播报，先等播放状态回到空闲，避免开麦录到自己的 TTS
            withTimeoutOrNull(SPEAK_WAIT_MS) {
                playback.state.first { it.messageId == null && !it.loading }
            }
            if (!continuousDialogue) return@launch
            if (windowView == null || activeRunId != null) return@launch
            if (hiddenForForegroundOperation || handoffInProgress) return@launch
            if (continuousEmptyRounds >= MAX_CONTINUOUS_EMPTY_ROUNDS) return@launch
            if (speechSettings?.recognitionEnabled != true) return@launch
            // 每轮续听先计一次“可能空轮”，用户真的说话时会在 onResult 里清零
            continuousEmptyRounds++
            startSpeech()
        }
    }

    /**
     * [Eta-Fork] 等待播报状态回到空闲后销毁浮窗服务。
     *
     * speak() 返回时播放状态已为非空闲，因此这里不会立即通过；
     * withTimeoutOrNull 只作异常兜底，避免播放状态异常时服务常驻。
     */
    private fun awaitSpeakThenStop() {
        stopAfterSpeakScheduled = false
        scope.launch(Dispatchers.Main.immediate) {
            withTimeoutOrNull(SPEAK_SETTLE_TIMEOUT_MS) {
                playback.state.first { it.messageId == null && !it.loading }
            }
            if (activeRunId == null) {
                removeWindow()
                stopSelf()
            }
        }
    }

    private fun openConversation() {
        if (handoffInProgress || activeRunId != null || uiState.messages.isEmpty()) return
        handoffInProgress = true
        AndroidAgentLogger.info("Eta assistant handoff requested")
        updateSoftInput(visible = false)
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_CONVERSATION)
            .putExtra(EXTRA_CONVERSATION_KEY, conversationKey)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        val creatorOptions = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                pendingIntentCreatorBackgroundActivityStartMode = conversationHandoffStartMode()
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            creatorOptions.toBundle(),
        )
        val senderOptions = ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode = conversationHandoffStartMode()
        }
        runCatching { pendingIntent.send(this, 0, null, null, null, null, senderOptions.toBundle()) }
            .onFailure {
                handoffInProgress = false
                AndroidAgentLogger.warn("Eta assistant handoff activity launch failed")
                return
            }
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_TIMEOUT_MS)
            if (handoffInProgress) {
                AndroidAgentLogger.warn("Eta assistant handoff timed out waiting for chat")
                handoffInProgress = false
            }
        }
    }

    /**
     * [Eta-Fork] 把虚拟屏中正在运行的应用移交到物理主屏，替代被跳过的结果卡片"打开画面"按钮。
     * handoffToMainDisplay 内部含同步 root task 迁移与动画等待，必须放到后台线程执行。
     */
    private fun openVirtualAppOnMainDisplay() {
        scope.launch(Dispatchers.Default) {
            val moved = runCatching { VirtualDisplayController.handoffToMainDisplay(this@EtaAssistantOverlayService) }
                .getOrElse {
                    AndroidAgentLogger.warn("Eta voice virtual app handoff failed: ${it.javaClass.simpleName}")
                    false
                }
            if (!moved) {
                AndroidAgentLogger.warn("Eta voice virtual app handoff returned false")
            }
        }
    }

    private fun finishHandoff() {
        if (!handoffInProgress) return
        if (handoffExitRequested) return
        AndroidAgentLogger.info("Eta assistant handoff chat ready")
        handoffExitRequested = true
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            handoffInProgress = false
            removeWindow()
            stopSelf()
        }
    }

    internal companion object {
        /** [Eta-Fork] 语音关闭命令词；归一化后整句精确匹配才生效，避免误伤正常指令。 */
        private val CLOSE_COMMAND_WORDS = listOf("关闭", "退出", "退下", "结束")
        /** 句末语气词。 */
        private val CLOSE_TRAILING_TOKENS = listOf("吧", "嘛", "呀", "啊", "哦", "噢", "呢", "呐", "啦", "了")
        /** 句首填充词：口述前常见的停顿（嗯/呃/啊），识别文本里会粘连在命令词前。 */
        private val CLOSE_LEADING_TOKENS = listOf("嗯", "恩", "呃", "啊", "哎", "唉", "诶", "欸", "额", "哦", "噢", "喂")

        /**
         * 判断一句话是否为语音关闭命令。
         * 归一化：去掉所有非中文/字母/数字字符（标点、空格），再交替剥掉句首填充词与句末语气词，
         * 最后整句必须恰好等于某个命令词——防止「退出群聊」「关闭WiFi」这类正常指令被误判。
         * 例如「恩 呃 啊 关闭」「嗯，退出吧」「结束。」都应命中。
         */
        internal fun matchesCloseCommand(raw: String): Boolean {
            val core = raw.filter { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }
            if (core.isBlank()) return false
            var normalized = core
            var changed = true
            while (changed && normalized.isNotEmpty()) {
                changed = false
                for (token in CLOSE_LEADING_TOKENS) {
                    if (normalized.length > token.length && normalized.startsWith(token)) {
                        normalized = normalized.removePrefix(token)
                        changed = true
                        break
                    }
                }
                if (changed) continue
                for (token in CLOSE_TRAILING_TOKENS) {
                    if (normalized.length > token.length && normalized.endsWith(token)) {
                        normalized = normalized.removeSuffix(token)
                        changed = true
                        break
                    }
                }
            }
            return normalized in CLOSE_COMMAND_WORDS
        }

        /** [Eta-Fork][LocalVision] 本地读屏 / 记录屏幕文字命令词，归一化后整句精确匹配。 */
        private val SCREEN_READ_ALOUD_WORDS = listOf(
            "读屏", "读屏幕", "朗读屏幕", "读一下屏幕", "念一下屏幕",
            "念一下这一页", "读一下这一页", "念这一页", "朗读这一页",
        )
        private val SCREEN_RECORD_WORDS = listOf(
            "记录屏幕文字", "记录文字", "记录屏幕", "记录这一页文字", "把屏幕文字记录下来",
        )

        internal fun matchesScreenReadCommand(raw: String): io.github.mangi.eta.agent.localvision.ScreenReadController.Mode? {
            val core = raw.filter { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }
            if (core.isBlank()) return null
            var normalized = core
            var changed = true
            while (changed && normalized.isNotEmpty()) {
                changed = false
                for (token in CLOSE_LEADING_TOKENS) {
                    if (normalized.length > token.length && normalized.startsWith(token)) {
                        normalized = normalized.removePrefix(token)
                        changed = true
                        break
                    }
                }
                if (changed) continue
                for (token in CLOSE_TRAILING_TOKENS) {
                    if (normalized.length > token.length && normalized.endsWith(token)) {
                        normalized = normalized.removeSuffix(token)
                        changed = true
                        break
                    }
                }
            }
            return when (normalized) {
                in SCREEN_READ_ALOUD_WORDS -> io.github.mangi.eta.agent.localvision.ScreenReadController.Mode.READ_ALOUD
                in SCREEN_RECORD_WORDS -> io.github.mangi.eta.agent.localvision.ScreenReadController.Mode.RECORD_ONLY
                else -> null
            }
        }

        const val ACTION_SHOW = "io.github.mangi.eta.agent.voice.SHOW"
        const val ACTION_OPEN_CONVERSATION = "io.github.mangi.eta.agent.voice.OPEN_CONVERSATION"
        const val EXTRA_CONVERSATION_KEY = "io.github.mangi.eta.agent.voice.extra.CONVERSATION_KEY"
        private const val EXTRA_SCREEN_CONTEXT_ID = "assistant_screen_context_id"

        /** [Eta-Fork] 启用连续对话（仅语音唤醒/快捷开关传入）。 */
        const val EXTRA_CONTINUOUS_DIALOGUE = "io.github.mangi.eta.extra.CONTINUOUS_DIALOGUE"

        /** [Eta-Fork] 本次唤醒的工具档位，由 :voice 进程传给主进程浮层服务。 */
        const val EXTRA_TOOL_PROFILE = "io.github.mangi.eta.extra.TOOL_PROFILE"

        /** [Eta-Fork] 续听前等待播报结束的上限。 */
        private const val SPEAK_WAIT_MS = 60_000L

        /** [Eta-Fork] 连续空轮上限：达到后停止续听。 */
        private const val MAX_CONTINUOUS_EMPTY_ROUNDS = 3
        private const val ACTION_HANDOFF_READY = "io.github.mangi.eta.agent.voice.HANDOFF_READY"
        private const val HANDOFF_TIMEOUT_MS = 5_000L
        private const val HANDOFF_EXIT_DURATION_MS = 220L
        private const val HANDOFF_REQUEST_CODE = 0x455441
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED = "eta_status:stopped"
        private const val SYNTHETIC_RUNTIME_FAILED = "eta_status:runtime_failed"
        private const val FOREGROUND_DISMISS_TIMEOUT_MS = 2_000L
        /** [Eta-Fork] 等待播报结束的兜底上限，防止播放状态异常时浮窗服务常驻。 */
        private const val SPEAK_SETTLE_TIMEOUT_MS = 15 * 60 * 1000L
        internal const val FRESH_ENTRY_COALESCE_WINDOW_MS = 5_000L
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeService: EtaAssistantOverlayService? = null

        fun hasFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
            activeService?.isFreshVisibleEntry(nowUptimeMs) == true

        private fun newConversationKey(): String = "eta_assistant_${UUID.randomUUID()}"

        /** 仅在一次悬浮窗会话的首轮提问附带唤醒时的屏幕上下文，继续对话不再重复发送。 */
        internal fun shouldAttachEntryScreenContext(
            hasMessages: Boolean,
            hasHistory: Boolean,
        ): Boolean = !hasMessages && !hasHistory

        internal suspend fun consumeEntryScreenContext(
            capture: EtaAssistantScreenContext?,
        ): EtaAssistantScreenContext.Snapshot {
            if (capture == null) return EtaAssistantScreenContext.Snapshot()
            return try {
                capture.snapshot()
            } finally {
                releaseEntryScreenContext(capture)
            }
        }

        private fun releaseEntryScreenContext(capture: EtaAssistantScreenContext) {
            EtaAssistantScreenContexts.release(capture.id)
            capture.close()
        }

        internal fun shouldCoalesceFreshEntry(
            hasWindow: Boolean,
            isDetaching: Boolean,
            isDismissing: Boolean,
            hiddenForForegroundOperation: Boolean,
            handoffInProgress: Boolean,
            handoffExitRequested: Boolean,
            hasActiveRun: Boolean,
            hasMessages: Boolean,
            entryShownUptimeMs: Long,
            nowUptimeMs: Long,
            coalesceWindowMs: Long = FRESH_ENTRY_COALESCE_WINDOW_MS,
        ): Boolean {
            if (!hasWindow || isDetaching || isDismissing) return false
            if (hiddenForForegroundOperation || handoffInProgress || handoffExitRequested) return false
            if (hasActiveRun || hasMessages) return false
            if (entryShownUptimeMs <= 0L) return false
            return nowUptimeMs - entryShownUptimeMs in 0L..coalesceWindowMs
        }

        /**
         * Eta 自己拥有入口浮层，直接关闭并等待具体 View detach；不能按包名猜测，
         * 因为入口、Runtime 与结果浮层都属于同一个包。
         */
        fun dismissForForegroundOperation(context: Context): Boolean {
            val service = activeService
            if (service == null) {
                EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideForForegroundOperation()
                return service.windowView == null && service.detachingWindowView == null
            }

            val completed = CountDownLatch(1)
            val dismissed = AtomicBoolean(false)
            mainHandler.post {
                val current = activeService
                if (current == null) {
                    EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                    dismissed.set(true)
                    completed.countDown()
                } else if (current !== service) {
                    completed.countDown()
                } else {
                    current.hideForForegroundOperation { success ->
                        dismissed.set(success)
                        completed.countDown()
                    }
                }
            }
            return try {
                completed.await(FOREGROUND_DISMISS_TIMEOUT_MS, TimeUnit.MILLISECONDS) &&
                    dismissed.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        fun show(
            context: Context,
            screenContextId: String?,
            continuousDialogue: Boolean = false,
            toolProfile: AgentToolProfile? = null,
        ) {
            context.applicationContext.startService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                    .setAction(ACTION_SHOW)
                    .putExtra(EXTRA_SCREEN_CONTEXT_ID, screenContextId)
                    // [Eta-Fork] 仅在语音唤醒/快捷开关时为 true，长按电源键保持原行为
                    .putExtra(EXTRA_CONTINUOUS_DIALOGUE, continuousDialogue)
                    .putExtra(EXTRA_TOOL_PROFILE, toolProfile?.wireValue),
            )
        }

        fun dismiss(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java),
            )
        }

        /**
         * 用户主动关闭入口浮窗。
         *
         * 正在执行的任务不会被终止：它转交 Runtime 在后台继续，浮窗等结果回来再退出。
         */
        fun dismissForUser(context: Context) {
            val service = activeService
            if (service == null) {
                dismiss(context)
                return
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.dismissAndStop()
            } else {
                mainHandler.post { service.dismissAndStop() }
            }
        }

        fun notifyHandoffReady(context: Context) {
            context.applicationContext.startService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                    .setAction(ACTION_HANDOFF_READY),
            )
        }
    }
}

/** 仅允许浮窗内的外部网页链接跳转，并显式附加 `FLAG_ACTIVITY_NEW_TASK` 适配 Service Context。 */
internal fun buildOverlayWebUriIntent(rawUri: String): Intent? {
    val normalized = rawUri.trim()
    if (normalized.isEmpty()) return null
    val uri = runCatching { Uri.parse(normalized) }.getOrNull() ?: return null
    val scheme = uri.scheme.orEmpty()
    if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
        return null
    }
    if (uri.host.isNullOrBlank()) return null
    return Intent(Intent.ACTION_VIEW, uri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal class AssistantOverlayUriHandler(
    private val startActivity: (Intent) -> Unit,
    private val onOpened: () -> Unit,
    private val onFailed: (Throwable) -> Unit = {},
) : UriHandler {
    override fun openUri(uri: String) {
        val intent = buildOverlayWebUriIntent(uri) ?: return
        runCatching { startActivity(intent) }
            .onSuccess { onOpened() }
            .onFailure(onFailed)
    }
}
