package io.github.mangi.eta.agent.macro

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class MacroStepType {
    TAP,
    SWIPE,
}

/** 坐标一律为主屏 0~1 归一化比例，不含任何显示ID或像素绝对值。 */
internal data class MacroStep(
    val type: MacroStepType,
    val x: Float,
    val y: Float,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val durationMs: Long = 0L,
    /** 距上一步结束的真实停顿毫秒，用于回放还原操作节奏；第一步为 0。 */
    val waitBeforeMs: Long = 0L,
)

internal data class Macro(
    val id: String,
    val name: String,
    val repeat: Int = 1,
    /** 步骤间隔下限毫秒；0 表示完全按录制停顿回放。 */
    val intervalMs: Long = 0L,
    val steps: List<MacroStep> = emptyList(),
    /** 开始采集到第一次按下的等待毫秒。 */
    val leadWaitMs: Long = 0L,
    /** 最后一次抬手到停止录制的等待毫秒。 */
    val tailWaitMs: Long = 0L,
)

internal data class MacroDraft(
    val steps: List<MacroStep> = emptyList(),
    val leadWaitMs: Long = 0L,
    val tailWaitMs: Long = 0L,
)

internal enum class MacroTargetKind {
    MAIN,
    VIRTUAL,
}

/**
 * 自定义宏的本地持久化与同进程状态。
 *
 * 录制、保存、主屏回放均不依赖 Root 或 Shizuku；仅虚拟屏回放需要已建成的虚拟屏。
 */
internal object MacroStore {
    private const val FILE = "eta_custom_macros"
    private const val KEY_MACROS = "macros"
    private const val KEY_REPLAY_FAB = "replay_fab_macro"
    const val MAX_MACROS = 30
    const val MAX_STEPS = 60

    private val mutableMacros = MutableStateFlow<List<Macro>>(emptyList())
    val macros: StateFlow<List<Macro>> = mutableMacros.asStateFlow()

    private val mutableDraft = MutableStateFlow(MacroDraft())
    val draft: StateFlow<MacroDraft> = mutableDraft.asStateFlow()

    private val mutableRecording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = mutableRecording.asStateFlow()

    private val mutableRecordedSteps = MutableStateFlow(0)
    val recordedSteps: StateFlow<Int> = mutableRecordedSteps.asStateFlow()

    private val mutableRecordFabShown = MutableStateFlow(false)
    val recordFabShown: StateFlow<Boolean> = mutableRecordFabShown.asStateFlow()

    private val mutableReplayFabMacroId = MutableStateFlow<String?>(null)
    val replayFabMacroId: StateFlow<String?> = mutableReplayFabMacroId.asStateFlow()

    private var loaded = false

