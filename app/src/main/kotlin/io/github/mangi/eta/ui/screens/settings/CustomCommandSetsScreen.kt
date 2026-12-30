package io.github.mangi.eta.ui.screens.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.macro.Macro
import io.github.mangi.eta.agent.macro.MacroDefaults
import io.github.mangi.eta.agent.macro.MacroDraft
import io.github.mangi.eta.agent.macro.MacroKind
import io.github.mangi.eta.agent.macro.MacroPlayer
import io.github.mangi.eta.agent.macro.MacroRecordFab
import io.github.mangi.eta.agent.macro.MacroSaveOverlay
import io.github.mangi.eta.agent.macro.MacroSaveTheme
import io.github.mangi.eta.agent.macro.MacroReplayFab
import io.github.mangi.eta.agent.macro.MacroRecorder
import io.github.mangi.eta.agent.macro.MacroStore
import io.github.mangi.eta.agent.device.ShizukuAccess
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.agent.virtualdisplay.ManualVirtualDisplayGrant
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.app.LocalResolvedDarkMode
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberSymbolVector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.Collator
import java.util.Locale

private data class LaunchableApp(
    val packageName: String,
    val appName: String,
    val activityName: String,
)

/** 编辑态发起的补录/重取请求：replaceIndex 为 null 表示追加到末尾，否则覆盖对应步骤。 */
private data class RapidCaptureRequest(
    val macro: Macro,
    val replaceIndex: Int?,
)

/** 记住上次选择/启动的应用包名；应用卸载后自动回落到列表第一个。 */
private object CustomCommandSetsStore {
    private const val FILE = "eta_custom_command_sets"
    private const val KEY_LAST_PACKAGE = "last_package"

    fun lastPackage(context: android.content.Context): String? =
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)
            .getString(KEY_LAST_PACKAGE, null)

    fun remember(context: android.content.Context, packageName: String) {
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_PACKAGE, packageName)
            .apply()
    }
}

/**
 * [Eta-Fork] 自定义指令集：选择已安装应用后直接启动到虚拟屏。
 *
 * 不经过大模型、不发起模型请求、不消耗 token；启动、音频焦点静默与虚拟屏
 * 生命周期全部复用 [VirtualDisplayController]，画布浮层与按钮保持不变。
 */
