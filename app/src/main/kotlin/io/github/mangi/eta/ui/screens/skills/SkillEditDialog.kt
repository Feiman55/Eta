package io.github.mangi.eta.ui.screens.skills

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.skill.AgentSkillDraft
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

/**
 * [Eta-Fork] 手动编辑用户技能正文。
 *
 * 只读展示的「查看说明」升级为可编辑：读取 SKILL.md 全文与哈希，
 * 保存统一走 [AgentSkillDraft.save]，与对话固化共用校验、脱敏、
 * 有界限制、跨进程锁与索引刷新；校验失败只在弹窗内显示原因，不写盘。
 */
@Composable
internal fun SkillEditDialog(
    show: Boolean,
    skillId: String,
    title: String,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val fieldState = remember(skillId) { TextFieldState("") }
    var retainedTitle by remember { mutableStateOf(title) }
    var baseHash by remember(skillId) { mutableStateOf<String?>(null) }
    var error by remember(skillId) { mutableStateOf<String?>(null) }
    var saving by remember(skillId) { mutableStateOf(false) }

    LaunchedEffect(show, skillId, title) {
        if (!show) return@LaunchedEffect
        retainedTitle = title
        error = null
        saving = false
        val loaded = withContext(Dispatchers.IO) {
            val entry = runCatching {
                SkillRuntime.createIndexService(context).findInstalledSkill(skillId)
            }.getOrNull()
            val file = entry?.skillFilePath?.let(::File)
            if (file != null && file.isFile) {
                file.readText() to AgentSkillDraft.fileHash(file)
            } else {
                null
            }
        }
        if (loaded != null) {
            baseHash = loaded.second
            fieldState.setTextAndPlaceCursorAtEnd(loaded.first)
        } else {
            baseHash = null
            error = context.getString(R.string.state_unable_to_read_skills_599082)
        }
    }

    GlassDialog(
        show = show,
        title = retainedTitle,
        backdrop = currentGlassOverlayBackdrop(),
        onDismissRequest = { if (!saving) onDismiss() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 480.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextField(
                state = fieldState,
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 10),
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            if (error != null) {
                Text(
                    text = error.orEmpty(),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                cancelText = stringResource(R.string.action_cancel),
                cancelEnabled = !saving,
                confirmEnabled = !saving,
                onCancel = onDismiss,
                onConfirm = {
                    if (saving) return@DialogActions
                    val content = fieldState.text.toString()
                    val currentHash = baseHash
                    error = null
                    saving = true
                    scope.launch(Dispatchers.IO) {
                        val result = AgentSkillDraft.save(
                            context = context,
                            indexService = SkillRuntime.createIndexService(context),
                            markdown = content,
                            updateOf = skillId,
                            baseHash = currentHash,
                        )
                        withContext(Dispatchers.Main) {
                            saving = false
                            when (result) {
                                is AgentSkillDraft.SaveResult.Success -> onSaved()
                                is AgentSkillDraft.SaveResult.Rejected -> error = result.message
                            }
                        }
                    }
                },
            )
        }
    }
}