    fun load(context: Context) {
        synchronized(this) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            mutableMacros.value = runCatching {
                parseMacros(prefs.getString(KEY_MACROS, "[]").orEmpty())
            }.onFailure { error ->
                AndroidAgentLogger.warn("MACRO_STORE_LOAD_FAILED type=${error.javaClass.simpleName}")
            }.getOrDefault(emptyList())
            val replayId = prefs.getString(KEY_REPLAY_FAB, null)
            mutableReplayFabMacroId.value = if (mutableMacros.value.any { it.id == replayId }) replayId else null
            loaded = true
            AndroidAgentLogger.info("MACRO_STORE_LOAD count=${mutableMacros.value.size} replayFab=${mutableReplayFabMacroId.value}")
        }
    }

    fun setRecording(value: Boolean) {
        mutableRecording.value = value
    }

    fun setRecordedSteps(value: Int) {
        mutableRecordedSteps.value = value.coerceAtLeast(0)
    }

    fun setRecordFabShown(value: Boolean) {
        mutableRecordFabShown.value = value
    }

    fun publishDraft(draft: MacroDraft) {
        mutableDraft.value = draft
        AndroidAgentLogger.info(
            "MACRO_STORE_DRAFT steps=${draft.steps.size} " +
                "leadWaitMs=${draft.leadWaitMs} tailWaitMs=${draft.tailWaitMs}",
        )
    }

    fun consumeDraft(): MacroDraft {
        val value = mutableDraft.value
        if (value.steps.isNotEmpty()) mutableDraft.value = MacroDraft()
        return value
    }

    fun save(context: Context, macro: Macro): Boolean {
        val current = mutableMacros.value
        val normalized = macro.copy(
            id = macro.id.ifBlank { UUID.randomUUID().toString() },
            name = macro.name.trim().take(40).ifBlank { "Macro" },
            repeat = macro.repeat.coerceIn(1, 50),
            intervalMs = macro.intervalMs.coerceIn(0L, 2_000L),
            steps = macro.steps.take(MAX_STEPS),
        )
        val next = if (current.any { it.id == normalized.id }) {
            current.map { if (it.id == normalized.id) normalized else it }
        } else {
            if (current.size >= MAX_MACROS) {
                AndroidAgentLogger.warn("MACRO_STORE_SAVE_REJECTED reason=LIMIT count=${current.size}")
                return false
            }
            current + normalized
        }
        if (normalized.steps.isEmpty()) {
            AndroidAgentLogger.warn("MACRO_STORE_SAVE_REJECTED reason=EMPTY_STEPS id=${normalized.id}")
            return false
        }
        persist(context, next)
        AndroidAgentLogger.info(
            "MACRO_STORE_SAVE id=${normalized.id} steps=${normalized.steps.size} " +
                "repeat=${normalized.repeat} intervalMs=${normalized.intervalMs} count=${next.size}",
        )
        return true
    }

    fun delete(context: Context, id: String) {
        val next = mutableMacros.value.filterNot { it.id == id }
        persist(context, next)
        if (mutableReplayFabMacroId.value == id) setReplayFabMacro(context, null)
        AndroidAgentLogger.info("MACRO_STORE_DELETE id=$id count=${next.size}")
    }

    fun setReplayFabMacro(context: Context, id: String?) {
        val valid = if (id != null && mutableMacros.value.any { it.id == id }) id else null
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_REPLAY_FAB, valid).apply()
        mutableReplayFabMacroId.value = valid
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_SETTING id=$valid")
    }

    fun find(id: String): Macro? = mutableMacros.value.firstOrNull { it.id == id }

    private fun persist(context: Context, items: List<Macro>) {
        val json = JSONArray().apply {
            for (item in items) put(item.toJson())
        }.toString()
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_MACROS, json).apply()
        mutableMacros.value = items
    }

    private fun parseMacros(raw: String): List<Macro> {
        val array = JSONArray(raw)
        val result = ArrayList<Macro>(array.length().coerceAtMost(MAX_MACROS))
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val stepsObj = obj.optJSONArray("steps") ?: continue
            val steps = ArrayList<MacroStep>(stepsObj.length().coerceAtMost(MAX_STEPS))
            for (j in 0 until stepsObj.length()) {
                val s = stepsObj.optJSONObject(j) ?: continue
                val type = runCatching { MacroStepType.valueOf(s.optString("type", "TAP")) }
                    .getOrDefault(MacroStepType.TAP)
                steps.add(
                    MacroStep(
                        type = type,
                        x = s.optDouble("x", 0.0).toFloat().coerceIn(0f, 1f),
                        y = s.optDouble("y", 0.0).toFloat().coerceIn(0f, 1f),
                        x2 = s.optDouble("x2", 0.0).toFloat().coerceIn(0f, 1f),
                        y2 = s.optDouble("y2", 0.0).toFloat().coerceIn(0f, 1f),
                        durationMs = s.optLong("durationMs", 0L).coerceIn(0L, 3_000L),
                        waitBeforeMs = s.optLong("waitBeforeMs", 0L).coerceIn(0L, 10_000L),
                    ),
                )
            }
            if (steps.isEmpty()) continue
            result.add(
                Macro(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = obj.optString("name").ifBlank { "Macro" },
                    repeat = obj.optInt("repeat", 1).coerceIn(1, 50),
                    intervalMs = obj.optLong("intervalMs", 0L).coerceIn(0L, 2_000L),
                    steps = steps,
                    leadWaitMs = obj.optLong("leadWaitMs", 0L).coerceIn(0L, 10_000L),
                    tailWaitMs = obj.optLong("tailWaitMs", 0L).coerceIn(0L, 10_000L),
                ),
            )
        }
        return result
    }

    private fun Macro.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("repeat", repeat)
        put("intervalMs", intervalMs)
        if (leadWaitMs > 0L) put("leadWaitMs", leadWaitMs)
        if (tailWaitMs > 0L) put("tailWaitMs", tailWaitMs)
        put("steps", JSONArray().apply {
            for (step in steps) put(
                JSONObject().apply {
                    put("type", step.type.name)
                    put("x", step.x.toDouble())
                    put("y", step.y.toDouble())
                    if (step.type == MacroStepType.SWIPE) {
                        put("x2", step.x2.toDouble())
                        put("y2", step.y2.toDouble())
                        put("durationMs", step.durationMs)
                    }
                    if (step.waitBeforeMs > 0L) put("waitBeforeMs", step.waitBeforeMs)
                },
            )
        })
    }
}
