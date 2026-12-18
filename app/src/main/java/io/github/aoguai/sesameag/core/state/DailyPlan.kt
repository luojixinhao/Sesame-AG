package io.github.aoguai.sesameag.core.state

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.catalog.ItemKind
import io.github.aoguai.sesameag.core.catalog.isEnabledBusinessField
import io.github.aoguai.sesameag.core.catalog.isGateOpen
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import java.util.Calendar

/** [LOCAL FEATURE] 当日调度模式。 */
enum class RunMode {
    FULL,
    RETRY,
    WINDOW,
    CATCH_UP,
    CLOSE,
}

/**
 * [LOCAL FEATURE] 从计划/时间推导调度模式，纯函数便于单测。
 *
 * 日结发生在**次日凌晨**（默认 00:10），结算的是上一天：
 * 23:50 仍可能在跑任务，把日界放在 23:00 会把当晚的完成情况误判成未完成。
 */
object DailyPlanPolicy {
    private const val CATCH_UP_GAP_MS = 2 * 60 * 60 * 1000L

    fun decide(
        plan: DailyPlan,
        nowMs: Long,
        energyWindow: Boolean,
    ): RunMode {
        // 计划里的 deadline 已经是「次日结算点」，到点即结算上一天。
        if (plan.deadlineAtMs > 0L && nowMs >= plan.deadlineAtMs) return RunMode.CLOSE
        if (energyWindow) return RunMode.WINDOW
        if (plan.fullRunAtMs <= 0L) return RunMode.FULL
        if (plan.mustDoneIncomplete().isNotEmpty() &&
            nowMs - plan.fullRunAtMs >= CATCH_UP_GAP_MS
        ) {
            return RunMode.CATCH_UP
        }
        return RunMode.RETRY
    }
}

/** [LOCAL FEATURE] 计划项状态。 */
enum class PlanItemState {
    PENDING,
    DONE,
    DEFERRED,
    BLOCKED,
    SKIPPED,
    FAILED,
}

/** [LOCAL FEATURE] 一个待执行小项的计划快照。 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PlanItem(
    val key: String = "",
    val model: String = "",
    val completionKind: CompletionKind = CompletionKind.SHOULD_DO,
    /** 数值越小越先执行。 */
    val priority: Int = Int.MAX_VALUE,
    val deadlineAtMs: Long = 0L,
    val timeWindow: String = "",
    val dependsOn: List<String> = emptyList(),
    val state: PlanItemState = PlanItemState.PENDING,
    val attemptCount: Long = 0L,
    val nextEligibleAtMs: Long = 0L,
    val lastErrorCode: String = "",
    val updatedAtMs: Long = 0L,
)

