package io.github.aoguai.sesameag.core.state

import io.github.aoguai.sesameag.core.catalog.ItemKey
import java.util.Calendar
import kotlin.math.floor

/**
 * [LOCAL FEATURE] “近期”滚动计数。
 *
 * 口径：**今日次数 + 前一天最后 (12 - 当前小时) 小时内的次数**。
 * - 00:00 含前一天 12:00-24:00（12 小时）；
 * - 05:30 含前一天 17:30-24:00（6.5 小时，按小时桶加权）；
 * - 12:00 之后前一天部分归零，只剩今日。
 *
 * 这样跨天不会从满值瞬间掉到 0，也不会像 lifetime 累计那样永远上涨。
 * 风控退避阶梯同样读取这里算出的近期风控次数。
 */
object RecentCounts {
    const val LATE_START_HOUR = 12
    const val LATE_HOURS = 12

    fun empty(): List<Long> = List(LATE_HOURS) { 0L }

    fun normalized(values: List<Long>?): List<Long> {
        if (values == null) return empty()
        if (values.size == LATE_HOURS) return values
        return List(LATE_HOURS) { index -> values.getOrElse(index) { 0L } }
    }

    fun increment(
        values: List<Long>,
        hour: Int,
    ): List<Long> {
        if (hour !in LATE_START_HOUR until LATE_START_HOUR + LATE_HOURS) return normalized(values)
        val index = hour - LATE_START_HOUR
        return normalized(values).toMutableList().also { it[index] = it[index] + 1L }
    }

    fun decrement(
        values: List<Long>,
        hour: Int,
    ): List<Long> {
        if (hour !in LATE_START_HOUR until LATE_START_HOUR + LATE_HOURS) return normalized(values)
        val index = hour - LATE_START_HOUR
        return normalized(values).toMutableList().also { it[index] = (it[index] - 1L).coerceAtLeast(0L) }
    }

    fun of(
        todayCount: Long,
        previousLateCounts: List<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val calendar = Calendar.getInstance().apply { timeInMillis = nowMs }
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val second = calendar.get(Calendar.SECOND)
        val hoursSinceMidnight = hour + minute / 60.0 + second / 3600.0
        if (hoursSinceMidnight >= LATE_START_HOUR) return todayCount.coerceAtLeast(0L)

        // 前一天窗口从 12:00 + 当前已过小时数开始，到 24:00 结束。
        val windowStart = LATE_START_HOUR + hoursSinceMidnight
        var weighted = 0.0
        normalized(previousLateCounts).forEachIndexed { index, count ->
            if (count <= 0L) return@forEachIndexed
            val bucketStart = (LATE_START_HOUR + index).toDouble()
            val bucketEnd = bucketStart + 1.0
            val overlap = (minOf(24.0, bucketEnd) - maxOf(windowStart, bucketStart)).coerceAtLeast(0.0)
            weighted += count * overlap
        }
        return todayCount.coerceAtLeast(0L) + floor(weighted + 0.5).toLong()
    }
}

/**
 * [LOCAL FEATURE] 当日完成语义，供 DailyPlan 决定优先级和截止策略。
 */
enum class CompletionKind(val label: String) {
    /** 签到/每日领取等，必须在当天完成或达到明确终态。 */
    MUST_DONE("必须完成"),

    /** 收能量/浇水/任务列表等，当天至少成功一次。 */
    SHOULD_DO("尽力完成"),

    /** 兑换/长尾活动，失败不阻塞日结。 */
    BEST_EFFORT("可选"),

    /** 能量雨/整点活动等，只在时间窗内执行。 */
    WINDOWED("限时"),
}

/**
 * [LOCAL FEATURE] 小项运行时状态。
 *
 * 只描述「现在能不能跑、跑过几次、上次什么时候跑」，不包含任何配置语义。
 * 字段与 dashboard 展示需求一一对应。
 */
enum class ItemRunState(val label: String) {
    /** 本次可执行。 */
    PENDING("未完成"),

    /** 当日已完成（每日一次性动作）。 */
    DONE("完成"),

    /** 未到间隔。 */
    NOT_DUE("未到期"),

    /** 因风控被屏蔽（时长由服务端文案或退避决定）。 */
    BLOCKED("屏蔽"),

    /** 因连续失败/额度耗尽被暂停。 */
    PAUSED("暂停"),

    /** 上次执行失败。 */
    FAILED("失败"),

    /** 因前置条件（未启用、时间窗外等）跳过。 */
    SKIPPED("跳过"),
    ;

    val isHolding: Boolean
        get() = this == BLOCKED || this == PAUSED || this == NOT_DUE || this == DONE
}

/** 一条异常/风控记录。只保留最近 3 条。 */
data class ItemError(
    val atMs: Long = 0L,
    val level: String = "",
    val code: String = "",
    val message: String = "",
    val rpc: String = "",
    val source: String = "",
) {
    fun summary(): String = listOf(code, message).filter { it.isNotBlank() }.joinToString(" ").take(200)
}

/** 当日计数，跨天清零。 */
data class ItemTodayCounters(
    val dayKey: String = "",
    val runCount: Long = 0L,
    val failCount: Long = 0L,
    val riskCount: Long = 0L,
    /** [LOCAL FEATURE] 当日尝试次数（含失败/取消前的登记）。 */
    val attemptCount: Long = 0L,
)

