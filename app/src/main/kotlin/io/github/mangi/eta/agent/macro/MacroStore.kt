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

internal enum class MacroKind {
    /** 普通宏：按录制节奏回放手势。 */
    MACRO,
    /** 连点：有序点序列按手填间隔与抖动循环回放。 */
    RAPID,
}

/** 坐标一律为主屏 0~1 归一化比例，不含任何显示ID或像素绝对值。 */
internal data class MacroStep(
    val type: MacroStepType,
    val x: Float,
    val y: Float,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val durationMs: Long = 0L,
    /** 距上一步结束的真实停顿毫秒，用于宏回放还原操作节奏；第一步为 0。 */
    val waitBeforeMs: Long = 0L,
    /** 连点专用：本步落点圆内均匀抖动半径，单位为主屏像素，0 表示精确点。 */
    val jitterRadiusPx: Int = MacroDefaults.JITTER_RADIUS_PX,
    /** 连点专用：本步点完后等待下一屏/下一轮的毫秒。 */
    val rapidWaitMs: Long = MacroDefaults.RAPID_WAIT_MS,
)

internal object MacroDefaults {
    const val JITTER_RADIUS_PX = 10
    const val MAX_JITTER_RADIUS_PX = 30
    const val RAPID_WAIT_MS = 150L
    const val MIN_RAPID_WAIT_MS = 40L
    const val MAX_MACRO_WAIT_MS = 60_000L
    const val MAX_RAPID_WAIT_MS = 60_000L
    const val PRESS_MIN_MS = 40L
    const val PRESS_MAX_MS = 90L
    const val MAX_LOOP = 50
    const val DEFAULT_RAPID_LOOP = 1

    fun rapidStep(x: Float, y: Float, jitterPx: Int = JITTER_RADIUS_PX, waitMs: Long = RAPID_WAIT_MS): MacroStep =
        rapidStepFrom(
            MacroStep(type = MacroStepType.TAP, x = x, y = y),
            jitterPx = jitterPx,
            waitMs = waitMs,
        )

    /** 连点步骤构造：保留点/滑类型、滑动终点与录制时长，仅规整连点专用参数。 */
    fun rapidStepFrom(
        step: MacroStep,
        jitterPx: Int = step.jitterRadiusPx,
        waitMs: Long = step.rapidWaitMs,
    ): MacroStep = step.copy(
        x = step.x.coerceIn(0f, 1f),
        y = step.y.coerceIn(0f, 1f),
        x2 = step.x2.coerceIn(0f, 1f),
        y2 = step.y2.coerceIn(0f, 1f),
        durationMs = if (step.type == MacroStepType.SWIPE) {
            step.durationMs.coerceIn(100L, 1_000L)
        } else 0L,
        waitBeforeMs = 0L,
        jitterRadiusPx = jitterPx.coerceIn(0, MAX_JITTER_RADIUS_PX),
        rapidWaitMs = waitMs.coerceIn(MIN_RAPID_WAIT_MS, MAX_RAPID_WAIT_MS),
    )
}

internal data class Macro(
    val id: String,
    val name: String,
    val repeat: Int = 1,
    /** 步骤间隔下限毫秒；0 表示完全按录制停顿回放（仅普通宏使用）。 */
    val intervalMs: Long = 0L,
    val steps: List<MacroStep> = emptyList(),
    /** 开始采集到第一次按下的等待毫秒（仅普通宏使用）。 */
    val leadWaitMs: Long = 0L,
    /** 最后一次抬手到停止录制的等待毫秒（仅普通宏使用）。 */
    val tailWaitMs: Long = 0L,
    val kind: MacroKind = MacroKind.MACRO,
    /** 连点专用：随机按压时长下限毫秒。 */
    val pressMinMs: Long = MacroDefaults.PRESS_MIN_MS,
    /** 连点专用：随机按压时长上限毫秒。 */
    val pressMaxMs: Long = MacroDefaults.PRESS_MAX_MS,
    /** [Eta-Fork] 录制时的横竖方向，旧数据默认竖屏；回放前用于防呆提示。 */
    val landscape: Boolean = false,
)

