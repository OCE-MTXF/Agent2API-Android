package com.agent2api.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agent2api.core.KeyBatchDimension
import com.agent2api.core.KeyBatchDraft
import com.agent2api.core.KeyBatchExecutionPlan
import com.agent2api.core.KeyBatchExpiryDraft
import com.agent2api.core.KeyBatchExpiryOp
import com.agent2api.core.KeyBatchExtendUnit
import com.agent2api.core.KeyBatchMaxConcurrentDraft
import com.agent2api.core.KeyBatchPeriodDraft
import com.agent2api.core.KeyBatchScopeDraft
import com.agent2api.core.KeyBatchScopeOp
import com.agent2api.core.KeyBatchTokenUnit
import com.agent2api.core.KeyBatchUsageDraft
import com.agent2api.core.KeyBatchUsageMode
import com.agent2api.core.ListMode
import com.agent2api.core.buildKeyBatchExecutionPlan
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.ApiKeyRecord
import kotlinx.coroutines.launch

private data class ScopeUi(
    val op: KeyBatchScopeOp = KeyBatchScopeOp.Keep,
    val mode: ListMode = ListMode.Allow,
    val text: String = "",
)

private data class UsageUi(
    val mode: KeyBatchUsageMode = KeyBatchUsageMode.Keep,
    val unit: KeyBatchTokenUnit = KeyBatchTokenUnit.Wan,
    val daily: String = "",
    val weekly: String = "",
    val monthly: String = "",
    val total: String = "",
)

private data class BatchUi(
    val expiryOp: KeyBatchExpiryOp = KeyBatchExpiryOp.Keep,
    val expiryText: String = "",
    val extendAmount: String = "7",
    val extendUnit: KeyBatchExtendUnit = KeyBatchExtendUnit.Days,
    val providers: ScopeUi = ScopeUi(),
    val accounts: ScopeUi = ScopeUi(),
    val routingGroups: ScopeUi = ScopeUi(),
    val models: ScopeUi = ScopeUi(),
    val maxDirty: Boolean = false,
    val maxText: String = "",
    val usage: UsageUi = UsageUi(),
) {
    fun toDraft(): KeyBatchDraft = KeyBatchDraft(
        expiry = KeyBatchExpiryDraft(
            op = expiryOp,
            overwriteInput = expiryText,
            extendAmount = extendAmount,
            extendUnit = extendUnit,
        ),
        providers = providers.toDraft(),
        accounts = accounts.toDraft(),
        routingGroups = routingGroups.toDraft(),
        models = models.toDraft(),
        maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = maxDirty, input = maxText),
        usageLimit = KeyBatchUsageDraft(
            mode = usage.mode,
            daily = usage.period(usage.daily),
            weekly = usage.period(usage.weekly),
            monthly = usage.period(usage.monthly),
            total = usage.period(usage.total),
        ),
    )
}

private fun ScopeUi.toDraft(): KeyBatchScopeDraft = KeyBatchScopeDraft(
    op = op,
    // Add/Remove 在上游强制落到白名单；模式选择只对 Overwrite 有意义。
    listMode = if (op == KeyBatchScopeOp.Overwrite) mode else ListMode.Allow,
    values = splitValues(text),
)

private fun UsageUi.period(amount: String): KeyBatchPeriodDraft =
    KeyBatchPeriodDraft(amount = amount, unit = if (mode == KeyBatchUsageMode.Tokens) unit else KeyBatchTokenUnit.Unit)