/**
 * 单个小项的完整状态。
 *
 * @param key 小项键
 * @param state 当前状态（派生自时间与计数，写入时落盘便于 dashboard 直接展示）
 * @param blockedUntilMs 风控屏蔽到期时间；0 表示未屏蔽
 * @param blockReason 屏蔽原因（服务端 resultCode 或 `backoff`）
 * @param blockDays 服务端声明的天数（若有），仅用于展示
 * @param intervalMs 当前间隔基线，0 表示由波次决定
 * @param runCount 真实执行轮数：同一次大项执行内多次登记只算 1 次
 * @param failCount 真实失败轮数：同一次大项执行内多次登记只算 1 次
 */
data class ItemState(
    val key: ItemKey,
    val name: String = "",
    val state: ItemRunState = ItemRunState.PENDING,
    val blockedUntilMs: Long = 0L,
    val blockReason: String = "",
    val blockDays: Int = 0,
    val blockedSource: String = "",
    val pausedUntilMs: Long = 0L,
    val pauseReason: String = "",
    /** [LOCAL FEATURE] 产生该状态时的账号会话档位；0 = 旧版本/未记录。 */
    val sessionEpoch: Long = 0L,
    /** [LOCAL FEATURE] 下一次允许尝试的时间；0 表示无额外等待。 */
    val nextEligibleAtMs: Long = 0L,
    /** [LOCAL FEATURE] 当日完成语义。 */
    val completionKind: CompletionKind = CompletionKind.SHOULD_DO,
    /** [LOCAL FEATURE] 多步骤流程的断点（JSON 字符串，由业务层解释）。 */
    val checkpoint: String = "",
    val runCount: Long = 0L,
    val failCount: Long = 0L,
    /** 昨天的失败次数（跨天时从 today.failCount 迁移）。 */
    val failCountYesterday: Long = 0L,
    /** 前天的失败次数（跨天时从 failCountYesterday 迁移）。 */
    val failCountDayBefore: Long = 0L,
    val riskCount: Long = 0L,
    val lastRunAtMs: Long = 0L,
    val lastDoneAtMs: Long = 0L,
    val lastDurationMs: Long = 0L,
    val intervalMs: Long = 0L,
    val dependsOn: List<String> = emptyList(),
    val today: ItemTodayCounters = ItemTodayCounters(),
    /** 当前日 12:00-24:00 的每小时执行次数，下标 = hour - 12。 */
    val lateRunCounts: List<Long> = RecentCounts.empty(),
    /** 前一天 12:00-24:00 的每小时执行次数，“近期”从这里按时间加权。 */
    val previousLateRunCounts: List<Long> = RecentCounts.empty(),
    /** 当前日 12:00-24:00 的每小时风控次数。 */
    val lateRiskCounts: List<Long> = RecentCounts.empty(),
    /** 前一天 12:00-24:00 的每小时风控次数。 */
    val previousLateRiskCounts: List<Long> = RecentCounts.empty(),
    val errors: List<ItemError> = emptyList(),
    /** 本次执行令牌：用于把同一次大项执行的重复登记折叠成 1 次。 */
    val runToken: String = "",
) {
    /** 当日尝试次数。 */
    val attemptCountToday: Long
        get() = today.attemptCount

    /** 当日尝试次数是否已用尽（供 ItemRecorder 跳过）。 */
    fun attemptsExhausted(maxDailyRuns: Int?): Boolean =
        maxDailyRuns != null && maxDailyRuns > 0 && attemptCountToday >= maxDailyRuns

    /** 面板“近期”执行次数：今日 + 前一天最后 (12 - 当前小时) 小时。 */
    fun recentRunCount(nowMs: Long = System.currentTimeMillis()): Long =
        RecentCounts.of(today.runCount, previousLateRunCounts, nowMs)

    /** 面板“近期风控”次数，风控退避阶梯读取同一口径。 */
    fun recentRiskCount(nowMs: Long = System.currentTimeMillis()): Long =
        RecentCounts.of(today.riskCount, previousLateRiskCounts, nowMs)

    /** 面板“近3天失败”：今日 + 昨天 + 前天（按自然日，跨天时由状态存储迁移）。 */
    fun recentFailCount(): Long =
        today.failCount + failCountYesterday + failCountDayBefore

    /** 是否处于屏蔽/暂停窗口内。 */
    fun isHolding(nowMs: Long): Boolean = when {
        blockedUntilMs > nowMs -> true
        pausedUntilMs > nowMs -> true
        nextEligibleAtMs > nowMs -> true
        else -> false
    }

    /** 按当前时间与间隔基线推导展示状态。 */
    fun effectiveState(
        nowMs: Long,
        dayKey: String,
        onceDaily: Boolean,
    ): ItemRunState = when {
        blockedUntilMs > nowMs -> ItemRunState.BLOCKED
        pausedUntilMs > nowMs -> ItemRunState.PAUSED
        nextEligibleAtMs > nowMs -> ItemRunState.NOT_DUE
        onceDaily && today.dayKey == dayKey && state == ItemRunState.DONE -> ItemRunState.DONE
        intervalMs > 0L && lastRunAtMs > 0L && nowMs - lastRunAtMs < intervalMs -> ItemRunState.NOT_DUE
        state == ItemRunState.FAILED -> ItemRunState.FAILED
        else -> ItemRunState.PENDING
    }

    fun withError(error: ItemError): ItemState =
        copy(errors = (listOf(error) + errors).take(MAX_ERRORS))

    companion object {
        const val MAX_ERRORS = 3
    }
}