internal data class MacroDraft(
    val steps: List<MacroStep> = emptyList(),
    val leadWaitMs: Long = 0L,
    val tailWaitMs: Long = 0L,
    val kind: MacroKind = MacroKind.MACRO,
    val landscape: Boolean = false,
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
    }

    fun consumeDraft(): MacroDraft {
        val value = mutableDraft.value
        if (value.steps.isNotEmpty()) mutableDraft.value = MacroDraft()
        return value
    }

    fun save(context: Context, macro: Macro): Boolean {
        val current = mutableMacros.value
        val normalizedKind = macro.kind
        val normalized = macro.copy(
            id = macro.id.ifBlank { UUID.randomUUID().toString() },
            name = macro.name.trim().take(40).ifBlank { "Macro" },
            repeat = macro.repeat.coerceIn(1, if (normalizedKind == MacroKind.RAPID) MacroDefaults.MAX_LOOP else 50),
            intervalMs = if (normalizedKind == MacroKind.RAPID) 0L else macro.intervalMs.coerceIn(0L, 2_000L),
            leadWaitMs = if (normalizedKind == MacroKind.RAPID) 0L else macro.leadWaitMs.coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS),
            tailWaitMs = if (normalizedKind == MacroKind.RAPID) 0L else macro.tailWaitMs.coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS),
            pressMinMs = macro.pressMinMs.coerceIn(40L, 200L),
            pressMaxMs = macro.pressMaxMs.coerceIn(macro.pressMinMs.coerceIn(40L, 200L), 300L),
            steps = macro.steps.take(MAX_STEPS).map { step ->
                val jitter = step.jitterRadiusPx.coerceIn(0, MacroDefaults.MAX_JITTER_RADIUS_PX)
                val rapidWait = step.rapidWaitMs.coerceIn(MacroDefaults.MIN_RAPID_WAIT_MS, MacroDefaults.MAX_RAPID_WAIT_MS)
                if (normalizedKind == MacroKind.RAPID) {
                    MacroDefaults.rapidStepFrom(step, jitter, rapidWait)
                } else {
                    step.copy(jitterRadiusPx = jitter, rapidWaitMs = rapidWait)
                }
            },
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
    }

    fun setReplayFabMacro(context: Context, id: String?) {
        val valid = if (id != null && mutableMacros.value.any { it.id == id }) id else null
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_REPLAY_FAB, valid).apply()
        mutableReplayFabMacroId.value = valid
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
                        waitBeforeMs = s.optLong("waitBeforeMs", 0L).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS),
                        jitterRadiusPx = s.optInt("jitterRadiusPx", MacroDefaults.JITTER_RADIUS_PX)
                            .coerceIn(0, MacroDefaults.MAX_JITTER_RADIUS_PX),
                        rapidWaitMs = s.optLong("rapidWaitMs", MacroDefaults.RAPID_WAIT_MS)
                            .coerceIn(MacroDefaults.MIN_RAPID_WAIT_MS, MacroDefaults.MAX_RAPID_WAIT_MS),
                    ),
                )
            }
            if (steps.isEmpty()) continue
            val kind = runCatching { MacroKind.valueOf(obj.optString("kind", "MACRO")) }
                .getOrDefault(MacroKind.MACRO)
            result.add(
                Macro(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = obj.optString("name").ifBlank { "Macro" },
                    repeat = obj.optInt("repeat", 1).coerceIn(1, if (kind == MacroKind.RAPID) MacroDefaults.MAX_LOOP else 50),
                    intervalMs = obj.optLong("intervalMs", 0L).coerceIn(0L, 2_000L),
                    steps = steps,
                    leadWaitMs = obj.optLong("leadWaitMs", 0L).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS),
                    tailWaitMs = obj.optLong("tailWaitMs", 0L).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS),
                    kind = kind,
                    pressMinMs = obj.optLong("pressMinMs", MacroDefaults.PRESS_MIN_MS).coerceIn(40L, 200L),
                    pressMaxMs = obj.optLong("pressMaxMs", MacroDefaults.PRESS_MAX_MS).coerceIn(40L, 300L),
                    landscape = obj.optBoolean("landscape", false),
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
        if (kind == MacroKind.RAPID) {
            put("kind", kind.name)
            put("pressMinMs", pressMinMs)
            put("pressMaxMs", pressMaxMs)
        }
        put("landscape", landscape)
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
                    if (kind == MacroKind.RAPID) {
                        put("jitterRadiusPx", step.jitterRadiusPx)
                        put("rapidWaitMs", step.rapidWaitMs)
                    }
                },
            )
        })
    }
}