@Composable
internal fun CustomCommandSetsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val searchState = remember { TextFieldState("") }
    var apps by remember { mutableStateOf<List<LaunchableApp>>(emptyList()) }
    var selectedApp by remember { mutableStateOf<LaunchableApp?>(null) }
    var showPicker by remember { mutableStateOf(false) }
    var launchingPackage by remember { mutableStateOf<String?>(null) }
    var pendingOrientationApp by remember { mutableStateOf<LaunchableApp?>(null) }

    val macros by MacroStore.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val replayFabMacroId by MacroStore.replayFabMacroId.collectAsStateWithLifecycle(initialValue = null)
    val playingId by MacroPlayer.playingId.collectAsStateWithLifecycle(initialValue = null)
    val draft by MacroStore.draft.collectAsStateWithLifecycle(initialValue = MacroDraft())
    val recordFabShown by MacroStore.recordFabShown
        .collectAsStateWithLifecycle(initialValue = false)
    val resolvedDarkMode = LocalResolvedDarkMode.current
    val currentColorScheme = MiuixTheme.colorScheme

    var editingMacro by remember { mutableStateOf<Macro?>(null) }
    var rapidCapture by remember { mutableStateOf<RapidCaptureRequest?>(null) }
    val editName = remember { TextFieldState("") }
    val editRepeat = remember { TextFieldState("1") }
    val editInterval = remember { TextFieldState("0") }

    val saveTheme = MacroSaveTheme(
        isDark = resolvedDarkMode,
        cardBg = currentColorScheme.surfaceVariant.toArgb(),
        textPrimary = currentColorScheme.onSurface.toArgb(),
        textSecondary = currentColorScheme.onSurfaceVariantSummary.toArgb(),
        accent = currentColorScheme.primary.toArgb(),
    )

    val startRecordCapture = { kind: MacroKind, callback: ((MacroDraft) -> Unit)? ->
        if (MacroRecordFab.show(context, saveTheme, kind, callback)) {
            // 留在第二栏不切页，只把 Eta 压回桌面，方便打开目标应用后点球操作。
            val home = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(home) }
        } else {
            Toast.makeText(context, R.string.macro_record_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    val startRapidEditCapture = { current: Macro, replaceIndex: Int? ->
        rapidCapture = RapidCaptureRequest(current, replaceIndex)
        editingMacro = null
        startRecordCapture(MacroKind.RAPID) { draft ->
            val request = rapidCapture
            rapidCapture = null
            if (request != null) {
                val captured = draft.steps.map { MacroDefaults.rapidStepFrom(it) }
                val nextSteps = request.macro.steps.toMutableList()
                val target = request.replaceIndex
                if (target != null && target in nextSteps.indices) {
                    // 重取只替换坐标与手势类型，沿用该步已填的间隔与抖动。
                    captured.firstOrNull()?.let { fresh ->
                        val old = nextSteps[target]
                        nextSteps[target] = fresh.copy(
                            jitterRadiusPx = old.jitterRadiusPx,
                            rapidWaitMs = old.rapidWaitMs,
                        )
                    }
                } else {
                    nextSteps.addAll(captured)
                }
                editingMacro = request.macro.copy(steps = nextSteps.take(MacroStore.MAX_STEPS))
            }
        }
    }

    LaunchedEffect(Unit) {
        MacroStore.load(context)
        MacroStore.setRecordFabShown(MacroRecordFab.isShown())
        MacroStore.replayFabMacroId.value?.let { MacroReplayFab.sync(context, it) }
    }

    LaunchedEffect(editingMacro?.id) {
        val target = editingMacro ?: return@LaunchedEffect
        editName.edit { replace(0, length, target.name) }
        editRepeat.edit { replace(0, length, target.repeat.toString()) }
        editInterval.edit { replace(0, length, target.intervalMs.toString()) }
    }

    LaunchedEffect(draft) {
        if (draft.steps.isNotEmpty()) {
            val isRapid = draft.kind == MacroKind.RAPID
            editingMacro = Macro(
                id = "",
                name = context.getString(if (isRapid) R.string.rapid_default_name else R.string.macro_default_name),
                repeat = if (isRapid) MacroDefaults.DEFAULT_RAPID_LOOP else 1,
                intervalMs = 0L,
                steps = if (isRapid) draft.steps.map { MacroDefaults.rapidStepFrom(it) } else draft.steps,
                leadWaitMs = draft.leadWaitMs,
                tailWaitMs = draft.tailWaitMs,
                kind = draft.kind,
                pressMinMs = MacroDefaults.PRESS_MIN_MS,
                pressMaxMs = MacroDefaults.PRESS_MAX_MS,
                landscape = draft.landscape,
            )
            MacroStore.consumeDraft()
        }
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val collator = Collator.getInstance(Locale.getDefault())
            pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0L))
                .mapNotNull { info ->
                    val activity = info.activityInfo ?: return@mapNotNull null
                    val packageName = activity.applicationInfo?.packageName ?: return@mapNotNull null
                    if (packageName == context.packageName) return@mapNotNull null
                    val label = runCatching { info.loadLabel(pm).toString().trim() }
                        .getOrDefault("")
                        .ifBlank { packageName }
                    LaunchableApp(
                        packageName = packageName,
                        appName = label,
                        activityName = activity.name,
                    )
                }
                .distinctBy { it.packageName }
                .sortedWith { a, b -> collator.compare(a.appName, b.appName) }
        }
        apps = loaded
        val remembered = CustomCommandSetsStore.lastPackage(context)
        selectedApp = loaded.firstOrNull { it.packageName == remembered }
            ?: loaded.firstOrNull()
    }

    val query = searchState.text.toString().trim()
    val filtered = remember(apps, query) {
        if (query.isEmpty()) {
            apps
        } else {
            val lowered = query.lowercase(Locale.ROOT)
            apps.filter { app ->
                app.appName.lowercase(Locale.ROOT).contains(lowered) ||
                    app.packageName.lowercase(Locale.ROOT).contains(lowered)
            }
        }
    }

    val performLaunch: (LaunchableApp, Boolean) -> Unit = commandLaunch@{ app, landscape ->
        if (launchingPackage != null) return@commandLaunch
        if (!RootAccess.isGranted && !ShizukuAccess.isGranted) return@commandLaunch
        launchingPackage = app.packageName
        scope.launch(Dispatchers.IO) {
            val launchIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(app.packageName, app.activityName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val result = runCatching {
                VirtualDisplayController.launchAppOnVirtualDisplay(
                    context = context,
                    packageName = app.packageName,
                    appName = app.appName,
                    launchIntent = launchIntent,
                    rootAvailable = { RootAccess.isGranted || ShizukuAccess.isGranted },
                    manual = true,
                    defaultUserControlling = true,
                    landscape = landscape,
                )
            }.onFailure { error ->
                ManualVirtualDisplayGrant.revoke(context)
                AndroidAgentLogger.warn(
                    "CUSTOM_CMD_SET launch_failed pkg=${app.packageName} " +
                        "type=${error.javaClass.simpleName}",
                )
            }.getOrNull()
            if (result != null) {
                CustomCommandSetsStore.remember(context, app.packageName)
                val snap = VirtualDisplayController.snapshots.value
                AndroidAgentLogger.info(
                    "CUSTOM_CMD_SET launch pkg=${app.packageName} displayId=$result " +
                        "active=${snap.active} controlled=${snap.userControlling} " +
                        "grant=${ManualVirtualDisplayGrant.isActive(context.packageName)}",
                )
                runCatching {
                    context.startService(
                        Intent(context, AgentRuntimeService::class.java)
                            .setAction(AgentRuntimeService.ACTION_SHOW_MANUAL_STAGE),
                    )
                }.onFailure { error ->
                    AndroidAgentLogger.warn(
                        "CUSTOM_CMD_SET overlay_start_failed type=${error.javaClass.simpleName}",
                    )
                }
            }
            withContext(Dispatchers.Main) {
                launchingPackage = null
                if (result != null) {
                    Toast.makeText(
                        context,
                        R.string.custom_command_sets_launched,
                        Toast.LENGTH_SHORT,
                    ).show()
                    // 留在第二栏不返回设置页，方便继续启动其它应用或录制/回放宏。
                } else {
                    Toast.makeText(
                        context,
                        R.string.custom_command_sets_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }
    val launch: (LaunchableApp) -> Unit = { app ->
        val declared = VirtualDisplayController.declaredLandscape(
            context, app.packageName, app.activityName,
        )
        val decided = declared ?: VirtualDisplayController.manualOrientation(context, app.packageName)
        if (decided != null) {
            performLaunch(app, decided)
        } else {
            pendingOrientationApp = app
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.custom_command_sets_title),
        onBack = onBack,
        overlay = {
            GlassDialog(
                show = pendingOrientationApp != null,
                title = stringResource(R.string.virtual_display_orientation_title),
                backdrop = currentGlassOverlayBackdrop(),
                onDismissRequest = { pendingOrientationApp = null },
            ) {
                val target = pendingOrientationApp ?: return@GlassDialog
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Text(
                        text = target.appName,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        text = stringResource(R.string.virtual_display_orientation_portrait),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            VirtualDisplayController.rememberManualOrientation(context, target.packageName, false)
                            pendingOrientationApp = null
                            performLaunch(target, false)
                        },
                    )
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        text = stringResource(R.string.virtual_display_orientation_landscape),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            VirtualDisplayController.rememberManualOrientation(context, target.packageName, true)
                            pendingOrientationApp = null
                            performLaunch(target, true)
                        },
                    )
                }
            }
            GlassDialog(
                show = showPicker,
                title = stringResource(R.string.custom_command_sets_select_app),
                backdrop = currentGlassOverlayBackdrop(),
                onDismissRequest = { showPicker = false },
            ) {
                Column(modifier = Modifier.fillMaxWidth().height(420.dp)) {
                    TextField(
                        state = searchState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.custom_command_sets_search_hint),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        items(filtered, key = { it.packageName }) { app ->
                            val selected = selectedApp?.packageName == app.packageName
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) {
                                        selectedApp = app
                                        CustomCommandSetsStore.remember(context, app.packageName)
                                        showPicker = false
                                    }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = app.appName,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (selected) MiuixTheme.colorScheme.primary
                                        else MiuixTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = app.packageName,
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selected) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.custom_command_sets_selected),
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.primary,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        if (filtered.isEmpty()) {
                            item(key = "custom_command_sets_empty") {
                                FooterHint(text = stringResource(R.string.custom_command_sets_empty))
                            }
                        }
                    }
                }
            }
            GlassDialog(
                show = editingMacro != null && editingMacro?.kind == MacroKind.MACRO,
                title = stringResource(R.string.macro_edit_title),
                backdrop = currentGlassOverlayBackdrop(),
                onDismissRequest = { editingMacro = null },
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.macro_steps_info, editingMacro?.steps?.size ?: 0),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(Modifier.height(8.dp))
                    TextField(
                        state = editName,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.macro_name_label),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    TextField(
                        state = editRepeat,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.macro_repeat_label),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    TextField(
                        state = editInterval,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.macro_interval_label),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    DialogActions(
                        confirmText = stringResource(R.string.macro_save),
                        onCancel = { editingMacro = null },
                        onConfirm = {
                            val target = editingMacro
                            if (target != null) {
                                val repeatValue = editRepeat.text.toString().toIntOrNull() ?: 1
                                val intervalValue = editInterval.text.toString().toLongOrNull() ?: 0L
                                val saved = MacroStore.save(
                                    context,
                                    target.copy(
                                        name = editName.text.toString(),
                                        repeat = repeatValue,
                                        intervalMs = intervalValue,
                                    ),
                                )
                                if (saved) {
                                    Toast.makeText(
                                        context,
                                        R.string.macro_saved,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            editingMacro = null
                        },
                    )
                }
            }
            val rapidTarget = editingMacro
            if (rapidTarget != null && rapidTarget.kind == MacroKind.RAPID) {
                RapidMacroEditDialog(
                    macro = rapidTarget,
                    onDismiss = { editingMacro = null },
                    onSave = { saved ->
                        val ok = MacroStore.save(context, saved)
                        if (ok) {
                            Toast.makeText(context, R.string.macro_saved, Toast.LENGTH_SHORT).show()
                        }
                        editingMacro = null
                    },
                    onCaptureStep = { current, index -> startRapidEditCapture(current, index) },
                )
            }
        },
    ) {
        item(key = "custom_command_sets_note") {
            FooterHint(text = stringResource(R.string.custom_command_sets_note))
        }
        item(key = "custom_command_sets_launch_row") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Card(
                        modifier = Modifier
                            .weight(1f)
                            .clickable(role = Role.Button) { showPicker = true },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = selectedApp?.appName
                                    ?: stringResource(R.string.custom_command_sets_select_app),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "▾",
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        text = stringResource(R.string.custom_command_sets_launch),
                        enabled = launchingPackage == null,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = { selectedApp?.let(launch) },
                    )
                }
            }
        }
        item(key = "macro_controls") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Card(modifier = Modifier.weight(1f)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.macro_section_title),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            text = stringResource(
                                if (recordFabShown) R.string.macro_cancel_record_fab else R.string.macro_start_record,
                            ),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (recordFabShown) {
                                    MacroRecorder.stop()
                                    MacroStore.consumeDraft()
                                    MacroRecordFab.hide()
                                } else {
                                    startRecordCapture(MacroKind.MACRO, null)
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Card(modifier = Modifier.weight(1f)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.rapid_section_title),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            text = stringResource(
                                if (recordFabShown) R.string.macro_cancel_record_fab else R.string.rapid_start_record,
                            ),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (recordFabShown) {
                                    MacroRecorder.stop()
                                    MacroStore.consumeDraft()
                                    MacroRecordFab.hide()
                                } else {
                                    startRecordCapture(MacroKind.RAPID, null)
                                }
                            },
                        )
                    }
                }
            }
            if (playingId != null) {
                TextButton(
                    text = stringResource(R.string.macro_stop_playback),
                    onClick = { MacroPlayer.cancel() },
                )
            }
        }
        if (macros.isEmpty()) {
            item(key = "macro_empty") {
                FooterHint(text = stringResource(R.string.macro_empty))
            }
        }
        items(macros, key = { it.id }) { macro ->
            val popupAnchor = rememberGlassPopupAnchor()
            var showMenu by remember(macro.id) { mutableStateOf(false) }
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .glassPopupAnchor(anchor = popupAnchor, cornerRadius = 8.dp)
                            .clickable(role = Role.Button) { showMenu = true },
                    ) {
                        Text(
                            text = macro.name,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.glassPopupAnchorContent(popupAnchor),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(
                                    if (macro.kind == MacroKind.RAPID) R.string.rapid_badge
                                    else R.string.macro_badge,
                                ),
                                fontSize = 10.sp,
                                color = MiuixTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.macro_steps_short, macro.steps.size),
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                            )
                        }
                    }
                    Switch(
                        checked = replayFabMacroId == macro.id,
                        onCheckedChange = { checked ->
                            val target = if (checked) macro.id else null
                            MacroStore.setReplayFabMacro(context, target)
                            MacroReplayFab.sync(context, target)
                        },
                    )
                }
            }
            TopLayer {
                GlassTransformPopup(
                    show = showMenu,
                    onDismissRequest = { showMenu = false },
                    anchor = popupAnchor,
                    backdrop = currentGlassOverlayBackdrop(),
                    anchorContent = {
                        Text(
                            text = macro.name,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                ) {
                    GlassPopupItem(
                        text = stringResource(R.string.macro_edit),
                        icon = rememberSymbolVector(MiuixIcons.Symbol.Edit),
                        onClick = {
                            showMenu = false
                            editingMacro = macro
                        },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(
                            horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                            vertical = GlassPopupDefaults.DividerPaddingVertical,
                        ),
                        thickness = GlassPopupDefaults.DividerThickness,
                    )
                    GlassPopupItem(
                        text = stringResource(R.string.macro_delete),
                        icon = rememberSymbolVector(MiuixIcons.Symbol.Delete),
                        contentColor = MiuixTheme.colorScheme.error,
                        onClick = {
                            showMenu = false
                            MacroStore.delete(context, macro.id)
                            MacroReplayFab.sync(context, MacroStore.replayFabMacroId.value)
                        },
                    )
                }
            }
        }
    }
}
