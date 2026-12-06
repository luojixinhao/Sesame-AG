package io.github.aoguai.sesameag.core.state

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.catalog.ItemTier
import io.github.aoguai.sesameag.core.guard.RpcPacer

/**
 * [LOCAL FEATURE] 状态快照构建：把目录 + 状态 + 指标整理成 dashboard 可直接消费的结构。
 *
 * 输出约定（schemaVersion = 2）：
 * - `majors[]`：大项 → 小项，含状态、计数、时间、间隔、最近 3 条异常；
 * - `metrics`：业务指标分组（森林能量、商家积分、步数等）；
 * - `risk`：屏蔽清单、模块级受限提示、RPC 预算使用；
 * - `blockedItems`：扁平化的屏蔽列表，便于顶部告警条直接渲染。
 *
 * 不包含任何配置内容；配置由设置页/外部文件管理。
 */
object StatusSnapshot {

    fun build(
        nowMs: Long = System.currentTimeMillis(),
        activeUserId: String? = null,
    ): Map<String, Any?> {
        val dayKey = ItemStateStore.dayKey(nowMs)
        val stateSnapshot = ItemStateStore.snapshot(activeUserId)
        val records = stateSnapshot.items.values.associateBy { it.key }

        val majors = ItemCatalog.majors().map { major ->
            val items = major.items.map { item ->
                val record = records[item.key.toString()]
                renderItem(item, record, nowMs, dayKey)
            }
            val switchStates = items.filter { it["kind"] == "SWITCH" }
            val state = aggregateState(switchStates)
            linkedMapOf<String, Any?>(
                "code" to major.code,
                "name" to major.name,
                "tier" to major.policy.tier.name,
                "wave" to major.policy.wave,
                "group" to major.policy.group,
                "parallel" to major.policy.parallel,
                "dependsOn" to major.policy.dependsOn,
                "state" to state,
                "runCount" to switchStates.sumOf { (it["runCount"] as? Long) ?: 0L },
                "failCount" to switchStates.sumOf { (it["failCount"] as? Long) ?: 0L },
                "riskCount" to switchStates.sumOf { (it["riskCount"] as? Long) ?: 0L },
                "lastRunAtMs" to (switchStates.maxOfOrNull { (it["lastRunAtMs"] as? Long) ?: 0L } ?: 0L),
                "lastDoneAtMs" to (switchStates.maxOfOrNull { (it["lastDoneAtMs"] as? Long) ?: 0L } ?: 0L),
                "items" to items,
            )
        }

        val blocked = majors
            .flatMap { major -> (major["items"] as List<*>).mapNotNull { it as? Map<*, *> } }
            .filter { it["state"] == ItemRunState.BLOCKED.label || it["state"] == ItemRunState.PAUSED.label }
            .map { item ->
                val itemKey = item["item"] as? String ?: ""
                val isModelLevel = itemKey.endsWith("/${ItemKey.MODEL_LEVEL_FIELD}")
                // 大项级占位记录用大项名展示，避免出现「AntSports/*」这种看不清含义的行
                val displayName = when {
                    isModelLevel -> ItemCatalog.major(item["model"] as? String ?: "")
                        ?.name ?: (item["model"] as? String ?: itemKey)
                    else -> item["name"] as? String ?: itemKey
                }
                linkedMapOf<String, Any?>(
                    "item" to itemKey,
                    "name" to displayName,
                    "model" to item["model"],
                    "state" to item["state"],
                    "blockedUntilMs" to item["blockedUntilMs"],
                    "blockReason" to item["blockReason"],
                    "blockDays" to item["blockDays"],
                    "blockedSource" to item["blockedSource"],
                    "remainingText" to item["remainingText"],
                    "modelLevel" to isModelLevel,
                )
            }

        return linkedMapOf(
            "schemaVersion" to 2,
            "generatedAtMs" to nowMs,
            "dayKey" to dayKey,
            // [LOCAL FEATURE] 是否已有执行数据。任务从未跑过时面板应显示“等待首次执行”，
            // 而不是把一堆“未完成”当成真实状态（真机验证时发现过这个误导）。
            "hasRunData" to hasAnyRunData(records, nowMs, dayKey),
            "majors" to majors,
            "metrics" to MetricStore.exportGroups(activeUserId),
            "risk" to linkedMapOf<String, Any?>(
                "blockedCount" to blocked.size,
                "blocked" to blocked,
                "moduleHints" to stateSnapshot.moduleRiskHints,
                "rpcBudget" to RpcPacer.usageSnapshot(),
            ),
        )
    }

    /** 是否存在任何小项执行记录（用于面板区分“没跑过”与“跑了但都未完成”）。 */
    private fun hasAnyRunData(
        records: Map<String, ItemStateStore.ItemStateRecord>,
        nowMs: Long,
        dayKey: String,
    ): Boolean = records.values.any { record ->
        record.runCount > 0L ||
            record.lastRunAtMs > 0L ||
            record.blockedUntilMs > nowMs ||
            record.pausedUntilMs > nowMs ||
            (record.today.dayKey == dayKey && record.today.runCount > 0L)
    }

