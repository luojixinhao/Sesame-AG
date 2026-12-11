package io.github.aoguai.sesameag.hook.rpc.intervallimit

import io.github.aoguai.sesameag.util.SerialTaskQueue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import io.github.aoguai.sesameag.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

object RpcIntervalLimit {
    private const val TAG = "RpcIntervalLimit"
    private const val DEFAULT_INTERVAL = 425
    private val DEFAULT_INTERVAL_LIMIT = FixedOrRangeIntervalLimit("425-500", DEFAULT_INTERVAL, 500)
    private val intervalLimitMap = ConcurrentHashMap<String, IntervalLimit>()
    private val dispatchQueues = ConcurrentHashMap<IntervalLimit, SerialTaskQueue>()

    // [LOCAL FEATURE] 全局 RPC 串行闸门：默认同一时刻只发一个请求，并在请求之间留最小间隔。
    // 各业务自己的 intervalLimit 仍保留，用于更慢的方法级节奏。
    private val globalGate = Semaphore(1)
    @Volatile
    private var globalLastTimeMs: Long = 0L
    @Volatile
    var globalIntervalMs: Long = 200L

    /**
     * 为指定方法添加间隔限制。
     *
     * @param method 方法名称
     * @param interval 间隔时间（毫秒）
     */
    fun addIntervalLimit(method: String, interval: Int) {
        addIntervalLimit(method, DefaultIntervalLimit(interval))
    }

    /**
     * 为指定方法添加自定义间隔限制对象。
     *
     * @param method 方法名称
     * @param intervalLimit 自定义的间隔限制对象
     */
    fun addIntervalLimit(method: String, intervalLimit: IntervalLimit) {
        if (intervalLimitMap.putIfAbsent(method, intervalLimit) != null) {
            Log.record(TAG, "方法：$method 间隔限制已存在")
            throw IllegalArgumentException("方法：$method 间隔限制已存在")
        }
    }

    /**
     * 更新指定方法的间隔限制。
     *
     * @param method 方法名称
     * @param interval 新的间隔时间（毫秒）
     */
    fun updateIntervalLimit(method: String, interval: Int) {
        updateIntervalLimit(method, DefaultIntervalLimit(interval))
    }

    /**
     * 更新指定方法的间隔限制对象。
     *
     * @param method 方法名称
     * @param intervalLimit 新的自定义间隔限制对象
     */
    fun updateIntervalLimit(method: String, intervalLimit: IntervalLimit) {
        intervalLimitMap[method] = intervalLimit
    }

    /**
     * 进入指定方法的间隔限制，确保调用间隔时间不小于设定值。
     *
     * @param method 方法名称
     */
    fun <T> dispatch(method: String, send: () -> T): T {
        val intervalLimit = intervalLimitMap.getOrDefault(method, DEFAULT_INTERVAL_LIMIT)
        return runBlocking {
            globalGate.acquire()
            try {
                val now = System.currentTimeMillis()
                val globalRemaining = globalIntervalMs - (now - globalLastTimeMs)
                if (globalRemaining > 0) delay(globalRemaining)
                globalLastTimeMs = System.currentTimeMillis()
                dispatchQueues.computeIfAbsent(intervalLimit) { SerialTaskQueue() }.submit {
                    val interval = intervalLimit.interval ?: DEFAULT_INTERVAL_LIMIT.interval
                    val remaining = interval - (System.currentTimeMillis() - intervalLimit.time)
                    // 方法级限速：补足当前方法配置间隔的剩余时间，避免同一队列连续突发。
                    if (remaining > 0) delay(remaining)
                    intervalLimit.time = System.currentTimeMillis()
                    send()
                }
            } finally {
                globalGate.release()
            }
        }
    }

    // [LOCAL FEATURE] 方法级熔断：连续失败 3 次后暂停 5→10→20→30 分钟。
    fun recordFailure(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val cooldown = RpcCircuitBreaker.recordFailure(method, nowMs)
        if (cooldown > 0L) {
            Log.record(TAG, "RPC 熔断: $method，${cooldown / 60_000} 分钟后恢复")
        }
        return cooldown
    }

    fun recordSuccess(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        RpcCircuitBreaker.recordSuccess(method, nowMs)
    }

    fun isCircuitOpen(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = RpcCircuitBreaker.isOpen(method, nowMs)

    fun circuitRemainingMs(
        method: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = RpcCircuitBreaker.remainingMs(method, nowMs)

    fun circuitSnapshot(
        nowMs: Long = System.currentTimeMillis(),
    ): Map<String, Long> = RpcCircuitBreaker.snapshot(nowMs)

    /**
     * 清除所有方法的间隔限制。
     */
    fun clearIntervalLimit() {
        intervalLimitMap.clear()
        RpcCircuitBreaker.clearAll()
    }
}
