package io.github.aoguai.sesameag.ui.screen.card

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.aoguai.sesameag.BuildConfig
import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.ui.compose.CommonAlertDialog
import io.github.aoguai.sesameag.ui.extension.openUrl
import io.github.aoguai.sesameag.ui.permissions.PermissionHealthSnapshot
import io.github.aoguai.sesameag.ui.permissions.PermissionRequirement
import io.github.aoguai.sesameag.ui.screen.components.DelayedLoadingIndicator
import io.github.aoguai.sesameag.ui.viewmodel.MainViewModel
import io.github.aoguai.sesameag.util.ModuleStatus.MIN_SUPPORTED_LIBXPOSED_API

@Composable
fun ModuleStatusCard(
    status: MainViewModel.ModuleStatus,
    permissionHealth: PermissionHealthSnapshot,
    hasActiveUser: Boolean,
    onExternalNavigation: () -> Unit,
    onDialogVisibilityChange: (Boolean) -> Unit,
    isLegalAccepted: Boolean,
    isSavingLegalAcceptance: Boolean,
    onRefresh: () -> Unit,
    onLegalAcceptedChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var showActivationSteps by rememberSaveable { mutableStateOf(false) }
    val canConfirmLegal = (!hasActiveUser ||
        permissionHealth.item(PermissionRequirement.MODULE_FILE)?.isGranted == true) &&
        !isSavingLegalAcceptance
    val title = when (status) {
        MainViewModel.ModuleStatus.Loading -> "正在检查模块"
        MainViewModel.ModuleStatus.NotActivated -> "模块未激活"
        is MainViewModel.ModuleStatus.Unsupported -> "请使用受支持的 LSPosed"
        is MainViewModel.ModuleStatus.PrerequisitesMissing -> "模块未激活"
        is MainViewModel.ModuleStatus.Activated -> "模块已激活"
    }
    val blocking = status is MainViewModel.ModuleStatus.NotActivated ||
        status is MainViewModel.ModuleStatus.Unsupported || status is MainViewModel.ModuleStatus.PrerequisitesMissing

    Surface(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "模块状态",
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "重新检查模块")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (status is MainViewModel.ModuleStatus.Loading) {
                    DelayedLoadingIndicator(modifier = Modifier.size(24.dp).semantics { stateDescription = "检查中" })
                } else {
                    Icon(
                        imageVector = if (blocking) Icons.Outlined.Warning else Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = if (blocking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    color = if (blocking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
            // [LOCAL FEATURE] 版本展示追加构建时间标记，便于区分同版本的不同打包。
            Text(
                "版本 ${BuildConfig.VERSION_NAME.removeSuffix("-debug")} (${BuildConfig.VERSION_CODE},${BuildConfig.BUILD_TAG})",
                style = MaterialTheme.typography.bodyMedium,
            )
            // [LOCAL FEATURE] 只读运行状态：当前被风控屏蔽/暂停的功能。
            // 屏蔽只存在于状态文件，不会修改配置，因此这里只做展示，不提供任何开关。
            RiskHoldingSummary()
            when (status) {
                is MainViewModel.ModuleStatus.Activated -> {
                    Text("${status.frameworkName} ${status.frameworkVersion} · API ${status.apiVersion}", style = MaterialTheme.typography.bodySmall)
                }
                is MainViewModel.ModuleStatus.PrerequisitesMissing -> {
                    Text("${status.frameworkName} ${status.frameworkVersion} · API ${status.apiVersion}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        when {
                            !permissionHealth.areRequiredPermissionsGranted -> "必需权限未就绪"
                            isSavingLegalAcceptance -> "正在保存协议确认"
                            !isLegalAccepted -> "请勾选使用协议"
                            else -> "正在确认激活条件"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is MainViewModel.ModuleStatus.Unsupported -> {
                    Text("${status.frameworkName} ${status.frameworkVersion} · API ${status.apiVersion}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        when (status.reason) {
                            MainViewModel.ModuleStatus.UnsupportedReason.API_TOO_LOW -> "请更新至支持 API $MIN_SUPPORTED_LIBXPOSED_API 或更高版本的 LSPosed"
                            MainViewModel.ModuleStatus.UnsupportedReason.NON_LSPOSED -> "请使用 LSPosed"
                        },
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                MainViewModel.ModuleStatus.NotActivated -> Text("等待 LSPosed 连接", style = MaterialTheme.typography.bodyMedium)
                MainViewModel.ModuleStatus.Loading -> Text("正在读取框架信息", style = MaterialTheme.typography.bodyMedium)
            }
            if (status is MainViewModel.ModuleStatus.NotActivated || status is MainViewModel.ModuleStatus.Unsupported) {
                Button(
                    onClick = {
                        if (status is MainViewModel.ModuleStatus.Unsupported) {
                            onExternalNavigation()
                            context.openUrl(General.PROJECT_HOMEPAGE_URL)
                        } else {
                            onDialogVisibilityChange(true)
                            showActivationSteps = true
                        }
                    },
                    enabled = !isSavingLegalAcceptance,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        if (status is MainViewModel.ModuleStatus.Unsupported) "查看安装要求" else "查看激活步骤",
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null)
                }
            }
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = isLegalAccepted,
                        enabled = canConfirmLegal,
                        role = Role.Checkbox,
                        onValueChange = onLegalAcceptedChange,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = isLegalAccepted, onCheckedChange = null, enabled = canConfirmLegal)
                    Text(
                        "我已阅读、理解并接受 LICENSE 与 LEGAL 中的相关说明",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { onExternalNavigation(); context.openUrl("https://github.com/Sesame-AG/Sesame-AG/blob/dev/LICENSE") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("LICENSE") }
                    TextButton(
                        onClick = { onExternalNavigation(); context.openUrl("https://github.com/Sesame-AG/Sesame-AG/blob/dev/LEGAL.md") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("LEGAL") }
                }
            }
        }
    }
    CommonAlertDialog(
        showDialog = showActivationSteps,
        onDismissRequest = {
            showActivationSteps = false
            onDialogVisibilityChange(false)
        },
        onConfirm = onRefresh,
        title = "启用模块",
        text = "LSPosed → 模块 → 芝麻粒 → 启用<br>作用域 → 目标应用",
        confirmText = "重新检查",
        dismissText = "关闭",
    )
}

/**
 * [LOCAL FEATURE] 只读风控状态摘要。
 *
 * 展示当前处于“屏蔽 / 暂停”的功能，让用户在模块首页就能看到：
 * 哪些功能被服务端限制了、限制到什么时候、是什么原因。
 *
 * 注意：这只是展示。屏蔽只写 `lxself-state.json`，配置开关完全不动，
 * 因此这里不提供恢复/解除按钮——到期会自动失效。
 */
@Composable
private fun RiskHoldingSummary() {
    val holdings = remember { mutableStateOf(loadHoldingItems()) }
    LaunchedEffect(Unit) { holdings.value = loadHoldingItems() }
    val items = holdings.value
    if (items.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "当前被限制的功能（只读，配置未修改）",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        items.take(MAX_DISPLAY_HOLDINGS).forEach { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (items.size > MAX_DISPLAY_HOLDINGS) {
            Text(
                "…另有 ${items.size - MAX_DISPLAY_HOLDINGS} 项",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private const val MAX_DISPLAY_HOLDINGS = 6

/** 读取当前账号下处于屏蔽/暂停的小项，转成展示行；任何异常都返回空，不影响首页。 */
private fun loadHoldingItems(): List<String> = runCatching {
    val now = System.currentTimeMillis()
    io.github.aoguai.sesameag.core.state.ItemStateStore.snapshot().items.values
        .mapNotNull { record ->
            val key = io.github.aoguai.sesameag.core.catalog.ItemKey.parse(record.key) ?: return@mapNotNull null
            val label = io.github.aoguai.sesameag.core.catalog.ItemCatalog.item(key)?.name ?: key.toString()
            when {
                record.blockedUntilMs > now -> {
                    val until = io.github.aoguai.sesameag.util.TimeUtil.getCommonDate(record.blockedUntilMs)
                    val reason = record.blockReason.ifBlank { "风控" }
                    "$label：屏蔽至 $until（$reason）"
                }
                record.pausedUntilMs > now -> {
                    val until = io.github.aoguai.sesameag.util.TimeUtil.getCommonDate(record.pausedUntilMs)
                    "$label：暂停至 $until"
                }
                else -> null
            }
        }
        .sorted()
}.getOrDefault(emptyList())
