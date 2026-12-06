package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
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

    /**
     * 大项开始时登记本轮参与的小项。
     *
     * @return 本轮参与的小项键列表，用于结束时收尾
     */
    @JvmStatic
    fun begin(modelCode: String): List<ItemKey> {
        val major = ItemCatalog.major(modelCode) ?: return emptyList()
        val config = Model.getModelConfigMap()[modelCode] ?: return emptyList()
        val participating = mutableListOf<ItemKey>()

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
            // 屏蔽/暂停中的小项不计入“本次执行”，但状态保持。
            if (ItemStateStore.recordOf(item.key)?.let { state ->
                    state.blockedUntilMs > System.currentTimeMillis() ||
                        state.pausedUntilMs > System.currentTimeMillis()
                } == true
            ) {
                return@forEach
            }
            ItemStateStore.onRunStart(item.key)
            participating += item.key
        }
        return participating
    }

    /**
     * 大项结束时收尾。
     *
     * @param keys [begin] 返回的小项
     * @param success 大项整体是否成功
     * @param totalDurationMs 大项总耗时；按小项数量均摊
     */
    @JvmStatic
    fun end(
        keys: List<ItemKey>,
        success: Boolean,
        totalDurationMs: Long,
    ) {
        if (keys.isEmpty()) return
        val perItem = (totalDurationMs / keys.size).coerceAtLeast(0L)
        keys.forEach { key ->
            // 每日一次性小项若当日已完成，保留 DONE 而不是被成功收尾覆盖。
            val done = ItemStateStore.isDoneToday(key)
            if (success && done) return@forEach
            ItemStateStore.onRunEnd(key, success, perItem)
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
