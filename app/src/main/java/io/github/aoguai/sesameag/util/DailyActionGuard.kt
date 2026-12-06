package io.github.aoguai.sesameag.util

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
    }

    fun markHandled(flagPrefix: String, key: String) = markHandled(flagPrefix + key)
}
