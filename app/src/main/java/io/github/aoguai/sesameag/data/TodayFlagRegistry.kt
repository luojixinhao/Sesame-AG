package io.github.aoguai.sesameag.data

import java.io.Serializable

/** A concrete flag stored in [Status.moduleFlags]. */
data class TodayFlagKey(
    val module: String,
    val name: String,
) : Serializable

/**
 * Declarative ownership of daily flags used by the settings UI and manual reset actions.
 *
 * The storage module in status.json is not always the same as the configuration module,
 * so module resets use these rules rather than deleting one JSON object by name.
 */
object TodayFlagRegistry {
    private enum class MatchMode { EXACT_WITH_TIME_SLOTS, PREFIX }

    private data class FlagPattern(
        val module: String,
        val name: String,
        val mode: MatchMode,
        val completion: Boolean = true,
    ) {
        fun matches(flag: TodayFlagKey): Boolean = when (mode) {
            MatchMode.EXACT_WITH_TIME_SLOTS -> {
                flag.module == module && (flag.name == name || flag.name.startsWith("${name}_"))
            }
            MatchMode.PREFIX -> flag.module == module && flag.name.startsWith(name)
        }
    }

    private data class FieldBinding(
        val modelCode: String,
        val fieldCodes: Set<String>,
        val patterns: List<FlagPattern>,
    )

    private fun exact(flag: String, completion: Boolean = true): FlagPattern =
        pattern(flag, MatchMode.EXACT_WITH_TIME_SLOTS, completion)

    private fun prefix(flag: String, completion: Boolean = true): FlagPattern =
        pattern(flag, MatchMode.PREFIX, completion)

    private fun pattern(flag: String, mode: MatchMode, completion: Boolean): FlagPattern {
        val separator = flag.indexOf("::")
        return if (separator > 0) {
            FlagPattern(flag.substring(0, separator), flag.substring(separator + 2), mode, completion)
        } else {
            FlagPattern("general", flag, mode, completion)
        }
    }

    private fun binding(
        modelCode: String,
        vararg fieldCodes: String,
        patterns: List<FlagPattern>,
    ): FieldBinding = FieldBinding(modelCode, fieldCodes.toSet(), patterns)

