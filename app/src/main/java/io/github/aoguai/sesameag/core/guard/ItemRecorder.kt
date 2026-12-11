package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.catalog.ItemTier
import io.github.aoguai.sesameag.core.state.ItemStateStore
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField

/**
 * [LOCAL FEATURE] 小项统计埋点。
 *
 * 目标：在不改动 20 个业务模块内部代码的前提下，把「谁跑过、跑了几次、什么时候、多久、
 * 是否失败」记到 `lxself-state.json`。
 *
 * 做法：
 * - 大项开始执行时，读取该大项**已启用**的功能开关，为每个小项记录一次 start；
 * - 大项结束时统一收尾（成功/失败），耗时按大项整体时长均摊到本次参与的小项；
 * - 每日一次性小项的 `DONE` 由业务层既有的 `Status.setFlagToday` 驱动，通过
 *   [syncDailyFlags] 镜像到状态文件，避免重复实现判定逻辑。
 *
 * 这样统计口径与真实执行一致：未启用的小项不会出现在统计里，被屏蔽的小项保持屏蔽态。
 */
object ItemRecorder {
    private const val TAG = "ItemRecorder"

    /** 本次登记的参与小项及其执行令牌，供 [end] 结算时复用。 */
    data class Run(
        val token: String,
        val items: List<ItemKey>,
    )

    /**
     * 大项开始时登记本轮参与的小项。
     *
     * @return 本轮参与的小项与执行令牌，用于结束时收尾
     */
    @JvmStatic
    fun begin(modelCode: String): Run {
        val major = ItemCatalog.major(modelCode) ?: return Run("", emptyList())
        val config = Model.getModelConfigMap()[modelCode] ?: return Run("", emptyList())
        val participating = mutableListOf<ItemKey>()
        // [LOCAL FEATURE] 一次大项执行共用一个令牌，小项计数才能按「执行轮数」而非
        // 「轮数 × 启用小项数」累加（真机曾出现单日 8668 次，实际只有百来轮）。
        val token = "${modelCode}#${System.currentTimeMillis()}#${System.nanoTime()}"
        val now = System.currentTimeMillis()

        major.items.forEach { item ->
            if (!item.isSwitch) return@forEach
            // [LOCAL FEATURE] 布尔开关按开关值判断；业务型（列表/枚举等非布尔字段）
            // 没有「开/关」语义，只要字段存在就说明该业务在本轮会尝试执行。
            val enabled = when (item.policy.kind) {
                io.github.aoguai.sesameag.core.catalog.ItemKind.SWITCH -> {
                    val field = config.fields[item.key.field] as? BooleanModelField
                    field?.value == true
                }
                io.github.aoguai.sesameag.core.catalog.ItemKind.BUSINESS ->
                    config.fields.containsKey(item.key.field)
                else -> false
            }
            if (!enabled) return@forEach
            val state = ItemStateStore.recordOf(item.key)
            // 屏蔽/暂停/未到重试时间的小项不计入“本次执行”，但状态保持。
            if (state?.isHolding(now) == true) return@forEach
            // 当日尝试次数用尽：标记 SKIPPED，不再占用本轮。
            if (state != null && state.attemptsExhausted(item.policy.maxDailyRuns)) {
                ItemStateStore.skip(item.key)
                return@forEach
            }
            // [LOCAL FEATURE] 每日一次性小项今日已完成就不再登记。
            // `onRunStart` 会把状态重置成 PENDING，若照常登记，后面只要这一轮被取消或失败，
            // 已经做完的小项就会被改回「失败」（真机 12-09：森林 07:22 完成，07:27 一轮取消后 53 项变失败）。
            if (doneTodayOnceDaily(item.key)) return@forEach
            ItemStateStore.onRunStart(item.key, runToken = token)
            participating += item.key
        }
        return Run(token, participating)
    }

    /** 每日一次性小项今日是否已完成。 */
    private fun doneTodayOnceDaily(key: ItemKey): Boolean {
        val policy = ItemCatalog.item(key)?.policy ?: return false
        val onceDaily = policy.onceDaily || policy.tier == ItemTier.ONCE_DAILY
        return onceDaily && ItemStateStore.isDoneToday(key)
    }

    /**
     * 大项结束时收尾。
     *
     * @param run [begin] 返回的小项与令牌
     * @param success 大项整体是否成功
     * @param totalDurationMs 大项总耗时；按小项数量均摊
     */
    @JvmStatic
    fun end(
        run: Run,
        success: Boolean,
        totalDurationMs: Long,
    ) {
        val keys = run.items
        if (keys.isEmpty()) return
        val perItem = (totalDurationMs / keys.size).coerceAtLeast(0L)
        keys.forEach { key ->
            // 每日一次性小项在本次执行中被业务标记为完成后，不能被收尾改写回失败。
            // （真机 12-09：森林 07:22 完成，07:27 那一轮取消结算后 53 项变回「失败」。）
            if (doneTodayOnceDaily(key)) return@forEach
            ItemStateStore.onRunEnd(key, success, perItem, runToken = run.token)
            if (success) ItemStateStore.clearCheckpoint(key)
        }
    }

    /**
     * [LOCAL FEATURE] 整轮没能跑完时的收尾（会话失效/离线/停滞超时导致取消）。
     *
     * 与 [end] 的区别：取消不是小项失败。这里只撤销本轮登记，不写失败，
     * 避免一次「登录超时」把该大项下上百个已登记小项全判成「失败」。
     */
    @JvmStatic
    fun abort(
        run: Run,
        totalDurationMs: Long,
    ) {
        val keys = run.items
        if (keys.isEmpty()) return
        val perItem = (totalDurationMs / keys.size).coerceAtLeast(0L)
        keys.forEach { key ->
            ItemStateStore.onRunAborted(key, perItem, runToken = run.token)
        }
    }

    /**
     * 把业务层已有的“今日完成”标记同步到小项状态。
     *
     * 只处理目录里标了 `onceDaily` 的小项，并且仅当业务标记已写入时置 DONE。
     *
     * @param flags `Status.moduleFlags`（模块 → 标记名 → 计数）
     * @param flagToItem 业务标记名 → 小项键；由调用方按 `TodayFlagRegistry` 提供
     */
    @JvmStatic
    fun syncDailyFlags(
        flags: Map<String, Map<String, Int>>,
        flagToItem: Map<String, ItemKey>,
    ) {
        if (flags.isEmpty() || flagToItem.isEmpty()) return
        flagToItem.forEach { (flag, key) ->
            val separator = flag.indexOf("::")
            val module = if (separator > 0) flag.substring(0, separator) else "general"
            val name = if (separator > 0) flag.substring(separator + 2) else flag
            val hit = flags[module]?.containsKey(name) == true
            if (hit && !ItemStateStore.isDoneToday(key)) {
                ItemStateStore.markDoneToday(key)
            }
        }
    }
}