/**
 * [LOCAL FEATURE] 当日执行计划。
 *
 * 计划只描述“今天还要做什么”，执行结果仍以 [ItemStateStore] 为准；
 * 进程重启后按状态文件对账，不重复已完成项。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DailyPlan(
    val schemaVersion: Int = SCHEMA_VERSION,
    val dayKey: String = "",
    val sessionEpoch: Long = 0L,
    val generatedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    /** 当天首次 FULL 执行开始时间；0 表示今天还没跑过 FULL。 */
    val fullRunAtMs: Long = 0L,
    val deadlineAtMs: Long = 0L,
    val items: MutableMap<String, PlanItem> = LinkedHashMap(),
) {
    /** 仍需继续尝试的项。 */
    fun remainingItems(): List<PlanItem> =
        items.values.filter {
            it.state == PlanItemState.PENDING ||
                it.state == PlanItemState.DEFERRED ||
                it.state == PlanItemState.FAILED
        }

    /** 未完成的 MUST_DONE。 */
    fun mustDoneIncomplete(): List<PlanItem> =
        items.values.filter {
            it.completionKind == CompletionKind.MUST_DONE &&
                it.state != PlanItemState.DONE &&
                it.state != PlanItemState.SKIPPED
        }

    fun countsByKind(): Map<CompletionKind, Int> =
        CompletionKind.entries.associateWith { kind ->
            items.values.count { it.completionKind == kind }
        }

    fun completedCount(): Int = items.values.count { it.state == PlanItemState.DONE }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * [LOCAL FEATURE] DailyPlan 生成与持久化。
 *
 * 文件位置：`config/<账号>/lxself-plan.json`，与状态文件分离。
 */
object DailyPlanStore {
    const val FILE_NAME = "lxself-plan.json"
    const val TAG = "DailyPlan"

    /** 模型基类总开关的字段代码（[io.github.aoguai.sesameag.model.Model.enableField]）。 */
    private const val MASTER_SWITCH_FIELD = "enable"

    private val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun ownerKey(userId: String? = null): String =
        (userId ?: io.github.aoguai.sesameag.util.maps.UserMap.currentUid)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "default"

    private fun planFile(owner: String): java.io.File {
        val dir = io.github.aoguai.sesameag.util.Files.CONFIG_DIR
        return if (owner == "default") {
            io.github.aoguai.sesameag.util.Files.child(dir, FILE_NAME)
        } else {
            io.github.aoguai.sesameag.util.Files.child(
                io.github.aoguai.sesameag.util.Files.child(dir, owner),
                FILE_NAME,
            )
        }
    }

    @JvmStatic
    fun load(userId: String? = null): DailyPlan? = synchronized(this) {
        val owner = ownerKey(userId)
        runCatching {
            val file = planFile(owner)
            if (!file.exists() || file.length() <= 0L) return@synchronized null
            mapper.readValue(io.github.aoguai.sesameag.util.Files.readText(file), DailyPlan::class.java)
        }.getOrElse {
            io.github.aoguai.sesameag.util.Log.printStackTrace(TAG, "读取每日计划失败", it)
            null
        }
    }

    @JvmStatic
    fun save(
        plan: DailyPlan,
        userId: String? = null,
    ): Boolean = synchronized(this) {
        runCatching {
            val owner = ownerKey(userId)
            val json = mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(plan.copy(updatedAtMs = System.currentTimeMillis()))
            io.github.aoguai.sesameag.util.Files.writeAtomically(json, planFile(owner))
        }.getOrElse {
            io.github.aoguai.sesameag.util.Log.printStackTrace(TAG, "保存每日计划失败", it)
            false
        }
    }

    /**
     * 确保当天计划存在；同一天且同一会话直接复用，否则从当前状态重建。
     */
    @JvmStatic
    fun ensureForToday(
        userId: String? = null,
        sessionEpoch: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyPlan = synchronized(this) {
        val today = ItemStateStore.dayKey(nowMs)
        val existing = load(userId)
        // [LOCAL FEATURE] 跨天结算：旧计划属于上一天时先补日结再重建。
        // 结算发生在次日第一次运行/刷新，不依赖 23:00 的固定时刻。
        if (existing != null && existing.dayKey.isNotBlank() && existing.dayKey != today) {
            runCatching { DailyCloseStore.record(DailyCloseStore.reportOf(existing, nowMs), userId) }
                .onFailure { io.github.aoguai.sesameag.util.Log.printStackTrace(TAG, "结算上一天失败", it) }
        }
        val plan = if (existing != null && existing.dayKey == today && existing.sessionEpoch == sessionEpoch) {
            refresh(existing, nowMs)
        } else {
            build(userId, sessionEpoch, nowMs)
        }
        save(plan, userId)
        plan
    }

    /**
     * [LOCAL FEATURE] 结算并落盘当天计划。
     *
     * CLOSE 模式调用：此时已经跨过次日日界，必须把当天结论固化，
     * 之后的日报直接读 `lxself-close.json`，不依赖计划文件还在。
     */
    @JvmStatic
    fun settle(
        plan: DailyPlan,
        userId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyCloseReport {
        val report = DailyCloseStore.reportOf(plan, nowMs)
        DailyCloseStore.record(report, userId)
        return report
    }

    /** 标记当天已经跑过 FULL；后续调度转为 RETRY/CATCH_UP。 */
    @JvmStatic
    fun markFullRun(
        plan: DailyPlan,
        userId: String? = null,
    ): DailyPlan {
        if (plan.fullRunAtMs > 0L) return plan
        val updated = plan.copy(fullRunAtMs = System.currentTimeMillis())
        save(updated, userId)
        return updated
    }

    /** 从当前状态刷新计划项，保留已完成/跳过。 */
    @JvmStatic
    fun refresh(
        plan: DailyPlan,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyPlan {
        val updated = LinkedHashMap<String, PlanItem>(plan.items.size)
        plan.items.forEach { (key, item) ->
            val parsed = ItemKey.parse(key) ?: return@forEach
            // 大项总开关不是可执行小项：旧计划里可能残留，刷新时直接丢弃。
            if (parsed.field == MASTER_SWITCH_FIELD) return@forEach
            val state = ItemStateStore.recordOf(parsed)
            updated[key] = if (state == null) {
                item
            } else {
                item.copy(
                    state = planStateOf(state, nowMs),
                    attemptCount = state.attemptCountToday,
                    nextEligibleAtMs = state.nextEligibleAtMs,
                    lastErrorCode = state.errors.firstOrNull()?.code.orEmpty(),
                    updatedAtMs = nowMs,
                )
            }
        }
        return plan.copy(items = updated, updatedAtMs = nowMs)
    }

    /** 从当前配置/目录/状态生成当天计划。 */
    @JvmStatic
    fun build(
        userId: String? = null,
        sessionEpoch: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyPlan {
        val today = ItemStateStore.dayKey(nowMs)
        val deadline = deadlineAtMs(nowMs)
        val models = Model.getModelConfigMap()
        val items = LinkedHashMap<String, PlanItem>()

        ItemCatalog.majors().forEach { major ->
            val config = models[major.code] ?: return@forEach
            val modelEnabled = (config.fields["enable"] as? BooleanModelField)?.value == true
            if (!modelEnabled) return@forEach
            val majorWave = major.policy.wave

            major.items.filter { it.isSwitch }.forEach { item ->
                // 大项总开关（enable）不是可执行小项：是否启用已在上面判定。
                // 放进计划会产生永远无法完成的条目——AnswerAI 这类只提供服务的模块
                // 不参与任务轮，enable 永远拿不到执行记录，面板会一直显示「未完成」。
                if (item.key.field == MASTER_SWITCH_FIELD) return@forEach
                val field = config.fields[item.key.field]
                if (!item.policy.isGateOpen(config.fields)) return@forEach
                val enabled = when (item.policy.kind) {
                    ItemKind.SWITCH -> (field as? BooleanModelField)?.value == true
                    ItemKind.BUSINESS -> item.policy.isEnabledBusinessField(field)
                    else -> false
                }
                if (!enabled) return@forEach

                val state = ItemStateStore.recordOf(item.key)
                val kind = state?.completionKind ?: ItemStateStore.completionKindOf(item.key)
                items[item.key.toString()] = PlanItem(
                    key = item.key.toString(),
                    model = item.key.model,
                    completionKind = kind,
                    priority = priorityOf(kind, majorWave),
                    deadlineAtMs = deadline,
                    timeWindow = item.policy.timeWindow.orEmpty(),
                    dependsOn = item.policy.dependsOn,
                    state = state?.let { planStateOf(it, nowMs) } ?: PlanItemState.PENDING,
                    attemptCount = state?.attemptCountToday ?: 0L,
                    nextEligibleAtMs = state?.nextEligibleAtMs ?: 0L,
                    lastErrorCode = state?.errors?.firstOrNull()?.code.orEmpty(),
                    updatedAtMs = nowMs,
                )
            }
        }

        return DailyPlan(
            dayKey = today,
            sessionEpoch = sessionEpoch,
            generatedAtMs = nowMs,
            updatedAtMs = nowMs,
            deadlineAtMs = deadline,
            items = items,
        )
    }

    private fun planStateOf(
        state: ItemState,
        nowMs: Long,
    ): PlanItemState = when {
        // [LOCAL FEATURE] 用完成时间判定当天，避免旧版跨天污染把昨天 DONE 当今天 DONE。
        state.state == ItemRunState.DONE &&
            state.lastDoneAtMs > 0L &&
            ItemStateStore.dayKey(state.lastDoneAtMs) == ItemStateStore.dayKey(nowMs) -> PlanItemState.DONE
        state.blockedUntilMs > nowMs -> PlanItemState.BLOCKED
        state.nextEligibleAtMs > nowMs -> PlanItemState.DEFERRED
        state.state == ItemRunState.SKIPPED -> PlanItemState.SKIPPED
        state.state == ItemRunState.FAILED -> PlanItemState.FAILED
        else -> PlanItemState.PENDING
    }

    private fun priorityOf(
        kind: CompletionKind,
        wave: Int,
    ): Int {
        val kindWeight = when (kind) {
            CompletionKind.MUST_DONE -> 0
            CompletionKind.WINDOWED -> 1
            CompletionKind.SHOULD_DO -> 2
            CompletionKind.BEST_EFFORT -> 3
        }
        return kindWeight * 1000 + wave * 10
    }

    /**
     * 计划的结算时间点：**次日**的 [dailyDeadline]。
     *
     * `dailyDeadline` 表示“日界”，默认 00:10；到点结算的是前一天。
     * 23:50 仍可能在跑任务，把日界放在 23:00 会把当晚的完成情况提前截断。
     *
     * 语义：计划属于日历日 D，结算点是 D+1 的 dailyDeadline。
     * 长时间运行的会话跨过 00:10 后进入 CLOSE，结算 D；次日新建计划时也会补结算。
     */
    @JvmStatic
    fun deadlineAtMs(nowMs: Long = System.currentTimeMillis()): Long {
        val (hour, minute) = settlementTime()
        val dayStart = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return dayStart + DAY_MS + hour * HOUR_MS + minute * MINUTE_MS
    }

    /** 结算时刻（时, 分）；解析失败时默认 00:10。 */
    private fun settlementTime(): Pair<Int, Int> {
        val raw = Model.getModelConfigMap()["BaseModel"]
            ?.fields
            ?.get("dailyDeadline")
            ?.value
            ?.toString()
            .orEmpty()
        val digits = raw.filter(Char::isDigit)
        if (digits.length < 3) return 0 to 10
        val hour = digits.take(2).toIntOrNull()?.coerceIn(0, 23) ?: 0
        val minute = digits.drop(2).take(2).toIntOrNull()?.coerceIn(0, 59) ?: 10
        return hour to minute
    }

    private const val MINUTE_MS = 60L * 1000
    private const val HOUR_MS = 60 * MINUTE_MS
    private const val DAY_MS = 24 * HOUR_MS
}