    private fun renderItem(
        item: ItemCatalog.Item,
        record: ItemStateStore.ItemStateRecord?,
        nowMs: Long,
        dayKey: String,
    ): Map<String, Any?> {
        val isSwitch = item.policy.kind.isSwitch
        val runState = if (record == null) {
            ItemRunState.PENDING
        } else {
            val parsed = runCatching { ItemRunState.valueOf(record.state) }.getOrDefault(ItemRunState.PENDING)
            when {
                record.blockedUntilMs > nowMs -> ItemRunState.BLOCKED
                record.pausedUntilMs > nowMs -> ItemRunState.PAUSED
                item.policy.onceDaily && record.today.dayKey == dayKey && parsed == ItemRunState.DONE ->
                    ItemRunState.DONE
                record.intervalMs > 0L && record.lastRunAtMs > 0L &&
                    nowMs - record.lastRunAtMs < record.intervalMs -> ItemRunState.NOT_DUE
                else -> parsed
            }
        }
        val blockedUntil = record?.blockedUntilMs ?: 0L
        return linkedMapOf<String, Any?>(
            "item" to item.key.toString(),
            "key" to item.key.field,
            "model" to item.key.model,
            "name" to item.name,
            "kind" to item.policy.kind.name,
            "tier" to item.policy.tier.name,
            "state" to if (!isSwitch) "—" else runState.label,
            "rawState" to runState.name,
            "blockedUntilMs" to blockedUntil,
            "blockReason" to (record?.blockReason ?: ""),
            "blockDays" to (record?.blockDays ?: 0),
            "blockedSource" to (record?.blockedSource ?: ""),
            "remainingText" to remainingText(blockedUntil, nowMs),
            "runCount" to (record?.runCount ?: 0L),
            "failCount" to (record?.failCount ?: 0L),
            "riskCount" to (record?.riskCount ?: 0L),
            "lastRunAtMs" to (record?.lastRunAtMs ?: 0L),
            "lastDoneAtMs" to (record?.lastDoneAtMs ?: 0L),
            "lastDurationMs" to (record?.lastDurationMs ?: 0L),
            "intervalMs" to (record?.intervalMs ?: item.policy.minIntervalMs),
            "dependsOn" to (record?.dependsOn ?: item.policy.dependsOn),
            "today" to linkedMapOf<String, Any?>(
                "dayKey" to (record?.today?.dayKey ?: ""),
                "runCount" to (record?.today?.runCount ?: 0L),
                "failCount" to (record?.today?.failCount ?: 0L),
                "riskCount" to (record?.today?.riskCount ?: 0L),
            ),
            "errors" to (record?.errors ?: emptyList<ItemError>()).take(ItemState.MAX_ERRORS).map { error ->
                linkedMapOf<String, Any?>(
                    "atMs" to error.atMs,
                    "level" to error.level,
                    "code" to error.code,
                    "message" to error.message,
                    "rpc" to error.rpc,
                    "source" to error.source,
                )
            },
        )
    }

    /** 大项状态聚合：屏蔽 > 暂停 > 失败 > 完成 > 未到期 > 未完成。 */
    private fun aggregateState(items: List<Map<String, Any?>>): String {
        if (items.isEmpty()) return "—"
        val labels = items.mapNotNull { it["state"] as? String }
        return when {
            labels.any { it == ItemRunState.BLOCKED.label } -> ItemRunState.BLOCKED.label
            labels.any { it == ItemRunState.PAUSED.label } -> ItemRunState.PAUSED.label
            labels.any { it == ItemRunState.FAILED.label } -> ItemRunState.FAILED.label
            labels.isNotEmpty() && labels.all { it == ItemRunState.DONE.label } -> ItemRunState.DONE.label
            labels.any { it == ItemRunState.NOT_DUE.label } -> ItemRunState.NOT_DUE.label
            else -> ItemRunState.PENDING.label
        }
    }

    private fun remainingText(
        untilMs: Long,
        nowMs: Long,
    ): String {
        if (untilMs <= nowMs) return ""
        val remain = untilMs - nowMs
        val days = remain / (24 * 60 * 60 * 1000)
        val hours = (remain % (24 * 60 * 60 * 1000)) / (60 * 60 * 1000)
        val minutes = (remain % (60 * 60 * 1000)) / (60 * 1000)
        return when {
            days > 0 -> "${days}天${hours}小时"
            hours > 0 -> "${hours}小时${minutes}分"
            else -> "${minutes}分"
        }
    }

    /** 用于诊断日志：大项数量与屏蔽数量。 */
    fun summary(
        nowMs: Long = System.currentTimeMillis(),
        activeUserId: String? = null,
    ): String {
        val snapshot = build(nowMs, activeUserId)
        val majors = snapshot["majors"] as List<*>
        val risk = snapshot["risk"] as Map<*, *>
        return "大项=${majors.size} 屏蔽=${risk["blockedCount"]}"
    }
}
