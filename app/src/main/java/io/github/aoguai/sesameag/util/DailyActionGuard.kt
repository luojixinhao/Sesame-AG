package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.state.ItemStateStore
import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.model.BaseModel

/**
 * [LOCAL FEATURE] 每日单次动作当天短路。
 *
 * 签到、打卡、求签、七日礼包这类动作每天只产出一条结果，完成后重复执行既没有收益，
 * 还会多打一次查询/提交 RPC 增加风控概率。这里的判定统一为：
 *
 * - [handledToday] 在动作入口判断“今日是否已闭环”，命中的动作不再发起任何查询；
 * - [markHandled] 只在服务端或动作回包确认完成（或明确今日不可再做）后写入当日标记。
 *
 * 开关由「基础 → 每日单次动作当天跳过」控制，关闭后行为回到上游：不做短路，也不写入标记。
 */
object DailyActionGuard {

    fun isEnabled(): Boolean = BaseModel.onceDailyActionShortCircuit.value == true

    fun handledToday(flag: String): Boolean = isEnabled() && Status.hasFlagToday(flag)

    fun handledToday(flagPrefix: String, key: String): Boolean = handledToday(flagPrefix + key)

    fun markHandled(flag: String) {
        if (!isEnabled()) return
        Status.setFlagToday(flag)
        // [LOCAL FEATURE] 同步到小项状态：让面板能展示“今日已完成的一次性动作”，
        // 也让间隔/状态判定读到同一份数据。配置不动。
        runCatching { mirrorToItemState(flag) }
    }

    fun markHandled(flagPrefix: String, key: String) = markHandled(flagPrefix + key)

    /**
     * 把业务标记映射到小项状态。
     *
     * 标记形如 `AntForest::forestSignDone` 或纯名字；这里只做尽力映射，
     * 找不到对应小项时静默跳过（不影响原有行为）。
     */
    private fun mirrorToItemState(flag: String) {
        val registry = io.github.aoguai.sesameag.data.TodayFlagRegistry
        val separator = flag.indexOf("::")
        val module = if (separator > 0) flag.substring(0, separator) else "general"
        val name = if (separator > 0) flag.substring(separator + 2) else flag
        ItemCatalog.majors().forEach { major ->
            val hit = major.items.firstOrNull { item ->
                item.isSwitch && registry.completionFieldKeys(
                    io.github.aoguai.sesameag.data.Status.INSTANCE, major.code, item.key.field,
                ).any { it.module == module && (it.name == name || name.startsWith(it.name)) }
            } ?: return@forEach
            ItemStateStore.markDoneToday(hit.key)
        }
    }
}
