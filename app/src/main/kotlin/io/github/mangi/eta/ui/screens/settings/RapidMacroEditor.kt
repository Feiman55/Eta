package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.macro.Macro
import io.github.mangi.eta.agent.macro.MacroDefaults
import io.github.mangi.eta.agent.macro.MacroStep
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class RapidStepFields(
    val wait: TextFieldState,
    val jitter: TextFieldState,
)

/** 连点编辑页：改名、任意步增删换序、每步手填间隔与抖动、循环次数与按压区间。 */
@Composable
internal fun RapidMacroEditDialog(
    macro: Macro,
    onDismiss: () -> Unit,
    onSave: (Macro) -> Unit,
    onCaptureStep: (Macro, Int?) -> Unit,
) {
    val nameState = remember { TextFieldState(macro.name) }
    val loopState = remember { TextFieldState(macro.repeat.toString()) }
    val pressMinState = remember { TextFieldState(macro.pressMinMs.toString()) }
    val pressMaxState = remember { TextFieldState(macro.pressMaxMs.toString()) }
    val batchWaitState = remember { TextFieldState(MacroDefaults.RAPID_WAIT_MS.toString()) }
    var steps by remember { mutableStateOf(macro.steps) }
    var fields by remember {
        mutableStateOf(
            macro.steps.map {
                RapidStepFields(
                    wait = TextFieldState(it.rapidWaitMs.toString()),
                    jitter = TextFieldState(it.jitterRadiusPx.toString()),
                )
            },
        )
    }

    fun buildCurrent(): Macro {
        val builtSteps = steps.mapIndexed { index, step ->
            val wait = fields[index].wait.text.toString().toLongOrNull()
                ?: MacroDefaults.RAPID_WAIT_MS
            val jitter = fields[index].jitter.text.toString().toIntOrNull()
                ?: MacroDefaults.JITTER_RADIUS_PX
            MacroDefaults.rapidStep(step.x, step.y, jitter, wait)
        }
        val minPress = pressMinState.text.toString().toLongOrNull()
            ?: MacroDefaults.PRESS_MIN_MS
        val maxPress = pressMaxState.text.toString().toLongOrNull()
            ?: MacroDefaults.PRESS_MAX_MS
        return macro.copy(
            name = nameState.text.toString(),
            repeat = loopState.text.toString().toIntOrNull() ?: macro.repeat,
            pressMinMs = minPress.coerceIn(40L, 200L),
            pressMaxMs = maxPress.coerceIn(minPress.coerceIn(40L, 200L), 300L),
            steps = builtSteps,
        )
    }

    GlassDialog(
        show = true,
        title = stringResource(R.string.rapid_edit_title),
        backdrop = currentGlassOverlayBackdrop(),
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            TextField(
                state = nameState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.macro_name_label),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            TextField(
                state = loopState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.rapid_loop_label),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextField(
                    state = pressMinState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.rapid_press_min_label),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                TextField(
                    state = pressMaxState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.rapid_press_max_label),
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.macro_steps_info, steps.size),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(6.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
            ) {
                itemsIndexed(steps, key = { index, _ -> index }) { index, step ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.rapid_step_index, index + 1) +
                                        " (${"%.2f".format(step.x)}, ${"%.2f".format(step.y)})",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    text = stringResource(R.string.rapid_step_retake),
                                    minWidth = 0.dp,
                                    insideMargin = androidx.compose.foundation.layout.PaddingValues(
                                        horizontal = 6.dp,
                                        vertical = 4.dp,
                                    ),
                                    onClick = { onCaptureStep(buildCurrent(), index) },
                                )
                                TextButton(
                                    text = stringResource(R.string.macro_delete),
                                    minWidth = 0.dp,
                                    enabled = steps.size > 1,
                                    insideMargin = androidx.compose.foundation.layout.PaddingValues(
                                        horizontal = 6.dp,
                                        vertical = 4.dp,
                                    ),
                                    onClick = {
                                        steps = steps.toMutableList().also { it.removeAt(index) }
                                        fields = fields.toMutableList().also { it.removeAt(index) }
                                    },
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    text = "↑",
                                    minWidth = 0.dp,
                                    enabled = index > 0,
                                    insideMargin = androidx.compose.foundation.layout.PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 2.dp,
                                    ),
                                    onClick = {
                                        steps = steps.toMutableList().also {
                                            val item = it.removeAt(index)
                                            it.add(index - 1, item)
                                        }
                                        fields = fields.toMutableList().also {
                                            val item = it.removeAt(index)
                                            it.add(index - 1, item)
                                        }
                                    },
                                )
                                TextButton(
                                    text = "↓",
                                    minWidth = 0.dp,
                                    enabled = index < steps.lastIndex,
                                    insideMargin = androidx.compose.foundation.layout.PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 2.dp,
                                    ),
                                    onClick = {
                                        steps = steps.toMutableList().also {
                                            val item = it.removeAt(index)
                                            it.add(index + 1, item)
                                        }
                                        fields = fields.toMutableList().also {
                                            val item = it.removeAt(index)
                                            it.add(index + 1, item)
                                        }
                                    },
                                )
                                Text(
                                    text = stringResource(R.string.rapid_step_hint),
                                    fontSize = 11.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            TextField(
                                state = fields[index].wait,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.rapid_step_wait_label),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            TextField(
                                state = fields[index].jitter,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.rapid_step_jitter_label),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    text = stringResource(R.string.rapid_add_step),
                    minWidth = 0.dp,
                    onClick = { onCaptureStep(buildCurrent(), null) },
                )
                TextButton(
                    text = stringResource(R.string.rapid_batch_wait),
                    minWidth = 0.dp,
                    onClick = {
                        val value = batchWaitState.text.toString()
                        fields.forEach { it.wait.edit { replace(0, length, value) } }
                    },
                )
            }
            TextField(
                state = batchWaitState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.rapid_batch_wait_label),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            DialogActions(
                confirmText = stringResource(R.string.macro_save),
                onCancel = onDismiss,
                onConfirm = { onSave(buildCurrent()) },
            )
        }
    }
}
