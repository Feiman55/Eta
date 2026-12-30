package io.github.mangi.eta.ui.screens.settings

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.macro.Macro
import io.github.mangi.eta.agent.macro.MacroDefaults
import io.github.mangi.eta.agent.macro.MacroStepType
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class RapidStepFields(
    val wait: TextFieldState,
    val jitter: TextFieldState,
)

/** 标签左对齐、输入值在编辑区居中的单行紧凑输入条。 */
@Composable
private fun CompactField(
    label: String,
    state: TextFieldState,
    background: Color,
    borderColor: Color,
    modifier: Modifier = Modifier,
    borderWidth: Dp = 1.dp,
    cornerRadius: Dp = 10.dp,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Row(
        modifier = modifier
            .background(background, shape)
            .border(borderWidth, borderColor, shape)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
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
                textAlign = TextAlign.Center,
            ),
            modifier = Modifier.weight(1f),
        )
    }
}

/** 小字纯文本操作按钮，不带胶囊背景，避免挤占步骤标题行。 */
@Composable
private fun TinyTextAction(
    text: String,
    enabled: Boolean = true,
    fontSize: TextUnit = 11.sp,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        fontSize = fontSize,
        maxLines = 1,
        color = if (enabled) {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.4f)
        },
        modifier = Modifier
            .clickable(
                enabled = enabled,
                interactionSource = null,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 2.dp, vertical = 2.dp),
    )
}

/** 22dp 小正圆换序按钮：不可聚焦，点击不弹软键盘。 */
@Composable
private fun StepArrowButton(
    symbol: String,
    enabled: Boolean,
    background: Color,
    borderColor: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(background)
            .then(
                if (enabled) Modifier.clickable(
                    interactionSource = null,
                    indication = null,
                    onClick = onClick,
                ) else Modifier,
            )
            .focusProperties { canFocus = false }
            .border(0.75.dp, borderColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            fontSize = 12.sp,
            color = if (enabled) {
                MiuixTheme.colorScheme.onSurfaceVariantSummary
            } else {
                MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.4f)
            },
        )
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
    val focusManager = LocalFocusManager.current
    val view = LocalView.current

    fun dismissKeyboard() {
        focusManager.clearFocus()
        val token = view.windowToken ?: return
        runCatching {
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    fun buildCurrent(): Macro {
        val builtSteps = steps.mapIndexed { index, step ->
            val wait = fields[index].wait.text.toString().toLongOrNull()
                ?: MacroDefaults.RAPID_WAIT_MS
            val jitter = fields[index].jitter.text.toString().toIntOrNull()
                ?: MacroDefaults.JITTER_RADIUS_PX
            MacroDefaults.rapidStepFrom(step, jitter, wait)
        }
        return macro.copy(
            name = nameState.text.toString(),
            repeat = loopState.text.toString().toIntOrNull() ?: macro.repeat,
            steps = builtSteps,
        )
    }

    val outerBg = MiuixTheme.colorScheme.surfaceContainerHigh
    val innerBg = MiuixTheme.colorScheme.surfaceContainer
    val outerBorder = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f)
    val innerBorder = MiuixTheme.colorScheme.outline.copy(alpha = 0.40f)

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
                    background = outerBg,
                    borderColor = outerBorder,
                    modifier = Modifier.weight(1.5f),
                )
                Spacer(Modifier.width(8.dp))
                CompactField(
                    label = stringResource(R.string.rapid_loop_short_label),
                    state = loopState,
                    background = outerBg,
                    borderColor = outerBorder,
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
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp)
                            .background(outerBg, RoundedCornerShape(12.dp))
                            .border(1.dp, outerBorder, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val coordLabel = if (step.type == MacroStepType.SWIPE) {
                                " (${"%.2f".format(step.x)}, ${"%.2f".format(step.y)})" +
                                    "→(${"%.2f".format(step.x2)}, ${"%.2f".format(step.y2)})" +
                                    " · ${step.durationMs.coerceIn(100L, 1_000L)}ms"
                            } else {
                                " (${"%.2f".format(step.x)}, ${"%.2f".format(step.y)})"
                            }
                            Text(
                                text = stringResource(R.string.rapid_step_index, index + 1) + coordLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            TinyTextAction(
                                text = stringResource(R.string.rapid_step_retake),
                            ) {
                                dismissKeyboard()
                                onCaptureStep(buildCurrent(), index)
                            }
                            Spacer(Modifier.width(8.dp))
                            TinyTextAction(
                                text = stringResource(R.string.macro_delete),
                                enabled = steps.size > 1,
                            ) {
                                dismissKeyboard()
                                steps = steps.toMutableList().also { it.removeAt(index) }
                                fields = fields.toMutableList().also { it.removeAt(index) }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StepArrowButton(
                                symbol = "↑",
                                enabled = index > 0,
                                background = innerBg,
                                borderColor = innerBorder,
                            ) {
                                dismissKeyboard()
                                steps = steps.toMutableList().also {
                                    val item = it.removeAt(index)
                                    it.add(index - 1, item)
                                }
                                fields = fields.toMutableList().also {
                                    val item = it.removeAt(index)
                                    it.add(index - 1, item)
                                }
                            }
                            Spacer(Modifier.width(5.dp))
                            StepArrowButton(
                                symbol = "↓",
                                enabled = index < steps.lastIndex,
                                background = innerBg,
                                borderColor = innerBorder,
                            ) {
                                dismissKeyboard()
                                steps = steps.toMutableList().also {
                                    val item = it.removeAt(index)
                                    it.add(index + 1, item)
                                }
                                fields = fields.toMutableList().also {
                                    val item = it.removeAt(index)
                                    it.add(index + 1, item)
                                }
                            }
                            Spacer(Modifier.width(5.dp))
                            CompactField(
                                label = stringResource(R.string.rapid_interval_short_label),
                                state = fields[index].wait,
                                background = innerBg,
                                borderColor = innerBorder,
                                borderWidth = 0.75.dp,
                                cornerRadius = 8.dp,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(5.dp))
                            CompactField(
                                label = stringResource(R.string.rapid_jitter_short_label),
                                state = fields[index].jitter,
                                background = innerBg,
                                borderColor = innerBorder,
                                borderWidth = 0.75.dp,
                                cornerRadius = 8.dp,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            TinyTextAction(
                text = stringResource(R.string.rapid_add_step),
                fontSize = 12.sp,
            ) {
                dismissKeyboard()
                onCaptureStep(buildCurrent(), null)
            }
            Spacer(Modifier.height(10.dp))
            DialogActions(
                confirmText = stringResource(R.string.macro_save),
                onCancel = onDismiss,
                onConfirm = { onSave(buildCurrent()) },
            )
        }
    }
}
