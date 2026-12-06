package io.github.aoguai.sesameag.data

/**
 * [LOCAL FEATURE] 每日单次动作目录。
 *
 * 集中登记“每天最多做一次、做完当天不再重复”的动作，把 [StatusFlags] 里的当日标记
 * 映射成可读名称，供状态导出与 dashboard 展示“今日已完成的一次性任务”。
 *
 * 约束：只登记真正按天闭环的动作。按次数/进度推进的动作（施肥次数、浇水次数、
 * 浏览累计等）不在此列，避免把“未做完”误报成“已完成”。
 */
object DailyActionCatalog {

    /**
     * @param module 展示用业务模块名
     * @param action 展示用动作名
     * @param flag 当日标记的完整 key；[withSuffix] 为 true 时按前缀匹配
     * @param withSuffix 标记可能带业务后缀（场景 / 片区 / 轮次）
     */
    data class Entry(
        val module: String,
        val action: String,
        val flag: String,
        val withSuffix: Boolean = false,
    )

    private val exactEntries: List<Entry> = listOf(
        // 森林
        Entry("蚂蚁森林", "签到", StatusFlags.FLAG_ANTFOREST_SIGN_DONE),
        Entry("蚂蚁森林", "七日礼包", StatusFlags.FLAG_ANTFOREST_GIFT7TH_SIGN_DONE),
        Entry("蚂蚁森林", "集市知识打卡", StatusFlags.FLAG_ANTFOREST_MARKET_CHECKIN_DONE),
        Entry("蚂蚁森林", "森林装扮", StatusFlags.FLAG_ANTFOREST_DAILY_DRESS),
        Entry("蚂蚁森林", "6秒拼手速", StatusFlags.FLAG_ANTFOREST_WHACK_MOLE_EXECUTED),
        Entry("蚂蚁森林", "光盘行动", StatusFlags.FLAG_ANTFOREST_ECOLIFE_PHOTO_GUANGPAN),
        Entry("蚂蚁森林", "无纸阅读", StatusFlags.FLAG_ANTFOREST_READ_DONE),
        Entry("蚂蚁森林", "绿植浏览", StatusFlags.FLAG_FOREST_PLANT_BROWSE_DONE),
        // 保护地巡护
        Entry("保护地巡护", "今日巡护", StatusFlags.FLAG_ANTFOREST_PATROL_DONE_TODAY),
        // 青春特权
        Entry("青春特权", "签到", StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE),
        Entry("青春特权", "森林道具", StatusFlags.FLAG_YOUTH_PRIVILEGE_FOREST_PROPS_DONE),
        Entry("青春特权", "任务", StatusFlags.FLAG_YOUTH_PRIVILEGE_TASKS_DONE),
        Entry("青春特权", "体验金", StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE),
        // 会员
        Entry("会员", "会员签到", StatusFlags.FLAG_ANTMEMBER_MEMBER_SIGN_DONE),
        Entry("会员", "游戏中心签到", StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_SIGN_DONE),
        Entry("会员", "赚现金签到", StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_P2E_SIGN_DONE),
        Entry("会员", "安心豆签到", StatusFlags.FLAG_ANTMEMBER_BEAN_SIGN_DONE),
        Entry("会员", "安心豆抽奖", StatusFlags.FLAG_ANTMEMBER_BEAN_DRAW_PRIZE_DONE),
        Entry("会员", "蚂蚁保保障金", StatusFlags.FLAG_ANTMEMBER_INSURED_GOLD_DONE),
        Entry("会员", "商家签到", StatusFlags.FLAG_ANTMEMBER_MERCHANT_SIGN_DONE),
        Entry("会员", "开门打卡签到", StatusFlags.FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNIN_DONE),
        Entry("会员", "开门打卡报名", StatusFlags.FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNUP_DONE),
        Entry("会员", "黄金票签到", StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_SIGN_DONE),
        Entry("会员", "账单贴纸", StatusFlags.FLAG_ANTMEMBER_STICKERS_DONE),
        // 网商银行
        Entry("网商银行", "福利金签到", StatusFlags.FLAG_MYBANK_WELFARE_SIGN_DONE),
        // 芝麻信用
        Entry("芝麻信用", "芝麻粒福利签到", StatusFlags.FLAG_SESAME_ZML_CHECKIN_DONE),
        Entry("芝麻信用", "炼金签到", StatusFlags.FLAG_SESAME_ALCHEMY_CHECKIN_DONE),
        Entry("芝麻信用", "炼金次日奖励", StatusFlags.FLAG_SESAME_ALCHEMY_NEXT_DAY_AWARD),
        Entry("芝麻信用", "芝麻粒领取", StatusFlags.FLAG_SESAME_COLLECT_DONE),
        Entry("芝麻信用", "芝麻树任务", StatusFlags.FLAG_SESAME_ZHIMA_TREE_TASK_HANDLED_TODAY),
        Entry("芝麻信用", "芝麻粒兑换", StatusFlags.FLAG_SESAME_GRAIN_EXCHANGE_DONE),
        // 运动
        Entry("运动", "运动签到", StatusFlags.FLAG_ANTSPORTS_CHECK_IN_HANDLED_TODAY),
        Entry("运动", "步数同步", StatusFlags.FLAG_ANTSPORTS_SYNC_STEP_DONE),
        Entry("运动", "运动问答", StatusFlags.FLAG_ANTSPORTS_MOTION_DAILY_QUIZ_DONE),
        Entry("运动", "健康岛签到", StatusFlags.FLAG_NEVERLAND_SIGN_DONE),
        Entry("运动", "文体中心每日签到组", StatusFlags.FLAG_ANTSPORTS_DAILY_SIGN_GROUP_DONE),
        Entry("运动", "文体中心每日任务组", StatusFlags.FLAG_ANTSPORTS_DAILY_GROUP_DONE),
        Entry("运动", "首页金币气泡", StatusFlags.FLAG_ANTSPORTS_COIN_BUBBLE_DONE),
        Entry("运动", "人人3小时捐步", StatusFlags.FLAG_THREE_HOURS_STEPS_DONE),
        Entry("运动", "人人3小时投票", StatusFlags.FLAG_THREE_HOURS_VOTE_DONE),
        Entry("运动", "人人3小时心愿", StatusFlags.FLAG_THREE_HOURS_WISH_DONE),
        // 庄园
        Entry("蚂蚁庄园", "庄园签到", StatusFlags.FLAG_FARM_SIGNED),
        Entry("蚂蚁庄园", "家庭签到", StatusFlags.FLAG_FARM_FAMILY_SIGNED),
        Entry("蚂蚁庄园", "家庭一起睡觉", StatusFlags.FLAG_FARM_FAMILY_SLEEP_TOGETHER),
        Entry("蚂蚁庄园", "家庭道早安", StatusFlags.FLAG_FARM_FAMILY_DELIVER_MSG_SEND),
        Entry("蚂蚁庄园", "家庭分享", StatusFlags.FLAG_FARM_FAMILY_SHARE_TO_FRIENDS),
        Entry("蚂蚁庄园", "家庭捐步", StatusFlags.FLAG_FARM_FAMILY_DONATE_STEP_DONE),
        Entry("蚂蚁庄园", "七日礼包", StatusFlags.FLAG_FARM_LOTTERY_PLUS_RECEIVED),
        Entry("蚂蚁庄园", "小游戏改分", StatusFlags.FLAG_FARM_GAME_FINISHED),
        Entry("蚂蚁庄园", "庄园答题", StatusFlags.FLAG_FARM_QUESTION_ANSWERED),
        // 农场
        Entry("农场", "签到", StatusFlags.FLAG_ANTORCHARD_SIGN_DONE),
        Entry("农场", "七日礼包", StatusFlags.FLAG_ANTORCHARD_LOTTERY_PLUS_RECEIVED),
        Entry("农场", "回访奖励", StatusFlags.FLAG_ANTORCHARD_WIDGET_DAILY_AWARD),
        Entry("农场", "摇钱树", StatusFlags.FLAG_ANTORCHARD_MONEY_TREE_COLLECTED),
        Entry("农场", "营地接管", StatusFlags.FLAG_ANTORCHARD_CAMP_TAKEOVER_DONE),
        // 新村 / 金豆 / 物种 / 合种
        Entry("新村", "签到", StatusFlags.FLAG_ANTSTALL_SIGN_DONE),
        Entry("新村", "村庄升级", StatusFlags.FLAG_ANTSTALL_ROADMAP_CHECKED_TODAY),
        Entry("金豆夺宝", "签到", StatusFlags.FLAG_GOLDEN_BEAN_SIGN_DONE),
        Entry("金豆夺宝", "求签", StatusFlags.FLAG_GOLDEN_BEAN_FORTUNE_DRAWN),
        Entry("神奇物种", "每日抽卡", StatusFlags.FLAG_ANTDODO_DAILY_COLLECT_DONE),
        Entry("合种", "真爱合种浇水", StatusFlags.FLAG_ANTCOOPERATE_LOVE_TEAM_WATER),
    )

