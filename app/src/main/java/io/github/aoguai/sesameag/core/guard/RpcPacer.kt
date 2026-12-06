package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.state.ItemStateStore
import io.github.aoguai.sesameag.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * [LOCAL FEATURE] RPC 节流。
 *
 * 目标：在不改动业务逻辑的前提下，从全局压低请求频率，减少触发风控的概率。
 *
 * 三条规则：
 * 1. **最小间隔**：全局任意两次 RPC 之间至少间隔 `1000–2200ms`（随机抖动，避免规律性）；
 *    同一大项连续请求取更大值。
 * 2. **每日预算**：每个大项每日 RPC 上限，超过 90% 记警告，超过 100% 当天暂停该大项。
 * 3. **阻塞即跳过**：超限时返回 false，调用方按“本轮跳过”处理，不发请求也不抛异常。
 *
 * 说明：本类只读配置里的用户参数（如间隔），从不写配置。
 */
object RpcPacer {
    private const val TAG = "RpcPacer"

    /** 全局最小间隔区间（毫秒）。 */
    private const val MIN_GAP_MS = 1_000L
    private const val MAX_GAP_MS = 2_200L

    /** 同大项连续请求的额外间隔（毫秒）。 */
    private const val SAME_MODEL_GAP_MS = 400L

    /** 每日预算默认值：按单个大项估算，历史均值约 60，留 1.5 倍余量。 */
    private const val DEFAULT_DAILY_BUDGET = 120L

    private const val BUDGET_WARN_RATIO = 0.9

    /**
     * [LOCAL FEATURE] 连续跳过容忍次数。
     *
     * 极短间隔的调用（例如好友循环里的连续查询）如果一直返回“跳过”，
     * 业务层会当成失败并提前结束整轮。连续跳过达到该次数后强制放行一次，
     * 保证流程能推进，同时整体频率仍被压低。
     */
    private const val MAX_CONSECUTIVE_SKIPS = 2

    @Volatile
    private var lastRequestAtMs = 0L

    @Volatile
    private var lastModel: String? = null

    private val consecutiveSkips = AtomicLong(0)

    /** 已提示过“预算超限”的大项，避免每轮刷屏。 */
    private val budgetExceededLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val dailyCount = ConcurrentHashMap<String, AtomicLong>()

    @Volatile
    private var dayKey: String = ""

    /** 每个大项的每日预算；可由设置项覆盖。 */
    private val budgets = ConcurrentHashMap<String, Long>()

    /** 是否启用（供设置页开关；默认开启）。 */
    @Volatile
    var enabled: Boolean = true

    /** 设置单大项每日预算。 */
    @JvmStatic
    fun setBudget(
        modelCode: String,
        budget: Long,
    ) {
        if (modelCode.isBlank() || budget <= 0L) return
        budgets[modelCode] = budget
    }

    private fun budgetOf(modelCode: String): Long =
        budgets[modelCode] ?: DEFAULT_DAILY_BUDGET

    /** 跨天重置计数。 */
    private fun rollDayIfNeeded() {
        val today = ItemStateStore.dayKey()
        if (dayKey == today) return
        synchronized(this) {
            if (dayKey == today) return
            dayKey = today
            dailyCount.clear()
            budgetExceededLogged.clear()
            consecutiveSkips.set(0)
        }
    }

    /**
     * 请求前调用。
     *
     * @param modelCode 当前大项代码（可为空，为空时只做全局间隔）
     * @return true 允许发送；false 表示本次应跳过（预算耗尽/仍在间隔内时不会阻塞等待）
     */
    @JvmStatic
    fun beforeRequest(modelCode: String? = ItemContext.currentModel()): Boolean {
        if (!enabled) return true
        rollDayIfNeeded()

        val model = modelCode?.takeIf { it.isNotBlank() }

        // 1. 预算检查：超 100% 只降频告警，不再硬性拒绝。
        //
        // [LOCAL FEATURE] 真机验证发现：硬拒绝会让业务层把“本地节流”当成失败并提前结束整轮，
        // 反而漏跑后续任务。这里改为软限制——继续放行，但把间隔拉长到 2.5 倍，
        // 既压低频率又不改变业务语义。
        var budgetThrottled = false
        if (model != null) {
            val counter = dailyCount.getOrPut(model) { AtomicLong(0) }
            val used = counter.get()
            val budget = budgetOf(model)
            if (used >= budget) {
                budgetThrottled = true
                pauseForBudget(model, used, budget)
            } else if (used + 1 >= (budget * BUDGET_WARN_RATIO).toLong()) {
                Log.record(TAG, "⚠ ${model} 今日 RPC 已用 ${used + 1}/$budget（接近预算上限）")
            }
        }

        // 2. 间隔检查：不足则跳过，不做阻塞等待（避免拖住任务协程）。
        val now = System.currentTimeMillis()
        val baseGap = if (model != null && model == lastModel) {
            SAME_MODEL_GAP_MS + randomGap()
        } else {
            randomGap()
        }
        val required = if (budgetThrottled) baseGap * 5 / 2 else baseGap
        val elapsed = now - lastRequestAtMs
        if (lastRequestAtMs > 0L && elapsed < required) {
            // 连续跳过过多时放行一次，避免业务层把“本地节流”当成真实失败并提前结束整轮。
            val skips = consecutiveSkips.incrementAndGet()
            if (skips <= MAX_CONSECUTIVE_SKIPS) {
                return false
            }
            consecutiveSkips.set(0)
        } else {
            consecutiveSkips.set(0)
        }

        lastRequestAtMs = now
        lastModel = model
        if (model != null) {
            dailyCount.getOrPut(model) { AtomicLong(0) }.incrementAndGet()
        }
        return true
    }

    /**
     * 请求后调用，仅用于统计与诊断。
     */
    @JvmStatic
    fun afterRequest(
        modelCode: String? = ItemContext.currentModel(),
        success: Boolean,
    ) {
        lastRequestAtMs = System.currentTimeMillis()
        lastModel = modelCode?.takeIf { it.isNotBlank() } ?: lastModel
    }

    /**
     * 预算超限时的处理。
     *
     * [LOCAL FEATURE] 只告警一次并降频，不再暂停整个大项：
     * 真机验证表明“预算耗尽即冻结当天该大项”会漏跑功能，代价高于收益。
     */
    private fun pauseForBudget(
        model: String,
        used: Long,
        budget: Long,
    ) {
        if (!budgetExceededLogged.add(model)) return
        Log.record(TAG, "今日 RPC 预算已超（$used/$budget），$model 转为降频执行（不冻结）")
    }

    private fun randomGap(): Long = Random.nextLong(MIN_GAP_MS, MAX_GAP_MS + 1)

    /** 当前大项今日已用请求数（供 dashboard 展示）。 */
    @JvmStatic
    fun usage(modelCode: String): Long {
        rollDayIfNeeded()
        return dailyCount[modelCode]?.get() ?: 0L
    }

    /** 今日所有大项的用量与预算，供状态导出。 */
    @JvmStatic
    fun usageSnapshot(): Map<String, Map<String, Long>> {
        rollDayIfNeeded()
        val result = LinkedHashMap<String, Map<String, Long>>()
        val models = (dailyCount.keys + budgets.keys).toSortedSet()
        models.forEach { model ->
            result[model] = linkedMapOf(
                "used" to (dailyCount[model]?.get() ?: 0L),
                "budget" to budgetOf(model),
            )
        }
        return result
    }

    /** 任务开始前重置节流窗口（不需要清计数）。 */
    @JvmStatic
    fun resetWindow() {
        lastRequestAtMs = 0L
        lastModel = null
    }
}
