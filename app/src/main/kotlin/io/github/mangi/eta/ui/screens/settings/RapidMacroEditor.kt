package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.macro.Macro
import io.github.mangi.eta.agent.macro.MacroDefaults
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class RapidStepFields(
    val wait: TextFieldState,
    val jitter: TextFieldState,
)

/** 标签在左、数值在右的单行紧凑输入条，避免双层输入框占高。 */
@Composable
private fun CompactField(
    label: String,
    state: TextFieldState,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
            BasicTextField(
                state = state,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = TextStyle(
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurface,
                    textAlign = TextAlign.End,
                ),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 连点编辑页：改名、任意步增删换序、每步手填间隔与抖动、循环次数。 */
@Composable
internal fun RapidMacroEditDialog(
    macro: Macro,
    onDismiss: () -> Unit,
    onSave: (Macro) -> Unit,
    onCaptureStep: (Macro, Int?) -> Unit,
) {
    val nameState = remember { TextFieldState(macro.name) }
    val loopState = remember { TextFieldState(macro.repeat.toString()) }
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
        return macro.copy(
            name = nameState.text.toString(),
            repeat = loopState.text.toString().toIntOrNull() ?: macro.repeat,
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompactField(
                    label = stringResource(R.string.rapid_name_label),
                    state = nameState,
                    modifier = Modifier.weight(1.5f),
                )
                Spacer(Modifier.width(6.dp))
                CompactField(
                    label = stringResource(R.string.rapid_loop_short_label),
                    state = loopState,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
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
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp)) {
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
                                    insideMargin = PaddingValues(horizontal = 5.dp, vertical = 0.dp),
                                    onClick = { onCaptureStep(buildCurrent(), index) },
                                )
                                TextButton(
                                    text = stringResource(R.string.macro_delete),
                                    minWidth = 0.dp,
                                    enabled = steps.size > 1,
                                    insideMargin = PaddingValues(horizontal = 5.dp, vertical = 0.dp),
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
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(MiuixTheme.colorScheme.surfaceVariant)
                                        .then(
                                            if (index > 0) Modifier.clickable {
                                                steps = steps.toMutableList().also {
                                                    val item = it.removeAt(index)
                                                    it.add(index - 1, item)
                                                }
                                                fields = fields.toMutableList().also {
                                                    val item = it.removeAt(index)
                                                    it.add(index - 1, item)
                                                }
                                            } else Modifier,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "↑",
                                        fontSize = 12.sp,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(MiuixTheme.colorScheme.surfaceVariant)
                                        .then(
                                            if (index < steps.lastIndex) Modifier.clickable {
                                                steps = steps.toMutableList().also {
                                                    val item = it.removeAt(index)
                                                    it.add(index + 1, item)
                                                }
                                                fields = fields.toMutableList().also {
                                                    val item = it.removeAt(index)
                                                    it.add(index + 1, item)
                                                }
                                            } else Modifier,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "↓",
                                        fontSize = 12.sp,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                Spacer(Modifier.width(5.dp))
                                CompactField(
                                    label = stringResource(R.string.rapid_interval_short_label),
                                    state = fields[index].wait,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(5.dp))
                                CompactField(
                                    label = stringResource(R.string.rapid_jitter_short_label),
                                    state = fields[index].jitter,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                text = stringResource(R.string.rapid_add_step),
                minWidth = 0.dp,
                insideMargin = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                onClick = { onCaptureStep(buildCurrent(), null) },
            )
            Spacer(Modifier.height(10.dp))
            DialogActions(
                confirmText = stringResource(R.string.macro_save),
                onCancel = onDismiss,
                onConfirm = { onSave(buildCurrent()) },
            )
        }
    }
}
