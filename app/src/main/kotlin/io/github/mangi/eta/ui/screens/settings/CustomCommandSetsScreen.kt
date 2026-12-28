package io.github.mangi.eta.ui.screens.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.ShizukuAccess
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.agent.virtualdisplay.ManualVirtualDisplayGrant
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.Collator
import java.util.Locale

private data class LaunchableApp(
    val packageName: String,
    val appName: String,
    val activityName: String,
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

    val launch: (LaunchableApp) -> Unit = commandLaunch@{ app ->
        if (launchingPackage != null) return@commandLaunch
        if (!RootAccess.isGranted && !ShizukuAccess.isGranted) return@commandLaunch
        launchingPackage = app.packageName
        scope.launch(Dispatchers.IO) {
            AndroidAgentLogger.info(
                "CUSTOM_CMD_SET launch_begin root=${RootAccess.isGranted} " +
                    "shizuku=${ShizukuAccess.isGranted} " +
                    "a11y=${AgentAccessibilityService.current() != null} " +
                    "overlayPerm=${Settings.canDrawOverlays(context)}",
            )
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
                    onBack()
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

    ScaffoldPage(
        title = stringResource(R.string.custom_command_sets_title),
        onBack = onBack,
        overlay = {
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
                        onClick = { selectedApp?.let { launch(it) } },
                    )
                }
            }
        }
    }
}
