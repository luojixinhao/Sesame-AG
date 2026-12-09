package io.github.aoguai.sesameag.core.state

import io.github.aoguai.sesameag.core.catalog.ItemKey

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
    val runCount: Long = 0L,
    val failCount: Long = 0L,
    val riskCount: Long = 0L,
    val lastRunAtMs: Long = 0L,
    val lastDoneAtMs: Long = 0L,
    val lastDurationMs: Long = 0L,
    val intervalMs: Long = 0L,
    val dependsOn: List<String> = emptyList(),
    val today: ItemTodayCounters = ItemTodayCounters(),
    val errors: List<ItemError> = emptyList(),
    /** 本次执行令牌：用于把同一次大项执行的重复登记折叠成 1 次。 */
    val runToken: String = "",
) {
    /** 是否处于屏蔽/暂停窗口内。 */
    fun isHolding(nowMs: Long): Boolean = when {
        blockedUntilMs > nowMs -> true
        pausedUntilMs > nowMs -> true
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
