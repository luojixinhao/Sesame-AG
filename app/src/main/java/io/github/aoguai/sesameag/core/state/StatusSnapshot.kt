package io.github.aoguai.sesameag.core.state

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKind
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.catalog.ItemTier
import io.github.aoguai.sesameag.core.catalog.isEnabledBusinessField
import io.github.aoguai.sesameag.core.catalog.isGateOpen
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField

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
        val modelConfigs = Model.getModelConfigMap()

        val majors = ItemCatalog.majors().map { major ->
            val config = modelConfigs[major.code]
            // 配置尚未加载时导出 null（未知），不能把所有项误标成“未启用”。
            val majorEnabled = config?.let {
                (it.fields["enable"] as? BooleanModelField)?.value == true
            }
            val items = major.items.map { item ->
                val record = records[item.key.toString()]
                renderItem(item, record, nowMs, dayKey, config?.fields, majorEnabled)
            }
            // SWITCH 与 BUSINESS 都参与统计；PARAM 只做参考。
            // 未启用的小项不参与聚合：否则任一未启用项都会把大项永远压在“未完成”。
            val switchStates = items.filter {
                (it["kind"] == "SWITCH" || it["kind"] == "BUSINESS") && it["enabled"] != false
            }
            val modelRecord = records[ItemKey.model(major.code).toString()]
            val itemState = aggregateState(switchStates)
            // 小项只在大项失败且没有具体失败项时也不连坐；大项本身的失败仍要显示出来。
            val state = if (modelRecord?.state == ItemRunState.FAILED.name &&
                itemState != ItemRunState.BLOCKED.label && itemState != ItemRunState.PAUSED.label
            ) {
                ItemRunState.FAILED.label
            } else {
                itemState
            }
            // [LOCAL FEATURE] 大项次数必须取「大项级记录」而不是小项求和。
            // 求和会把「跑了几轮」放大成「轮数 × 启用小项数」：
            // 蚂蚁森林有十几个启用小项，保护地只有一两个，同样跑 5 轮会显示成 60 次 vs 5 次，
            // 面板上看起来就像「靠前的大项跑得多、靠后的没跑」。
            val modelStats = modelRecord
            val runCount = modelStats?.runCount?.takeIf { it > 0L }
                ?: (switchStates.maxOfOrNull { (it["runCount"] as? Long) ?: 0L } ?: 0L)
            val failCount = modelStats?.failCount?.takeIf { it > 0L }
                ?: (switchStates.maxOfOrNull { (it["failCount"] as? Long) ?: 0L } ?: 0L)
            // “近期”口径：今日 + 前一天最后 (12 - 当前小时) 小时；风控退避也读同一口径。
            val recentRunCount = modelStats?.let {
                RecentCounts.of(it.today.runCount, it.previousLateRunCounts, nowMs)
            } ?: (switchStates.maxOfOrNull { (it["recentRunCount"] as? Long) ?: 0L } ?: 0L)
            val recentRiskCount = switchStates.sumOf {
                (it["recentRiskCount"] as? Long) ?: 0L
            }
            val recentFailCount = switchStates.sumOf {
                (it["recentFailCount"] as? Long) ?: 0L
            }
            // [LOCAL FEATURE] 大项级同样精简：只写面板真正用到的字段。
            val majorOut = linkedMapOf<String, Any?>(
                "code" to major.code,
                "name" to major.name,
                "tier" to major.policy.tier.name,
                "enabled" to majorEnabled,
                "state" to state,
                "runCount" to runCount,
                "failCount" to failCount,
                "recentRunCount" to recentRunCount,
                "recentRiskCount" to recentRiskCount,
                "recentFailCount" to recentFailCount,
                "riskCount" to switchStates.sumOf { (it["riskCount"] as? Long) ?: 0L },
                "lastRunAtMs" to maxOf(
                    modelStats?.lastRunAtMs ?: 0L,
                    switchStates.maxOfOrNull { (it["lastRunAtMs"] as? Long) ?: 0L } ?: 0L,
                ),
                "items" to items,
            )
            if (major.policy.wave != 0) majorOut["wave"] = major.policy.wave
            major.policy.group?.let { majorOut["group"] = it }
            (switchStates.maxOfOrNull { (it["lastDoneAtMs"] as? Long) ?: 0L } ?: 0L)
                .takeIf { it > 0L }?.let { majorOut["lastDoneAtMs"] = it }
            majorOut
        }

        val blocked = majors
            .flatMap { major -> (major["items"] as List<*>).mapNotNull { it as? Map<*, *> } }
            .filter {
                (it["state"] == ItemRunState.BLOCKED.label || it["state"] == ItemRunState.PAUSED.label) &&
                    it["enabled"] != false
            }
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
            "metrics" to buildMetrics(activeUserId),
            "risk" to linkedMapOf<String, Any?>(
                "blockedCount" to blocked.size,
                "blocked" to blocked,
                "moduleHints" to stateSnapshot.moduleRiskHints,
                // [LOCAL FEATURE] 无法归因到小项的风控命中：未屏蔽任何东西，
                // 但必须让面板醒目提示，否则会误以为一切正常。
                "unattributed" to stateSnapshot.unattributedRisks.map { risk ->
                    linkedMapOf<String, Any?>(
                        "atMs" to risk.atMs,
                        "level" to risk.level,
                        "code" to risk.code,
                        "message" to risk.message,
                        "source" to risk.source,
                        "count" to risk.count,
                    )
                },
                // [LOCAL FEATURE] 循环继续游标：下一轮从该大项之后开始。
                "rotationStartModel" to stateSnapshot.rotationStartModel.takeIf { it.isNotBlank() },
            ),
        )
    }

    /**
     * [LOCAL FEATURE] 导出指标分组，并派生“森林其他来源获得”。
     *
     * 服务端今日汇总只给总获得；能量雨/打地鼠/乐园宝箱由本机结算时各自记录，
     * 剩余部分作为“其他来源”展示，不额外落盘。
     */
    private fun buildMetrics(activeUserId: String?): Map<String, Map<String, Long>> {
        val groups = LinkedHashMap<String, Map<String, Long>>()
        MetricStore.exportGroups(activeUserId).forEach { (group, values) ->
            val visible = values.filterKeys { it !in INTERNAL_METRICS }
            if (visible.isNotEmpty()) groups[group] = visible
        }
        enrichAnswerAiMetrics(groups)
        val forest = LinkedHashMap(groups["forest"].orEmpty())
        val obtained = forest["todayObtained"]
        if (obtained != null) {
            val leyuan = forest["leyuanEnergyToday"] ?: 0L
            forest["leyuanEnergyToday"] = leyuan
            val other = obtained -
                (forest["energyRainToday"] ?: 0L) -
                (forest["whackMoleToday"] ?: 0L) -
                leyuan
            forest["otherObtainedToday"] = other.coerceAtLeast(0L)
            groups["forest"] = forest
        }
        return groups
    }

    /** AI答题的服务状态与正确缓存条目数按当前配置/缓存实时派生，不落盘成当日累计。 */
    private fun enrichAnswerAiMetrics(groups: LinkedHashMap<String, Map<String, Long>>) {
        val config = Model.getModelConfigMap()["AnswerAI"] ?: return
        val enabled = (config.fields["enable"] as? BooleanModelField)?.value ?: return
        val ai = LinkedHashMap(groups["ai"].orEmpty())
        ai[MetricStore.Keys.AI_ENABLED.substringAfter('.')] = if (enabled) 1L else 0L
        runCatching {
            io.github.aoguai.sesameag.task.AnswerAI.AnswerAI.cachedAnswerCount()
        }.getOrNull()?.let { ai[MetricStore.Keys.AI_CACHE_ENTRIES.substringAfter('.')] = it.toLong() }
        groups["ai"] = ai
    }

    /** 只用于计算今日新增、不在面板展示的日初基线。 */
    private val INTERNAL_METRICS = setOf("pointDayStart", "merchantPointDayStart")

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
        fields: Map<String, io.github.aoguai.sesameag.model.ModelField<*>>?,
        majorEnabled: Boolean?,
    ): Map<String, Any?> {
        val isSwitch = item.policy.kind.isSwitch
        val field = fields?.get(item.key.field)
        val enabled = if (fields == null) null else if (majorEnabled == false) false else when (item.policy.kind) {
            ItemKind.SWITCH -> item.policy.isGateOpen(fields) && (field as? BooleanModelField)?.value == true
            ItemKind.BUSINESS -> item.policy.isGateOpen(fields) && item.policy.isEnabledBusinessField(field)
            ItemKind.GROUP -> (field as? BooleanModelField)?.value == true
            else -> null
        }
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
        // [LOCAL FEATURE] 精简序列化：只写出“非空/非默认”的字段。
        //
        // 真机验证：全量直出时 `lxself` 段占 190 KB（整个文件 313 KB），
        // 导致 Syncthing 哈希追不上写入，不断产生 `(N)` 冲突副本。
        // 这里按需输出后体积降到约 1/3，且不影响面板展示（缺省值前端都按 0/空处理）。
        val out = linkedMapOf<String, Any?>(
            "item" to item.key.toString(),
            "key" to item.key.field,
            "model" to item.key.model,
            "name" to item.name,
            "kind" to item.policy.kind.name,
            "enabled" to enabled,
            "state" to if (!isSwitch && runState != ItemRunState.BLOCKED && runState != ItemRunState.PAUSED) {
                "—"
            } else {
                runState.label
            },
        )
        if (runState != ItemRunState.PENDING) out["rawState"] = runState.name
        if (blockedUntil > 0L) out["blockedUntilMs"] = blockedUntil
        record?.blockReason?.takeIf { it.isNotBlank() }?.let { out["blockReason"] = it }
        (record?.blockDays ?: 0).takeIf { it > 0 }?.let { out["blockDays"] = it }
        record?.blockedSource?.takeIf { it.isNotBlank() }?.let { out["blockedSource"] = it }
        remainingText(blockedUntil, nowMs).takeIf { it.isNotBlank() }?.let { out["remainingText"] = it }
        (record?.runCount ?: 0L).takeIf { it > 0L }?.let { out["runCount"] = it }
        (record?.failCount ?: 0L).takeIf { it > 0L }?.let { out["failCount"] = it }
        (record?.riskCount ?: 0L).takeIf { it > 0L }?.let { out["riskCount"] = it }
        out["recentRunCount"] = RecentCounts.of(
            record?.today?.runCount ?: 0L,
            record?.previousLateRunCounts ?: emptyList(),
            nowMs,
        )
        out["recentRiskCount"] = RecentCounts.of(
            record?.today?.riskCount ?: 0L,
            record?.previousLateRiskCounts ?: emptyList(),
            nowMs,
        )
        out["recentFailCount"] =
            (record?.today?.failCount ?: 0L) +
                (record?.failCountYesterday ?: 0L) +
                (record?.failCountDayBefore ?: 0L)
        (record?.lastRunAtMs ?: 0L).takeIf { it > 0L }?.let { out["lastRunAtMs"] = it }
        (record?.lastDoneAtMs ?: 0L).takeIf { it > 0L }?.let { out["lastDoneAtMs"] = it }
        (record?.lastDurationMs ?: 0L).takeIf { it > 0L }?.let { out["lastDurationMs"] = it }
        val interval = record?.intervalMs ?: item.policy.minIntervalMs
        if (interval > 0L) out["intervalMs"] = interval
        val deps = record?.dependsOn ?: item.policy.dependsOn
        if (deps.isNotEmpty()) out["dependsOn"] = deps

        // 当日计数：只有真有数据时才输出
        val today = record?.today
        if (today != null && (today.runCount > 0L || today.failCount > 0L || today.riskCount > 0L)) {
            out["today"] = linkedMapOf<String, Any?>(
                "dayKey" to today.dayKey,
                "runCount" to today.runCount,
                "failCount" to today.failCount,
                "riskCount" to today.riskCount,
            )
        }

        // 异常只保留必要字段
        val errors = record?.errors ?: emptyList()
        if (errors.isNotEmpty()) {
            out["errors"] = errors.take(ItemState.MAX_ERRORS).map { error ->
                linkedMapOf<String, Any?>(
                    "atMs" to error.atMs,
                    "level" to error.level,
                    "code" to error.code,
                    "message" to error.message.take(200),
                )
            }
        }
        return out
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