    /** 标记带业务后缀的动作。 */
    private val suffixedEntries: List<Entry> = listOf(
        Entry("绿色经营", "签到", StatusFlags.FLAG_GREEN_FINANCE_SIGN_DONE_PREFIX, withSuffix = true),
        Entry("绿色经营", "分类打卡", StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX, withSuffix = true),
        Entry("农场", "每日肥料礼盒", StatusFlags.FLAG_ANTORCHARD_DAILY_FERTILIZER_DONE + "::", withSuffix = true),
        Entry("芝麻信用", "瓜分报名", StatusFlags.FLAG_SESAME_SPLIT_SIGNED_PREFIX, withSuffix = true),
        Entry("会员", "新任务中心签到", StatusFlags.FLAG_SESAME_ZML_CHECKIN_DONE + "::", withSuffix = true),
    )

    data class Completion(
        val module: String,
        val action: String,
        val detail: String = "",
    )

    /**
     * 从当日标记中解析已完成的一次性动作。
     *
     * @param flags [Status.moduleFlags]：模块 → 标记名 → 计数。
     */
    fun completed(flags: Map<String, Map<String, Int>>): List<Completion> {
        if (flags.isEmpty()) return emptyList()

        val found = linkedMapOf<String, MutableList<String>>()

        fun add(
            entry: Entry,
            detail: String = "",
        ) {
            val key = "${entry.module}\u0000${entry.action}"
            val details = found.getOrPut(key) { mutableListOf() }
            if (detail.isNotBlank() && detail !in details) details += detail
        }

        fun hasFlag(flag: String): Boolean {
            val separator = flag.indexOf("::")
            val module = if (separator > 0) flag.substring(0, separator) else "general"
            val name = if (separator > 0) flag.substring(separator + 2) else flag
            return flags[module]?.containsKey(name) == true
        }

        for (entry in exactEntries) {
            if (hasFlag(entry.flag)) add(entry)
        }

        for (entry in suffixedEntries) {
            val separator = entry.flag.indexOf("::")
            if (separator <= 0) continue
            val module = entry.flag.substring(0, separator)
            val namePrefix = entry.flag.substring(separator + 2)
            val moduleFlags = flags[module] ?: continue
            for (key in moduleFlags.keys) {
                if (!key.startsWith(namePrefix)) continue
                val detail = key.removePrefix(namePrefix)
                if (detail.isBlank()) continue
                add(entry, detail)
            }
        }

        return found.map { (key, details) ->
            val parts = key.split('\u0000', limit = 2)
            Completion(
                module = parts[0],
                action = parts.getOrElse(1) { "" },
                detail = details.joinToString("、"),
            )
        }
    }
}