private fun splitValues(raw: String): List<String> =
    raw.split(',', '，', ';', '；', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

private fun scopeTitle(dim: KeyBatchDimension): String = when (dim) {
    KeyBatchDimension.Providers -> "Provider 名单"
    KeyBatchDimension.Accounts -> "账号名单"
    KeyBatchDimension.RoutingGroups -> "会话路由组名单"
    KeyBatchDimension.Models -> "对外模型名单"
}

private fun modeLabel(mode: ListMode): String = if (mode == ListMode.Deny) "黑名单" else "白名单"

private fun scopeOpLabel(op: KeyBatchScopeOp): String = when (op) {
    KeyBatchScopeOp.Keep -> "不改变"
    KeyBatchScopeOp.Overwrite -> "覆盖"
    KeyBatchScopeOp.Add -> "追加"
    KeyBatchScopeOp.Remove -> "移除"
}

/** 批量编辑网关 Key 的配置。所有校验和落库补丁都复用 `KeyBatchEdit`，本对话框只收集草稿。 */
@Composable
fun KeysBatchDialog(
    targets: List<ApiKeyRecord>,
    storage: GatewayStorage,
    onDismiss: () -> Unit,
    onApplied: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var ui by remember { mutableStateOf(BatchUi()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val entries = remember(targets) { targets.map(storage::keyScopeEntry) }
    val draft = ui.toDraft()
    val preview = remember(entries, draft) { buildKeyBatchExecutionPlan(entries, draft, System.currentTimeMillis()) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("批量编辑 ${targets.size} 把 Key") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "只修改下面明确选择过的项目；未选择「不改变」的字段保持原值。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text("有效期", style = MaterialTheme.typography.titleSmall)
                ChoiceRow(
                    options = listOf(KeyBatchExpiryOp.Keep, KeyBatchExpiryOp.Overwrite, KeyBatchExpiryOp.Extend),
                    selected = ui.expiryOp,
                    label = {
                        when (it) {
                            KeyBatchExpiryOp.Keep -> "不改变"
                            KeyBatchExpiryOp.Overwrite -> "设为指定时间"
                            KeyBatchExpiryOp.Extend -> "顺延"
                        }
                    },
                    onSelect = { value -> ui = ui.copy(expiryOp = value) },
                )
                if (ui.expiryOp == KeyBatchExpiryOp.Overwrite) {
                    OutlinedTextField(
                        value = ui.expiryText,
                        onValueChange = { ui = ui.copy(expiryText = it) },
                        label = { Text("新到期时间（本地时间，例 2026-12-31T23:59，留空=永久）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (ui.expiryOp == KeyBatchExpiryOp.Extend) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ChoiceRow(
                            options = listOf(KeyBatchExtendUnit.Days, KeyBatchExtendUnit.Hours),
                            selected = ui.extendUnit,
                            label = { if (it == KeyBatchExtendUnit.Days) "天" else "小时" },
                            onSelect = { value -> ui = ui.copy(extendUnit = value) },
                        )
                        OutlinedTextField(
                            value = ui.extendAmount,
                            onValueChange = { ui = ui.copy(extendAmount = it) },
                            label = { Text("数量") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                ScopeEditor(KeyBatchDimension.Providers, ui.providers) { ui = ui.copy(providers = it) }
                ScopeEditor(KeyBatchDimension.Accounts, ui.accounts) { ui = ui.copy(accounts = it) }
                ScopeEditor(KeyBatchDimension.RoutingGroups, ui.routingGroups) { ui = ui.copy(routingGroups = it) }
                ScopeEditor(KeyBatchDimension.Models, ui.models) { ui = ui.copy(models = it) }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ChoiceRow(
                        options = listOf(false, true),
                        selected = ui.maxDirty,
                        label = { if (it) "修改最大并发" else "不改并发" },
                        onSelect = { value -> ui = ui.copy(maxDirty = value) },
                    )
                }
                if (ui.maxDirty) {
                    OutlinedTextField(
                        value = ui.maxText,
                        onValueChange = { ui = ui.copy(maxText = it) },
                        label = { Text("最大并发（1–10000，0 或留空=不限制）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Text("用量限额", style = MaterialTheme.typography.titleSmall)
                ChoiceRow(
                    options = listOf(
                        KeyBatchUsageMode.Keep,
                        KeyBatchUsageMode.None,
                        KeyBatchUsageMode.Tokens,
                        KeyBatchUsageMode.Requests,
                    ),
                    selected = ui.usage.mode,
                    label = {
                        when (it) {
                            KeyBatchUsageMode.Keep -> "不改变"
                            KeyBatchUsageMode.None -> "不限制"
                            KeyBatchUsageMode.Tokens -> "按 tokens"
                            KeyBatchUsageMode.Requests -> "按请求次数"
                        }
                    },
                    onSelect = { value -> ui = ui.copy(usage = ui.usage.copy(mode = value)) },
                )
                if (ui.usage.mode == KeyBatchUsageMode.Tokens) {
                    ChoiceRow(
                        options = KeyBatchTokenUnit.entries,
                        selected = ui.usage.unit,
                        label = { unit ->
                            when (unit) {
                                KeyBatchTokenUnit.Unit -> "个"
                                KeyBatchTokenUnit.Wan -> "万"
                                KeyBatchTokenUnit.Yi -> "亿"
                            }
                        },
                        onSelect = { value -> ui = ui.copy(usage = ui.usage.copy(unit = value)) },
                    )
                }
                if (ui.usage.mode == KeyBatchUsageMode.Tokens || ui.usage.mode == KeyBatchUsageMode.Requests) {
                    UsageFields(ui.usage) { ui = ui.copy(usage = it) }
                }

                when (preview) {
                    is KeyBatchExecutionPlan.Rejected -> Text(
                        preview.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    is KeyBatchExecutionPlan.Ready -> Text(
                        "将更新 ${preview.operations.size} 把 Key，另有 ${preview.skippedKeysCount} 把无需改动。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && preview is KeyBatchExecutionPlan.Ready,
                onClick = {
                    scope.launch {
                        saving = true
                        runCatching { storage.applyKeyBatch(targets, ui.toDraft(), System.currentTimeMillis()) }
                            .onSuccess { result ->
                                when (result) {
                                    is KeyBatchExecutionPlan.Ready -> onApplied()
                                    is KeyBatchExecutionPlan.Rejected -> error = result.error
                                }
                            }
                            .onFailure { error = "保存失败：${it.message ?: it.javaClass.simpleName}" }
                        saving = false
                    }
                },
            ) { Text(if (saving) "保存中…" else "应用") }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun ScopeEditor(dim: KeyBatchDimension, value: ScopeUi, onChange: (ScopeUi) -> Unit) {
    Text(scopeTitle(dim), style = MaterialTheme.typography.titleSmall)
    ChoiceRow(
        options = KeyBatchScopeOp.entries,
        selected = value.op,
        label = { scopeOpLabel(it) },
        onSelect = { onChange(value.copy(op = it)) },
    )
    if (value.op == KeyBatchScopeOp.Overwrite) {
        ChoiceRow(
            options = listOf(ListMode.Allow, ListMode.Deny),
            selected = value.mode,
            label = { modeLabel(it) },
            onSelect = { onChange(value.copy(mode = it)) },
        )
    }
    if (value.op != KeyBatchScopeOp.Keep) {
        OutlinedTextField(
            value = value.text,
            onValueChange = { onChange(value.copy(text = it)) },
            label = { Text(if (value.op == KeyBatchScopeOp.Overwrite) "名单值（逗号分隔；覆盖时留空=不限制）" else "名单值（逗号分隔）") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun UsageFields(usage: UsageUi, onChange: (UsageUi) -> Unit) {
    OutlinedTextField(
        value = usage.daily,
        onValueChange = { onChange(usage.copy(daily = it)) },
        label = { Text("每日上限（留空=不限）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = usage.weekly,
        onValueChange = { onChange(usage.copy(weekly = it)) },
        label = { Text("每周上限（留空=不限）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = usage.monthly,
        onValueChange = { onChange(usage.copy(monthly = it)) },
        label = { Text("每月上限（留空=不限）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = usage.total,
        onValueChange = { onChange(usage.copy(total = it)) },
        label = { Text("累计总量上限（留空=不限）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun <T> ChoiceRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            if (option == selected) {
                Button(onClick = {}) { Text(label(option)) }
            } else {
                TextButton(onClick = { onSelect(option) }) { Text(label(option)) }
            }
        }
    }
}