    private val fieldBindings = listOf(
        binding("BaseModel", "customRpcScheduleEnable", patterns = listOf(prefix(StatusFlags.FLAG_CUSTOM_RPC_SCHEDULE_COUNT_PREFIX))),
        binding("AntForest", "pkEnergy", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_PK_SKIP_TODAY))),
        binding("AntForest", "robExpandCard", "robExpandCardGoal", "robExpandCardDowngrade", "robExpandCardTime",
            patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_ROB_MULTIPLIER_CARD_STOPPED))),
        binding("AntForest", "energyPvpChallenge", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_ENERGY_PVP_CHALLENGE_DONE))),
        binding("AntForest", "energyPvpQuiz", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_ENERGY_PVP_QUIZ_DONE))),
        binding("AntForest", "whackMoleMode", "whackMoleTime", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_WHACK_MOLE_EXECUTED))),
        binding("AntForest", "ecoLife", "ecoLifeOption", "ecoLifeOpen", patterns = listOf(prefix("EcoLife::"))),
        binding("AntForest", "energyRain", "energyRainTime", "energyRainChance", patterns = listOf(
            exact(StatusFlags.FLAG_FOREST_RAIN_PLAYED_TODAY),
            exact(StatusFlags.FLAG_FOREST_RAIN_GAME_TASK),
            exact(StatusFlags.FLAG_FOREST_RAIN_GRANT_EXCEED),
            prefix(StatusFlags.FLAG_FOREST_RAIN_LIMIT_TIME_CHANCE_PREFIX),
        )),
        binding("AntForest", "vitalityExchange", "vitalityExchangeList", patterns = listOf(prefix(StatusFlags.FLAG_ANTFOREST_VITALITY_EXCHANGE_LIMIT_PREFIX))),
        binding("AntForest", "forestDailyDress", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_DAILY_DRESS))),
        binding("AntForest", "receiveForestTaskAward", patterns = listOf(
            exact(StatusFlags.FLAG_FOREST_PLANT_BROWSE_DONE),
            exact(StatusFlags.FLAG_ANTFOREST_GIFT7TH_SIGN_DONE),
            exact(StatusFlags.FLAG_ANTFOREST_SIGN_DONE),
        )),
        binding("AntForest", "forestMarket", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_MARKET_CHECKIN_DONE))),
        binding("AntForest", "forestChouChouLe", "forestCharityWater", patterns = listOf(prefix(StatusFlags.FLAG_ANTFOREST_CHOUCHOULE_COMPLETED_PREFIX), prefix(StatusFlags.FLAG_ANTFOREST_CHOUCHOULE_ACTION_STOP_PREFIX))),
        binding("AntForestPatrol", "legacyPatrol", patterns = listOf(
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_CHANCE_EXCHANGE_LIMIT, completion = false),
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_TARGET, completion = false),
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_DONE_TODAY),
        )),
        binding("YouthPrivilege", "youthPrivilegeForestProps", patterns = listOf(exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_FOREST_PROPS_DONE))),
        binding("YouthPrivilege", "youthPrivilegeCheckIn", patterns = listOf(
            exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE),
            exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_NOT_TARGET, completion = false),
        )),
        binding("YouthPrivilege", "youthPrivilegeTasks", patterns = listOf(exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_TASKS_DONE))),
        binding("YouthPrivilege", "youthPrivilegeMultiDraws", patterns = listOf(exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_MULTI_DRAW_DONE))),
        binding("YouthPrivilege", "youthPrivilegeTrialPrize", patterns = listOf(
            exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE),
            exact(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_NO_RETRY, completion = false),
        )),
        binding("AntMember", "memberSign", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_SIGN_DONE))),
        binding("AntMember", "memberTask", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_TASK_EMPTY_TODAY),
            exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_FLOATING_BALL_FAILED_TODAY, completion = false),
        )),
        binding("AntMember", "memberSignPageTask", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_SIGN_PAGE_DONE),
        )),
        binding("AntMember", "memberSignInAdTask", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_SIGN_IN_AD_DONE),
        )),
        binding("AntMember", "yebExpGold", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_YEB_EXP_GOLD_DONE),
            prefix(StatusFlags.FLAG_ANTMEMBER_YEB_EXP_GOLD_TASK_PREFIX, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_YEB_EXP_GOLD_SIGN_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_YEB_EXP_GOLD_VOUCHER_CONVERT_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_YEB_EXP_GOLD_EXCHANGE_DONE, completion = false),
        )),
        binding("AntMember", "CollectStickers", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_STICKERS_DONE))),
        binding("AntMember", "billBlockWorld", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_BILL_BLOCK_WORLD_DONE))),
        binding("AntMember", "memberPointExchangeBenefit", "memberPointExchangeBenefitList", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_MEMBER_BENEFIT_REFRESH_DONE))),
        binding("AntMember", "beanExchangeRight", "beanExchangeRightList", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_BEAN_EXCHANGE_DONE))),
        binding("AntMember", "enableGameCenter", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_DONE),
            exact(StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_BASE_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_SIGN_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_GAME_CENTER_P2E_SIGN_DONE, completion = false),
        )),
        binding("AntMember", "beanSignIn", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_BEAN_SIGN_DONE))),
        binding("AntMember", "beanDrawPrize", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_BEAN_DRAW_PRIZE_DONE))),
        binding("AntMember", "collectInsuredGold", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_INSURED_GOLD_DONE),
            prefix(StatusFlags.FLAG_ANTMEMBER_INSURED_TASK_CENTER_DONE_PREFIX, completion = false),
        )),
        binding("AntMember", "merchantSign", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_MERCHANT_SIGN_DONE))),
        binding("AntMember", "merchantMoreTask", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_MERCHANT_MORE_TASK_DONE))),
        binding("AntMember", "merchantKmdk", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_MERCHANT_KMDK_DONE),
            exact(StatusFlags.FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNIN_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNUP_DONE, completion = false),
        )),
        binding("AntMember", "enableGoldTicket", patterns = listOf(
            exact(StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_DONE),
            exact(StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_SIGN_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_HOME_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_WELFARE_DONE, completion = false),
        )),
        binding("AntMember", "enableGoldTicketConsume", patterns = listOf(exact(StatusFlags.FLAG_ANTMEMBER_GOLD_TICKET_CONSUME_DONE))),
        binding("MyBankWelfare", "myBankWelfareSign", patterns = listOf(exact(StatusFlags.FLAG_MYBANK_WELFARE_SIGN_DONE))),
        binding("MyBankWelfare", "myBankWelfareExchange", "myBankWelfareExchangeList", patterns = listOf(exact(StatusFlags.FLAG_MYBANK_WELFARE_EXCHANGE_REFRESH_DONE))),
        binding("MyBankWelfare", "myBankWelfareTask", patterns = listOf(exact(StatusFlags.FLAG_MYBANK_WELFARE_TASKS_DONE))),
        binding("AntSesameCredit", "sesameTask", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_TASK_DONE),
            exact(StatusFlags.FLAG_SESAME_DO_ALL_AVAILABLE_TASK, completion = false),
            prefix(StatusFlags.FLAG_SESAME_DO_ALL_AVAILABLE_TASK + "::", completion = false),
            exact(StatusFlags.FLAG_SESAME_JOIN_LIMIT_REACHED, completion = false),
            prefix(StatusFlags.FLAG_SESAME_TASK_ACTION_STOP_PREFIX, completion = false),
        )),
        binding("AntSesameCredit", "sesameSplitActivity", patterns = listOf(
            prefix(StatusFlags.FLAG_SESAME_SPLIT_SIGNED_PREFIX),
        )),
        binding("AntSesameCredit", "sesameAchievements", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_ACHIEVEMENTS_DONE),
        )),
        binding("AntSesameCredit", "sesameAlchemy", "sesameAlchemyConsume", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_ALCHEMY_DONE),
            exact(StatusFlags.FLAG_SESAME_ALCHEMY_TASKS_DONE, completion = false),
            exact(StatusFlags.FLAG_SESAME_ALCHEMY_CHECKIN_DONE, completion = false),
            exact(StatusFlags.FLAG_SESAME_ALCHEMY_TIME_LIMIT_DONE, completion = false),
            exact(StatusFlags.FLAG_SESAME_ALCHEMY_NEXT_DAY_AWARD, completion = false),
            prefix(StatusFlags.FLAG_SESAME_ALCHEMY_ACTION_STOP_PREFIX, completion = false),
        )),
        binding("AntSesameCredit", "enableZhimaTree", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_ZHIMA_TREE_TASK_HANDLED_TODAY),
            prefix(StatusFlags.FLAG_SESAME_ZHIMA_TREE_ACTION_STOP_PREFIX, completion = false),
        )),
        binding("AntSesameCredit", "collectSesame", "collectSesameWithOneClick", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_COLLECT_DONE),
        )),
        binding("AntSesameCredit", "sesameGrainExchange", "sesameGrainExchangeList", patterns = listOf(
            exact(StatusFlags.FLAG_SESAME_GRAIN_EXCHANGE_DONE),
            prefix(StatusFlags.FLAG_SESAME_GRAIN_EXCHANGE_DONE + "::", completion = false),
        )),
        binding("AntSports", "sportsTasks", patterns = listOf(
            exact(StatusFlags.FLAG_ANTSPORTS_TASKS_ALL_DONE),
            exact(StatusFlags.FLAG_ANTSPORTS_DAILY_TASKS_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_MOTION_DAILY_QUIZ_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_MOTION_QUIZ_HEALTH_CONFIRMED, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_MOTION_QUIZ_GREEN_CONFIRMED, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_MOTION_QUIZ_WELFARE_CONFIRMED, completion = false),
        )),
        binding("AntSports", "tiyubiz", patterns = listOf(
            exact(StatusFlags.FLAG_ANTSPORTS_TIYUBIZ_DONE),
            exact(StatusFlags.FLAG_ANTSPORTS_DAILY_SIGN_GROUP_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_DAILY_GROUP_DONE, completion = false),
        )),
        binding("AntSports", "receiveCoinAsset", patterns = listOf(exact(StatusFlags.FLAG_ANTSPORTS_COIN_BUBBLE_DONE))),
        binding("AntSports", "trainFriend", "zeroCoinLimit", patterns = listOf(exact(StatusFlags.FLAG_ANTSPORTS_TRAIN_FRIEND_ZERO_COIN_COUNT, completion = false))),
        binding("AntSports", "threeHoursDonate", "threeHoursDonateTier", "threeHoursDonateCount", patterns = listOf(
            exact(StatusFlags.FLAG_THREE_HOURS_DONATE_COUNT, completion = false),
            prefix(StatusFlags.FLAG_THREE_HOURS_DONATE_COUNT + "::", completion = false),
            exact(StatusFlags.FLAG_THREE_HOURS_DONATE_NO_REWARD),
            exact(StatusFlags.FLAG_THREE_HOURS_DONATE_DONE),
        )),
        binding("AntSports", "threeHoursVote", "threeHoursVoteStrategy", patterns = listOf(exact(StatusFlags.FLAG_THREE_HOURS_VOTE_DONE))),
        binding("AntSports", "threeHoursWish", patterns = listOf(exact(StatusFlags.FLAG_THREE_HOURS_WISH_DONE))),
        binding("AntSports", "threeHoursSteps", patterns = listOf(exact(StatusFlags.FLAG_THREE_HOURS_STEPS_DONE))),
        binding("AntSports", "syncStepCount", patterns = listOf(exact(StatusFlags.FLAG_ANTSPORTS_SYNC_STEP_DONE))),
        binding("AntSports", "walkReviveSteps", "walkReviveTask", patterns = listOf(exact(StatusFlags.FLAG_ANTSPORTS_ROUTE_REVIVE_TRIED))),
        binding("AntSports", "neverlandGrid", "neverlandGridStepCount", patterns = listOf(
            exact(StatusFlags.FLAG_ANTSPORTS_NEVERLAND_ENERGY_LIMIT),
            exact(StatusFlags.FLAG_ANTSPORTS_NEVERLAND_GRID_DONE),
            exact(StatusFlags.FLAG_NEVERLAND_STEP_COUNT, completion = false),
        )),
        binding("AntSports", "neverlandTask", patterns = listOf(
            exact(StatusFlags.FLAG_ANTSPORTS_NEVERLAND_TASK_DONE),
            exact(StatusFlags.FLAG_NEVERLAND_SIGN_DONE, completion = false),
            exact(StatusFlags.FLAG_ANTSPORTS_TASK_CENTER_DONE, completion = false),
            exact(StatusFlags.FLAG_NEVERLAND_LIGHT_FEEDS_DONE, completion = false),
            prefix(StatusFlags.FLAG_NEVERLAND_TASK_SUBMITTED_PREFIX, completion = false),
            prefix(StatusFlags.FLAG_NEVERLAND_TASK_DONE_PREFIX, completion = false),
        )),
        binding("AntSports", "neverlandAutoReward", "neverlandPreferMedal", patterns = listOf(prefix(StatusFlags.FLAG_NEVERLAND_REWARD_UNAVAILABLE_PREFIX))),
        binding("AntCooperate", "teamCooperateWaterNum", patterns = listOf(exact(StatusFlags.FLAG_TEAM_WATER_DAILY_COUNT, completion = false))),
        binding("AntCooperate", "cooperateSendCooperateBeckon", patterns = listOf(exact(StatusFlags.FLAG_ANTCOOPERATE_BECKON_DONE))),
        binding("AntCooperate", "loveCooperateWater", "loveCooperateWaterNum", patterns = listOf(exact(StatusFlags.FLAG_ANTCOOPERATE_LOVE_TEAM_WATER))),
        binding("AntOcean", "cleanOcean", "cleanOceanType", "cleanOceanList", patterns = listOf(exact(StatusFlags.FLAG_ANTOCEAN_HELP_CLEAN_ALL_FRIEND_LIMIT))),
        binding("AntOcean", "dailyOceanTask", patterns = listOf(
            exact(StatusFlags.FLAG_ANTOCEAN_TASKS_DONE),
            prefix(StatusFlags.FLAG_ANTOCEAN_ACTION_STOP_PREFIX),
        )),
        binding("AntOcean", "aiFishEnable", "aiFishAutoTask", patterns = listOf(prefix(StatusFlags.FLAG_ANTOCEAN_AIFISH_ACTION_STOP_PREFIX))),
        binding("AntOcean", "aiFishEnable", patterns = listOf(exact(StatusFlags.FLAG_ANTOCEAN_AIFISH_APPRAISE_LIMIT))),
        binding("AntDodo", "scratchCard", patterns = listOf(exact(StatusFlags.FLAG_ANTDODO_SCRATCH_DONE))),
        binding("EcoProtection", "ancientTreeCityCodeList", "ancientTreeOnlyWeek", patterns = listOf(exact(StatusFlags.FLAG_ECOPROTECTION_ANCIENT_TREE_DONE))),
        binding("AntForest", "forestRead", patterns = listOf(exact(StatusFlags.FLAG_ANTFOREST_READ_DONE))),
        binding("AntOrchard", "receiveOrchardTaskAward", patterns = listOf(
            exact(StatusFlags.FLAG_ANTORCHARD_TASKS_DONE),
            prefix(StatusFlags.FLAG_ANTORCHARD_HOME_GAME_DONE_PREFIX),
        )),
        // 七日礼包是独立小项：之前误挂在 receiveOrchardTaskAward 上，
        // 导致领了礼包却把“任务领奖”标完成，而“七日礼包”永远未完成。
        binding("AntOrchard", "receiveSevenDayGift", patterns = listOf(exact(StatusFlags.FLAG_ANTORCHARD_LOTTERY_PLUS_RECEIVED))),
        binding("AntOrchard", "orchardSpreadManureCount", patterns = listOf(exact(StatusFlags.FLAG_ANTORCHARD_SPREAD_MANURE_COUNT))),
        binding("AntOrchard", "orchardSpreadManureCountYeb", patterns = listOf(exact(StatusFlags.FLAG_ANTORCHARD_SPREAD_MANURE_COUNT_YEB))),
        // 只有任务列表、矿工、乐园与浮动金豆全部确认完成才代表整个“金豆夺宝”小项完成；
        // 签到、求签、商城兑换计数只是当日状态明细，不能单独把小项标成完成。
        binding("GoldenBeanTreasure", "goldenBeanTreasure", patterns = listOf(
            exact(StatusFlags.FLAG_GOLDEN_BEAN_TASKS_DONE),
            exact(StatusFlags.FLAG_GOLDEN_BEAN_FORTUNE_DRAWN, completion = false),
            exact(StatusFlags.FLAG_GOLDEN_BEAN_SIGN_DONE, completion = false),
            exact(StatusFlags.FLAG_GOLDEN_BEAN_STALL_RESUMED, completion = false),
            pattern(StatusFlags.FLAG_GOLDEN_BEAN_TASK_ACTION_STOP_PREFIX, MatchMode.PREFIX, completion = false),
            pattern(StatusFlags.FLAG_GOLDEN_BEAN_GAME_ACTION_STOP_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("GoldenBeanTreasure", "goldenBeanMallExchange", "goldenBeanMallExchangeList", patterns = listOf(
            pattern(StatusFlags.FLAG_GOLDEN_BEAN_MALL_EXCHANGE_COUNT_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("GoldenBeanTreasure", "goldenBeanManureExchangeDailyReserveAmount", patterns = listOf(exact(StatusFlags.FLAG_GOLDEN_BEAN_MANURE_EXCHANGE_AMOUNT))),
        binding("GoldenBeanTreasure", "goldenBeanSesameExchangeDailyBeanAmount", patterns = listOf(exact(StatusFlags.FLAG_GOLDEN_BEAN_ZHIMA_EXCHANGE_BEAN_AMOUNT))),
        binding("AntStall", "stallThrowManure", patterns = listOf(exact(StatusFlags.FLAG_ANTSTALL_THROW_MANURE_LIMIT))),
        binding("AntStall", "stallAutoTask", patterns = listOf(exact(StatusFlags.FLAG_ANTSTALL_TASKS_DONE))),
        binding("AntStall", "roadmap", patterns = listOf(
            exact(StatusFlags.FLAG_ANTSTALL_ROADMAP_CHECKED_TODAY),
            prefix(StatusFlags.FLAG_ANTSTALL_ROADMAP_VISITED_PREFIX),
        )),
        binding("AntStall", "stallDonate", patterns = listOf(exact(StatusFlags.FLAG_ANTSTALL_DONATE_DONE))),
        binding("AntStall", "stallAssistFriend", patterns = listOf(exact(StatusFlags.FLAG_ANTSTALL_ASSIST_DONE))),
        binding("AntStall", "stallAutoTicket", patterns = listOf(exact(StatusFlags.FLAG_ANTSTALL_TICKET_DONE))),
        binding("AntFarm", "enableDdrawGameCenterAward", patterns = listOf(
            pattern(StatusFlags.FLAG_FARM_GAME_CENTER_ACTION_STOP_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("AntFarm", "loveChickenGathering", patterns = listOf(
            pattern(StatusFlags.FLAG_FARM_LOVE_CHICKEN_DAILY_STOP_PREFIX, MatchMode.PREFIX, completion = false),
            exact(StatusFlags.FLAG_FARM_DONATION_COMPETITION_UNAVAILABLE, completion = false),
        )),
        binding("AntFarm", "doFarmTask", patterns = listOf(
            pattern(StatusFlags.FLAG_FARM_TASK_LIMIT_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        // 这些是「某项达到上限」的计数标记，不能证明整个小项已完成。
        binding("AntFarm", "paradiseCoinExchangeBenefit", "paradiseCoinExchangeBenefitList", patterns = listOf(
            pattern(StatusFlags.FLAG_FARM_PARADISE_COIN_EXCHANGE_LIMIT_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("AntFarm", "enableChouchoule", patterns = listOf(
            prefix(StatusFlags.FLAG_FARM_CHOUCHOULE_FINISHED),
            pattern(StatusFlags.FLAG_FARM_CHOUCHOULE_LIMITED_ENDED_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("AntFarm", "recordFarmGame", patterns = listOf(exact(StatusFlags.FLAG_FARM_GAME_FINISHED))),
        binding("AntFarm", "listOrnaments", patterns = listOf(exact(StatusFlags.FLAG_FARM_ORNAMENT_DRESSED))),
        binding("AntFarm", "diaryTietze", patterns = listOf(exact(StatusFlags.FLAG_FARM_DIARY_TIETIE_DONE))),
        binding("AntFarm", "aiKitchenShareFriendList", patterns = listOf(
            exact(StatusFlags.FLAG_FARM_AI_KITCHEN_SHARE_DAILY_COUNT, completion = false),
            pattern(StatusFlags.FLAG_FARM_AI_KITCHEN_SHARE_FRIEND_COUNT_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("AntFarm", "feedFriendAnimalList", patterns = listOf(
            pattern(StatusFlags.FLAG_FARM_FEED_FRIEND_LIMIT_PREFIX, MatchMode.PREFIX, completion = false),
            exact(StatusFlags.FLAG_FARM_FEED_FRIEND_LIMIT, completion = false),
        )),
        binding("AntFarm", "family", "familyOptions", patterns = listOf(exact(StatusFlags.FLAG_FARM_FAMILY_SIGNED), exact(StatusFlags.FLAG_FARM_FAMILY_SLEEP_TOGETHER), exact(StatusFlags.FLAG_FARM_FAMILY_DELIVER_MSG_SEND), exact(StatusFlags.FLAG_FARM_FAMILY_SHARE_TO_FRIENDS), exact(StatusFlags.FLAG_FARM_INVITE_FRIEND_VISIT_FAMILY), exact(StatusFlags.FLAG_FARM_FAMILY_DONATE_STEP_DONE), prefix(StatusFlags.FLAG_FARM_FAMILY_DECORATION_CHECK_DONE_PREFIX), prefix(StatusFlags.FLAG_FARM_FAMILY_MEAL_PREFIX))),
        binding("AntFarm", "useAccelerateTool", "remainingTime", "accelerateToolDailyLimit", patterns = listOf(exact(StatusFlags.FLAG_FARM_ACCELERATE_LIMIT))),
        binding("AntFarm", "useSpecialFood", "useSpecialFoodCount", patterns = listOf(
            exact(StatusFlags.FLAG_FARM_SPECIAL_FOOD_LIMIT, completion = false),
            exact(StatusFlags.FLAG_FARM_SPECIAL_FOOD_DAILY_COUNT, completion = false),
            pattern(StatusFlags.FLAG_FARM_UNUSABLE_CUISINE_PREFIX, MatchMode.PREFIX, completion = false),
        )),
        binding("AntFarm", "activitySpecialFoodCount", "loveChickenTrySpecialFood", patterns = listOf(exact(StatusFlags.FLAG_FARM_SPECIAL_FOOD_ACTIVITY_LIMIT), exact(StatusFlags.FLAG_FARM_SPECIAL_FOOD_ACTIVITY_DAILY_COUNT), prefix(StatusFlags.FLAG_FARM_UNUSABLE_CUISINE_PREFIX))),
        binding("AntFarm", "donation", patterns = listOf(prefix(StatusFlags.FLAG_FARM_DAILY_DONATION_DONE_PREFIX), prefix(StatusFlags.FLAG_FARM_DONATION_COUNT))),
        binding("GreenFinance", "greenFinanceLsxd", patterns = listOf(exact(StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX + "lsxd"))),
        binding("GreenFinance", "greenFinanceLscg", patterns = listOf(exact(StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX + "lscg"))),
        binding("GreenFinance", "greenFinanceLswl", patterns = listOf(exact(StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX + "lswl"))),
        binding("GreenFinance", "greenFinanceLsbg", patterns = listOf(exact(StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX + "lsbg"))),
        binding("GreenFinance", "greenFinanceWdxd", patterns = listOf(exact(StatusFlags.FLAG_GREEN_FINANCE_TICK_DONE_PREFIX + "wdxd"))),
    )

    private val modulePatterns = mapOf(
        "AntForest" to listOf(prefix("AntForest::"), prefix("forest::"), prefix("antForest::"), prefix("EcoLife::"), prefix("EcoLifeNotify::")),
        "YouthPrivilege" to listOf(prefix("YouthPrivilege::")),
        "AntMember" to listOf(prefix("AntMember::"), prefix("memberBenefit::")),
        "MyBankWelfare" to listOf(prefix("MyBankWelfare::")),
        "AntSesameCredit" to listOf(prefix("AntSesameCredit::")),
        "AntSports" to listOf(prefix("AntSports::"), prefix("Flag_AntSports_"), prefix("FLAG_ANTSPORTS_"), prefix("Flag_Neverland_")),
        "AntCooperate" to listOf(prefix("love::"), prefix("AntCooperate::"), exact(StatusFlags.FLAG_TEAM_WATER_DAILY_COUNT)),
        "AntOcean" to listOf(prefix("AntOcean::"), prefix("Ocean::")),
        "AntDodo" to listOf(prefix("AntDodo::")),
        "EcoProtection" to listOf(prefix("EcoProtection::")),
        "AntForestPatrol" to listOf(
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_CHANCE_EXCHANGE_LIMIT, completion = false),
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_TARGET, completion = false),
            exact(StatusFlags.FLAG_ANTFOREST_PATROL_DONE_TODAY),
        ),
        "AntOrchard" to listOf(prefix("AntOrchard::"), prefix("orchard::"), prefix("Flag_Antorchard_"), prefix("FLAG_Antorchard_"), prefix("ANTORCHARD_")),
        "GoldenBeanTreasure" to listOf(prefix("GoldenBeanTreasure::"), exact(StatusFlags.FLAG_GOLDEN_BEAN_MANURE_EXCHANGE_AMOUNT), exact(StatusFlags.FLAG_GOLDEN_BEAN_ZHIMA_EXCHANGE_BEAN_AMOUNT)),
        "AntStall" to listOf(prefix("AntStall::"), prefix("stall::"), prefix("Flag_AntStall_")),
        "AntFarm" to listOf(prefix("AntFarm::"), prefix("antFarm::"), prefix("farm::"), prefix("farmQuestion::")),
        "BaseModel" to listOf(prefix("OnceDaily::"), prefix("customRpcSchedule::"), prefix("friendCenter::")),
        "GreenFinance" to listOf(prefix("GreenFinance::")),
    )

    fun fieldKeys(status: Status, modelCode: String, fieldCode: String): Set<TodayFlagKey> =
        keysFor(status, fieldBindings
            .filter { it.modelCode == modelCode && fieldCode in it.fieldCodes }
            .flatMap { it.patterns })

    /** 只返回能证明“今日已完成”的标记，排除计数型进度标记。 */
    fun completionFieldKeys(status: Status, modelCode: String, fieldCode: String): Set<TodayFlagKey> =
        keysFor(status, fieldBindings
            .filter { it.modelCode == modelCode && fieldCode in it.fieldCodes }
            .flatMap { it.patterns.filter(FlagPattern::completion) })

    fun moduleKeys(status: Status, modelCode: String): Set<TodayFlagKey> =
        keysFor(status, modulePatterns[modelCode].orEmpty())

    private fun keysFor(status: Status, patterns: List<FlagPattern>): Set<TodayFlagKey> {
        if (patterns.isEmpty()) return emptySet()
        return buildSet {
            status.moduleFlags.forEach { (module, flags) ->
                flags.keys.forEach { name ->
                    val key = TodayFlagKey(module, name)
                    if (patterns.any { it.matches(key) }) add(key)
                }
            }
        }
    }
}
