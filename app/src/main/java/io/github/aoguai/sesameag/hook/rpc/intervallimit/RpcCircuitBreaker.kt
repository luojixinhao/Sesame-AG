package io.github.aoguai.sesameag.hook.rpc.intervallimit

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [LOCAL FEATURE] 方法级 RPC 熔断器。
 *
 * 连续 N 次瞬时/风控失败后，暂停该方法 5→10→20→30 分钟，
 * 避免整轮任务反复撞同一个坏接口。成功一次即清零连续失败。
 */
object RpcCircuitBreaker {
    private const val FAILURE_THRESHOLD = 3
    private val COOLDOWN_LADDER_MS = longArrayOf(5, 10, 20, 30).map { it * 60_000L }.toLongArray()

    private data class CircuitState(
        val failures: AtomicInteger = AtomicInteger(0),
        @Volatile var openUntilMs: Long = 0L,
        @Volatile var openCount: Int = 0,
    )

    private val states = ConcurrentHashMap<String, CircuitState>()

    /**
     * 记录一次失败。
     *
     * @return 本次触发的冷却时长（毫秒）；未熔断返回 0。
     */
    fun recordFailure(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        if (method.isBlank()) return 0L
        val state = states.computeIfAbsent(method) { CircuitState() }
        val failures = state.failures.incrementAndGet()
        if (failures < FAILURE_THRESHOLD) return 0L

        val index = state.openCount.coerceIn(0, COOLDOWN_LADDER_MS.lastIndex)
        val cooldown = COOLDOWN_LADDER_MS[index]
        state.openUntilMs = maxOf(state.openUntilMs, nowMs + cooldown)
        state.openCount = (state.openCount + 1).coerceAtMost(COOLDOWN_LADDER_MS.lastIndex)
        state.failures.set(0)
        return cooldown
    }

    /** 成功一次：清零连续失败；已到期则同时重置升级档位。 */
    fun recordSuccess(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val state = states[method] ?: return
        state.failures.set(0)
        if (state.openUntilMs <= nowMs) {
            state.openUntilMs = 0L
            state.openCount = 0
        }
    }

    fun isOpen(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = remainingMs(method, nowMs) > 0L

    fun remainingMs(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = ((states[method]?.openUntilMs ?: 0L) - nowMs).coerceAtLeast(0L)

    fun clear(method: String) {
        states.remove(method)
    }

    fun clearAll() {
        states.clear()
    }

    /** 当前仍处于熔断状态的方法 → 剩余毫秒，供 dashboard/日志使用。 */
    fun snapshot(
        nowMs: Long = System.currentTimeMillis(),
    ): Map<String, Long> = states.entries
        .mapNotNull { (method, state) ->
            val remaining = (state.openUntilMs - nowMs).coerceAtLeast(0L)
            if (remaining > 0L) method to remaining else null
        }
        .toMap()
}
