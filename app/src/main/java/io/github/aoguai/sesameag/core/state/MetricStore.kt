package io.github.aoguai.sesameag.core.state

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.aoguai.sesameag.storage.StoreAccess
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.maps.UserMap
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * [LOCAL FEATURE] 业务指标存储。
 *
 * 落盘位置：`config/<账号>/lxself-metrics.json`，供 dashboard 展示余额类与当日类数据。
 *
 * 与旧 `config/runtime-metrics.json` 的区别：
 * - 按账号隔离（旧版是全局单文件，多账号会互相覆盖）；
 * - 余额类跨天保留，当日类按 `dayKey` 清零；
 * - 只写入，不触发任何配置变更。
 */
object MetricStore {
    private const val TAG = "MetricStore"
    const val FILE_NAME = "lxself-metrics.json"

    /** 指标键：`分组.名称`，如 `forest.currentEnergy`。 */
    object Keys {
        // 森林
        const val FOREST_TODAY_OBTAINED = "forest.todayObtained"
        const val FOREST_TODAY_ROBBED = "forest.todayRobbed"
        const val FOREST_CURRENT_ENERGY = "forest.currentEnergy"
        const val FOREST_TODAY_COLLECTED = "forest.todayCollected"
        const val FOREST_TODAY_HELPED = "forest.todayHelped"
        const val FOREST_TODAY_WATERED = "forest.todayWatered"
        /** 今日能量雨结算获得（g）。 */
        const val FOREST_ENERGY_RAIN_TODAY = "forest.energyRainToday"
        /** 今日打地鼠结算获得（g）。 */
        const val FOREST_WHACK_MOLE_TODAY = "forest.whackMoleToday"
        /** 今日森林乐园开宝箱获得（g）。 */
        const val FOREST_LEYUAN_ENERGY_TODAY = "forest.leyuanEnergyToday"
        /** 今日其他来源获得 = 今日获得 - 能量雨 - 打地鼠 - 乐园；导出时派生，不落盘。 */
        const val FOREST_OTHER_OBTAINED_TODAY = "forest.otherObtainedToday"

        // 合种
        const val COOPERATE_PLANTS_TOTAL = "cooperate.plantsTotal"
        const val COOPERATE_NORMAL_WATERED_TODAY = "cooperate.normalWateredToday"
        const val COOPERATE_BECKON_TODAY = "cooperate.beckonToday"
        const val COOPERATE_LOVE_TODAY = "cooperate.loveToday"
        const val COOPERATE_LOVE_TARGET = "cooperate.loveTarget"
        const val COOPERATE_TEAM_TODAY = "cooperate.teamToday"
        const val COOPERATE_TEAM_TARGET = "cooperate.teamTarget"
        const val COOPERATE_TEAM_TOTAL = "cooperate.teamTotal"
        const val COOPERATE_TEAM_TOTAL_LIMIT = "cooperate.teamTotalLimit"

        // 农场
        const val FARM_FERTILIZER_BALANCE = "farm.fertilizerBalance"
        const val FARM_FERTILIZER_GAINED_TODAY = "farm.fertilizerGainedToday"
        const val FARM_MANURE_SPREAD_TODAY = "farm.manureSpreadToday"
        const val FARM_MANURE_SPREAD_TODAY_YEB = "farm.manureSpreadTodayYeb"
        const val FARM_TREE_LEVEL = "farm.treeLevel"
        const val FARM_GROWN_UP_TIMES = "farm.grownUpTimes"
        const val FARM_UNEXCHANGED_TIMES = "farm.unexchangedTimes"
        const val FARM_CHOUCHOULE_DRAW_TODAY = "farm.chouchouleDrawToday"
        const val FARM_ASSIST_TODAY = "farm.assistToday"

        // 庄园
        const val FARM_FAMILY_TODAY_INTIMATE = "farm.familyTodayIntimate"
        const val FARM_FAMILY_TOTAL_INTIMATE = "farm.familyTotalIntimate"

        // 蚂蚁庄园
        const val ANT_FARM_FEED_STOCK = "antFarm.feedStock"
        const val ANT_FARM_FEED_STOCK_LIMIT = "antFarm.feedStockLimit"
        const val ANT_FARM_EGG_BALANCE = "antFarm.eggBalance"
        const val ANT_FARM_DONATION_TODAY = "antFarm.donationToday"
        const val ANT_FARM_ORNAMENT_COIN = "antFarm.ornamentCoin"
        const val ANT_FARM_TOOL_ACCELERATE = "antFarm.toolAccelerate"
        const val ANT_FARM_TOOL_BIG_EATER = "antFarm.toolBigEater"
        const val ANT_FARM_TOOL_NEW_EGG = "antFarm.toolNewEgg"
        const val ANT_FARM_TOOL_FENCE = "antFarm.toolFence"
        const val ANT_FARM_TOOL_DOLL = "antFarm.toolDoll"
        const val ANT_FARM_FEED_TODAY = "antFarm.feedToday"
        const val ANT_FARM_EGG_HARVESTED_TODAY = "antFarm.eggHarvestedToday"
        const val ANT_FARM_SEND_BACK_TODAY = "antFarm.sendBackToday"
        const val ANT_FARM_REWARD_FRIEND_TODAY = "antFarm.rewardFriendToday"
        const val ANT_FARM_VISIT_TODAY = "antFarm.visitToday"
        const val ANT_FARM_FEED_FRIEND_TODAY = "antFarm.feedFriendToday"
        const val ANT_FARM_GAME_FEED_TODAY = "antFarm.gameFeedToday"
        const val ANT_FARM_CHOUCHOULE_DRAW_TODAY = "antFarm.chouchouleDrawToday"
        const val ANT_FARM_LEYUAN_COIN_TODAY = "antFarm.leyuanCoinToday"
        const val ANT_FARM_FAMILY_MEAL_TODAY = "antFarm.familyMealToday"
        const val ANT_FARM_SPECIAL_FOOD_TODAY = "antFarm.specialFoodToday"
        const val ANT_FARM_BIG_EATER_TODAY = "antFarm.bigEaterToday"
        const val ANT_FARM_LOVE_CHICKEN_VALUE = "antFarm.loveChickenValue"
        const val ANT_FARM_LOVE_CHICKEN_RANK = "antFarm.loveChickenRank"
        const val ANT_FARM_LOVE_CHICKEN_DONATED_TODAY = "antFarm.loveChickenDonatedToday"

        // 会员
        const val MEMBER_POINT = "member.point"
        const val MEMBER_MERCHANT_POINT = "member.merchantPoint"
        /** 当日首次观测到的会员积分余额；今日新增按它与当前余额的差计算。 */
        const val MEMBER_POINT_DAY_START = "member.pointDayStart"
        const val MEMBER_POINT_TODAY = "member.pointToday"
        const val MEMBER_MERCHANT_POINT_DAY_START = "member.merchantPointDayStart"
        const val MEMBER_MERCHANT_POINT_TODAY = "member.merchantPointToday"
        const val MEMBER_SIGN_DAYS = "member.signInDays"
        /** 今日会员签到所得积分。 */
        const val MEMBER_SIGN_POINT_TODAY = "member.signInPointToday"
        /** 安心豆当前可用余额。 */
        const val MEMBER_BEAN_BALANCE = "member.beanBalance"
        /** 余额宝体验金可兑换余额，按 100 倍整数落盘（元）。 */
        const val MEMBER_YEB_GOLD_BALANCE = "member.yebGoldBalance"
        /** 余额宝体验金兑换门槛，按 100 倍整数落盘（元）。 */
        const val MEMBER_YEB_GOLD_THRESHOLD = "member.yebGoldThreshold"
        /** 待使用的余额宝体验金券数量。 */
        const val MEMBER_YEB_VOUCHER_COUNT = "member.yebVoucherCount"
        /** 黄金票当前可用份数。 */
        const val MEMBER_GOLD_TICKET_BALANCE = "member.goldTicketBalance"
        /** 黄金票待收取份数。 */
        const val MEMBER_GOLD_TICKET_PENDING = "member.goldTicketPending"
        /** 黄金票提取门槛份数。 */
        const val MEMBER_GOLD_TICKET_MIN_EXCHANGE = "member.goldTicketMinExchange"
        /** 今日领取的蚂蚁保保障金，按 100 倍整数落盘（元）。 */
        const val MEMBER_INSURED_GOLD_TODAY = "member.insuredGoldToday"
        /** 游戏中心累计玩乐豆。 */
        const val MEMBER_GAME_COIN_TOTAL = "member.gameCoinTotal"
        /** 账单拼贴世界：贴贴币余额、今日待领、画布贴纸与繁荣度。 */
        const val MEMBER_BILL_COIN = "member.billCoin"
        const val MEMBER_BILL_DAILY_COIN = "member.billDailyCoin"
        const val MEMBER_BILL_PENDING_BLOCKS = "member.billPendingBlocks"
        const val MEMBER_BILL_STICKER_COUNT = "member.billStickerCount"
        const val MEMBER_BILL_PROSPERITY_LEVEL = "member.billProsperityLevel"
        const val MEMBER_BILL_PROSPERITY_PROGRESS = "member.billProsperityProgress"
        const val MEMBER_BILL_WAREHOUSE_BLOCKS = "member.billWarehouseBlocks"
        /** 账单贴纸：本月贴纸、可升级数量与抽奖机会。 */
        const val MEMBER_STICKER_TOTAL = "member.stickerTotal"
        const val MEMBER_STICKER_UPGRADABLE = "member.stickerUpgradable"
        const val MEMBER_STICKER_DRAW_CHANCES = "member.stickerDrawChances"

        // 青春特权
        const val YOUTH_CHECK_IN_DONE = "youth.checkInDone"
        const val YOUTH_FOREST_PROPS_CLAIMED = "youth.forestPropsClaimed"
        const val YOUTH_TASK_TOTAL = "youth.taskTotal"
        const val YOUTH_TASK_DONE = "youth.taskDone"
        const val YOUTH_TASK_PENDING = "youth.taskPending"
        const val YOUTH_TRIAL_PRIZE_ORDERS = "youth.trialPrizeOrders"
        const val YOUTH_BEAN_BALANCE = "youth.beanBalance"
        const val YOUTH_MULTI_DRAW_COST = "youth.multiDrawCost"
        const val YOUTH_MULTI_DRAW_AVAILABLE = "youth.multiDrawAvailable"
        const val YOUTH_MULTI_DRAW_COUNT_TODAY = "youth.multiDrawCountToday"
        const val YOUTH_MONTHLY_TOTAL = "youth.monthlyTotal"
        const val YOUTH_MONTHLY_AVAILABLE = "youth.monthlyAvailable"
        const val YOUTH_MONTHLY_RECEIVED = "youth.monthlyReceived"
        const val YOUTH_MONTHLY_CLAIMED_TODAY = "youth.monthlyClaimedToday"

        // 芝麻信用
        const val SESAME_GRAIN = "sesame.grain"
        /** 今日确认领取的芝麻粒总数（按反馈 potentialSize 累加）。 */
        const val SESAME_COLLECTED_TODAY = "sesame.collectedToday"
        /** 今日确认领取的芝麻粒反馈项数。 */
        const val SESAME_COLLECT_ITEMS_TODAY = "sesame.collectItemsToday"
        const val SESAME_TASK_JOINED_TODAY = "sesame.taskJoinedToday"
        const val SESAME_TASK_COMPLETED_TODAY = "sesame.taskCompletedToday"
        const val SESAME_TASK_SKIPPED_TODAY = "sesame.taskSkippedToday"
        const val SESAME_EXCHANGE_TODAY = "sesame.exchangeToday"
        const val SESAME_ACHIEVEMENTS_CLAIMED_TODAY = "sesame.achievementsClaimedToday"

        // 芝麻树
        const val SESAME_TREE_PURIFICATION = "sesame.treePurification"
        const val SESAME_TREE_LEVEL = "sesame.treeLevel"
        const val SESAME_TREE_TOP_LEVEL = "sesame.treeTopLevel"
        const val SESAME_TREE_REMAIN_CLICKS = "sesame.treeRemainClicks"
        const val SESAME_TREE_CLEANED_TODAY = "sesame.treeCleanedToday"

        // 芝麻炼金
        const val SESAME_ALCHEMY_GOLD_TODAY = "sesame.alchemyGoldToday"
        const val SESAME_ALCHEMY_GOLD_BALANCE = "sesame.alchemyGoldBalance"
        const val SESAME_ALCHEMY_FINISH_COUNT = "sesame.alchemyFinishCount"
        const val SESAME_ALCHEMY_FREE_NUM = "sesame.alchemyFreeNum"
        const val SESAME_ALCHEMY_AVAILABLE_NUM = "sesame.alchemyAvailableNum"
        const val SESAME_ALCHEMY_COST = "sesame.alchemyCost"
        const val SESAME_ALCHEMY_LEVEL = "sesame.alchemyLevel"
        /** 升级进度百分比，按 100 倍整数落盘（60.52% → 6052）。 */
        const val SESAME_ALCHEMY_PROGRESS = "sesame.alchemyProgress"
        /** 升级剩余百分比，按 100 倍整数落盘（39.48% → 3948）。 */
        const val SESAME_ALCHEMY_REMAINING_PROGRESS = "sesame.alchemyRemainingProgress"
        const val SESAME_ALCHEMY_DAILY_CAP = "sesame.alchemyDailyCap"
        const val SESAME_ALCHEMY_STAMINA = "sesame.alchemyStamina"
        const val SESAME_ALCHEMY_WITHDRAW_COUNT = "sesame.alchemyWithdrawCount"

        // 绿色经营
        const val GREEN_FINANCE_GREEN_LEAF_COUNT = "greenFinance.greenLeafCount"
        const val GREEN_FINANCE_POINT_BALANCE = "greenFinance.pointBalance"
        const val GREEN_FINANCE_COLLECTED_TODAY = "greenFinance.collectedToday"
        const val GREEN_FINANCE_STOLEN_TODAY = "greenFinance.stolenToday"

        // 金豆夺宝
        const val GOLDEN_BEAN = "goldenBean.balance"
        const val GOLDEN_BEAN_FORTUNE_BEAN_TODAY = "goldenBean.fortuneBeanToday"
        const val GOLDEN_BEAN_TASK_DONE_TODAY = "goldenBean.taskDoneToday"
        const val GOLDEN_BEAN_TASK_REWARD_TODAY = "goldenBean.taskRewardToday"
        const val GOLDEN_BEAN_LEYUAN_DRAW_TODAY = "goldenBean.leyuanDrawToday"
        const val GOLDEN_BEAN_MINER_GRAB_TODAY = "goldenBean.minerGrabToday"
        const val GOLDEN_BEAN_MINER_CHANCE_TASK_TODAY = "goldenBean.minerChanceTaskToday"
        const val GOLDEN_BEAN_FLOATING_COLLECT_TODAY = "goldenBean.floatingCollectToday"
        const val GOLDEN_BEAN_MANURE_EXCHANGE_TODAY = "goldenBean.manureExchangeToday"
        const val GOLDEN_BEAN_SESAME_EXCHANGE_TODAY = "goldenBean.sesameExchangeToday"
        const val GOLDEN_BEAN_MALL_EXCHANGE_TODAY = "goldenBean.mallExchangeToday"

        // 网商银行
        const val MYBANK_WELFARE_POINT = "mybank.welfarePoint"
        const val MYBANK_WELFARE_SIGN_REWARD_TODAY = "mybank.signRewardToday"
        const val MYBANK_TASK_TOTAL = "mybank.taskTotal"
        const val MYBANK_TASK_DONE = "mybank.taskDone"
        const val MYBANK_TASK_PENDING = "mybank.taskPending"

        // 运动
        const val SPORTS_TODAY_STEPS = "sports.todaySteps"
        const val SPORTS_STEP_TARGET = "sports.stepTarget"
        const val SPORTS_DONATED_STEPS = "sports.donatedSteps"
        const val SPORTS_ENERGY_BALANCE = "sports.energyBalance"
        const val SPORTS_ENERGY_GAINED_TODAY = "sports.energyGainedToday"
        const val SPORTS_NEVERLAND_BUILD_TODAY = "sports.neverlandBuildToday"
        const val SPORTS_NEVERLAND_SIGN_DAYS = "sports.neverlandSignDays"
        const val SPORTS_QUIZ_GREEN_ENERGY_TODAY = "sports.quizGreenEnergyToday"
        /** 公益时小时数，按 100 倍整数落盘（3.5 小时 → 350）。 */
        const val SPORTS_CHARITY_HOURS = "sports.charityHours"
        const val SPORTS_LOVE_BEAN = "sports.loveBean"
        const val SPORTS_DONATE_COUNT_TODAY = "sports.donateCountToday"
        const val SPORTS_THREE_HOURS_STEPS_TODAY = "sports.threeHoursStepsToday"
        const val SPORTS_COIN_COLLECTED_TODAY = "sports.coinCollectedToday"
        const val SPORTS_TASK_REWARD_TODAY = "sports.taskRewardToday"
        const val SPORTS_EXCHANGE_TODAY = "sports.exchangeToday"
        const val SPORTS_CLUB_ENERGY_BALANCE = "sports.clubEnergyBalance"
        const val SPORTS_TRAIN_FRIEND_TODAY = "sports.trainFriendToday"
        const val SPORTS_ROB_FRIEND_TODAY = "sports.robFriendToday"

        // 新村
        const val STALL_COIN = "stall.coin"
        const val STALL_MANURE = "stall.manure"
        const val STALL_COIN_TODAY = "stall.coinToday"
        const val STALL_MANURE_COLLECTED_TODAY = "stall.manureCollectedToday"
        const val STALL_THROW_MANURE_TODAY = "stall.throwManureToday"
        const val STALL_ASSIST_TODAY = "stall.assistToday"
        const val STALL_TICKET_TODAY = "stall.ticketToday"
        const val STALL_TASK_REWARD_TODAY = "stall.taskRewardToday"
        const val STALL_DONATE_TODAY = "stall.donateToday"

        // 海洋
        const val OCEAN_CLEAN_TODAY = "ocean.cleanToday"
        const val OCEAN_CERT_TOTAL = "ocean.certTotal"
        const val OCEAN_UNIVERSAL_PIECE = "ocean.universalPiece"
        const val OCEAN_DUPLICATE_PIECE = "ocean.duplicatePiece"
        const val OCEAN_FISH_UNLOCKED = "ocean.fishUnlocked"
        const val OCEAN_FISH_TOTAL = "ocean.fishTotal"
        const val OCEAN_AIFISH_TOUCH_TODAY = "ocean.aiFishTouchToday"
        const val OCEAN_AIFISH_ENERGY_TODAY = "ocean.aiFishEnergyToday"

        // 保护地巡护
        const val PATROL_CERT_TOTAL = "patrol.certTotal"
        const val PATROL_CERT_TODAY = "patrol.certToday"
        const val PATROL_MAP_TOTAL = "patrol.mapTotal"
        const val PATROL_MAP_COMPLETED = "patrol.mapCompleted"
        const val PATROL_ENERGY_TOTAL = "patrol.energyTotal"
        const val PATROL_ENERGY_TODAY = "patrol.energyToday"
        const val PATROL_DICE_TODAY = "patrol.diceToday"
        const val PATROL_ANIMAL_ENERGY_TODAY = "patrol.animalEnergyToday"
        const val PATROL_ANIMAL_PIECE_TODAY = "patrol.animalPieceToday"
        const val PATROL_LEGACY_LEFT_CHANCE = "patrol.legacyLeftChance"
        const val PATROL_LEGACY_LEFT_STEP = "patrol.legacyLeftStep"

        // 保护地
        const val RESERVE_APPLIED_TODAY = "reserve.appliedToday"
        const val RESERVE_GOLDEN_TODAY = "reserve.goldenToday"
        const val RESERVE_VITALITY_TODAY = "reserve.vitalityToday"

        // 生态保护
        const val ECO_PROTECTION_ANCIENT_TREE_TODAY = "ecoProtection.ancientTreeToday"
        const val ECO_PROTECTION_ANCIENT_TREE_ENERGY_TODAY = "ecoProtection.ancientTreeEnergyToday"
        const val ECO_PROTECTION_MARATHON_CERT_TODAY = "ecoProtection.marathonCertToday"
        const val ECO_PROTECTION_MARATHON_ENERGY_TODAY = "ecoProtection.marathonEnergyToday"

        // 神奇物种
        const val DODO_COLLECT_TODAY = "dodo.collectToday"
        const val DODO_COLLECT_TO_FRIEND_TODAY = "dodo.collectToFriendToday"
        const val DODO_TASK_REWARD_TODAY = "dodo.taskRewardToday"
        const val DODO_SCRATCH_TODAY = "dodo.scratchToday"
        const val DODO_SCRATCH_ENERGY_TODAY = "dodo.scratchEnergyToday"
        const val DODO_PROP_USED_TODAY = "dodo.propUsedToday"
        const val DODO_MEDAL_TODAY = "dodo.medalToday"
        const val DODO_GIFT_TODAY = "dodo.giftToday"
        const val DODO_EXCHANGE_TODAY = "dodo.exchangeToday"

        // AI答题
        /** AI 答题配置是否开启（0/1），按当前配置派生。 */
        const val AI_ENABLED = "ai.enabled"
        /** 今日进入答题链路的次数。 */
        const val AI_QUESTIONS_TODAY = "ai.questionsToday"
        /** 今日命中已验证正确缓存、未请求 AI 的次数。 */
        const val AI_CACHE_HITS_TODAY = "ai.cacheHitsToday"
        /** 今日 AI 返回有效答案的次数。 */
        const val AI_ANSWERS_TODAY = "ai.answersToday"
        /** 今日兜底回答次数（空题/未启用/无有效答案/异常）。 */
        const val AI_FALLBACKS_TODAY = "ai.fallbacksToday"
        /** 今日 AI 请求异常或返回无效答案的次数。 */
        const val AI_ERRORS_TODAY = "ai.errorsToday"
        /** 当前已验证正确缓存条目数（非当日累计）。 */
        const val AI_CACHE_ENTRIES = "ai.cacheEntries"

        // 手动调度任务
        /** 今日手动任务执行次数（按子任务/模块逐项计数）。 */
        const val MANUAL_RUNS_TODAY = "manual.runsToday"
        const val MANUAL_SUCCESS_TODAY = "manual.successToday"
        const val MANUAL_FAIL_TODAY = "manual.failToday"
        const val MANUAL_FOREST_WHACK_MOLE_TODAY = "manual.forestWhackMoleToday"
        const val MANUAL_FOREST_ENERGY_RAIN_TODAY = "manual.forestEnergyRainToday"
        const val MANUAL_FARM_SEND_BACK_ANIMAL_TODAY = "manual.farmSendBackAnimalToday"
        const val MANUAL_FARM_GAME_LOGIC_TODAY = "manual.farmGameLogicToday"
        const val MANUAL_FARM_CHOUCHOULE_TODAY = "manual.farmChouChouLeToday"
        const val MANUAL_FARM_SPECIAL_FOOD_TODAY = "manual.farmSpecialFoodToday"
        const val MANUAL_FARM_USE_TOOL_TODAY = "manual.farmUseToolToday"
    }

    /** 当日类指标：跨天清零。其余视为余额类，跨天保留。 */
    private val DAILY_KEYS = setOf(
        Keys.FOREST_TODAY_OBTAINED,
        Keys.FOREST_TODAY_ROBBED,
        Keys.FOREST_TODAY_COLLECTED,
        Keys.FOREST_TODAY_HELPED,
        Keys.FOREST_TODAY_WATERED,
        Keys.FARM_FERTILIZER_GAINED_TODAY,
        Keys.FARM_MANURE_SPREAD_TODAY,
        Keys.FARM_MANURE_SPREAD_TODAY_YEB,
        Keys.FARM_CHOUCHOULE_DRAW_TODAY,
        Keys.FARM_ASSIST_TODAY,
        Keys.FARM_FAMILY_TODAY_INTIMATE,
        Keys.ANT_FARM_DONATION_TODAY,
        Keys.ANT_FARM_FEED_TODAY,
        Keys.ANT_FARM_EGG_HARVESTED_TODAY,
        Keys.ANT_FARM_SEND_BACK_TODAY,
        Keys.ANT_FARM_REWARD_FRIEND_TODAY,
        Keys.ANT_FARM_VISIT_TODAY,
        Keys.ANT_FARM_FEED_FRIEND_TODAY,
        Keys.ANT_FARM_GAME_FEED_TODAY,
        Keys.ANT_FARM_CHOUCHOULE_DRAW_TODAY,
        Keys.ANT_FARM_LEYUAN_COIN_TODAY,
        Keys.ANT_FARM_FAMILY_MEAL_TODAY,
        Keys.ANT_FARM_SPECIAL_FOOD_TODAY,
        Keys.ANT_FARM_BIG_EATER_TODAY,
        Keys.ANT_FARM_LOVE_CHICKEN_DONATED_TODAY,
        Keys.SPORTS_TODAY_STEPS,
        Keys.SPORTS_STEP_TARGET,
        Keys.SPORTS_DONATED_STEPS,
        Keys.SPORTS_ENERGY_GAINED_TODAY,
        Keys.SPORTS_NEVERLAND_BUILD_TODAY,
        Keys.SPORTS_QUIZ_GREEN_ENERGY_TODAY,
        Keys.SPORTS_DONATE_COUNT_TODAY,
        Keys.SPORTS_THREE_HOURS_STEPS_TODAY,
        Keys.SPORTS_COIN_COLLECTED_TODAY,
        Keys.SPORTS_TASK_REWARD_TODAY,
        Keys.SPORTS_EXCHANGE_TODAY,
        Keys.SPORTS_TRAIN_FRIEND_TODAY,
        Keys.SPORTS_ROB_FRIEND_TODAY,
        Keys.OCEAN_CLEAN_TODAY,
        Keys.OCEAN_AIFISH_TOUCH_TODAY,
        Keys.OCEAN_AIFISH_ENERGY_TODAY,
        Keys.FOREST_ENERGY_RAIN_TODAY,
        Keys.FOREST_WHACK_MOLE_TODAY,
        Keys.FOREST_LEYUAN_ENERGY_TODAY,
        Keys.FOREST_OTHER_OBTAINED_TODAY,
        Keys.COOPERATE_NORMAL_WATERED_TODAY,
        Keys.COOPERATE_BECKON_TODAY,
        Keys.COOPERATE_LOVE_TODAY,
        Keys.COOPERATE_TEAM_TODAY,
        Keys.MEMBER_POINT_DAY_START,
        Keys.MEMBER_POINT_TODAY,
        Keys.MEMBER_MERCHANT_POINT_DAY_START,
        Keys.MEMBER_MERCHANT_POINT_TODAY,
        Keys.MEMBER_SIGN_POINT_TODAY,
        Keys.MEMBER_INSURED_GOLD_TODAY,
        Keys.MEMBER_BILL_DAILY_COIN,
        Keys.YOUTH_CHECK_IN_DONE,
        Keys.YOUTH_FOREST_PROPS_CLAIMED,
        Keys.YOUTH_TASK_TOTAL,
        Keys.YOUTH_TASK_DONE,
        Keys.YOUTH_TASK_PENDING,
        Keys.YOUTH_TRIAL_PRIZE_ORDERS,
        Keys.YOUTH_MULTI_DRAW_AVAILABLE,
        Keys.YOUTH_MULTI_DRAW_COUNT_TODAY,
        Keys.YOUTH_MONTHLY_TOTAL,
        Keys.YOUTH_MONTHLY_AVAILABLE,
        Keys.YOUTH_MONTHLY_RECEIVED,
        Keys.YOUTH_MONTHLY_CLAIMED_TODAY,
        Keys.SESAME_ALCHEMY_GOLD_TODAY,
        Keys.SESAME_ALCHEMY_FREE_NUM,
        Keys.SESAME_ALCHEMY_AVAILABLE_NUM,
        Keys.SESAME_ALCHEMY_STAMINA,
        Keys.SESAME_COLLECTED_TODAY,
        Keys.SESAME_COLLECT_ITEMS_TODAY,
        Keys.SESAME_TASK_JOINED_TODAY,
        Keys.SESAME_TASK_COMPLETED_TODAY,
        Keys.SESAME_TASK_SKIPPED_TODAY,
        Keys.SESAME_EXCHANGE_TODAY,
        Keys.SESAME_ACHIEVEMENTS_CLAIMED_TODAY,
        Keys.SESAME_TREE_CLEANED_TODAY,
        Keys.GREEN_FINANCE_COLLECTED_TODAY,
        Keys.GREEN_FINANCE_STOLEN_TODAY,
        Keys.MYBANK_WELFARE_SIGN_REWARD_TODAY,
        Keys.MYBANK_TASK_TOTAL,
        Keys.MYBANK_TASK_DONE,
        Keys.MYBANK_TASK_PENDING,
        Keys.PATROL_CERT_TODAY,
        Keys.PATROL_ENERGY_TODAY,
        Keys.PATROL_DICE_TODAY,
        Keys.PATROL_ANIMAL_ENERGY_TODAY,
        Keys.PATROL_ANIMAL_PIECE_TODAY,
        Keys.PATROL_LEGACY_LEFT_CHANCE,
        Keys.PATROL_LEGACY_LEFT_STEP,
        Keys.RESERVE_APPLIED_TODAY,
        Keys.RESERVE_GOLDEN_TODAY,
        Keys.RESERVE_VITALITY_TODAY,
        Keys.ECO_PROTECTION_ANCIENT_TREE_TODAY,
        Keys.ECO_PROTECTION_ANCIENT_TREE_ENERGY_TODAY,
        Keys.ECO_PROTECTION_MARATHON_CERT_TODAY,
        Keys.ECO_PROTECTION_MARATHON_ENERGY_TODAY,
        Keys.DODO_COLLECT_TODAY,
        Keys.DODO_COLLECT_TO_FRIEND_TODAY,
        Keys.DODO_TASK_REWARD_TODAY,
        Keys.DODO_SCRATCH_TODAY,
        Keys.DODO_SCRATCH_ENERGY_TODAY,
        Keys.DODO_PROP_USED_TODAY,
        Keys.DODO_MEDAL_TODAY,
        Keys.DODO_GIFT_TODAY,
        Keys.DODO_EXCHANGE_TODAY,
        Keys.STALL_COIN_TODAY,
        Keys.STALL_MANURE_COLLECTED_TODAY,
        Keys.STALL_THROW_MANURE_TODAY,
        Keys.STALL_ASSIST_TODAY,
        Keys.STALL_TICKET_TODAY,
        Keys.STALL_TASK_REWARD_TODAY,
        Keys.STALL_DONATE_TODAY,
        Keys.GOLDEN_BEAN_FORTUNE_BEAN_TODAY,
        Keys.GOLDEN_BEAN_TASK_DONE_TODAY,
        Keys.GOLDEN_BEAN_TASK_REWARD_TODAY,
        Keys.GOLDEN_BEAN_LEYUAN_DRAW_TODAY,
        Keys.GOLDEN_BEAN_MINER_GRAB_TODAY,
        Keys.GOLDEN_BEAN_MINER_CHANCE_TASK_TODAY,
        Keys.GOLDEN_BEAN_FLOATING_COLLECT_TODAY,
        Keys.GOLDEN_BEAN_MANURE_EXCHANGE_TODAY,
        Keys.GOLDEN_BEAN_SESAME_EXCHANGE_TODAY,
        Keys.GOLDEN_BEAN_MALL_EXCHANGE_TODAY,
        Keys.AI_QUESTIONS_TODAY,
        Keys.AI_CACHE_HITS_TODAY,
        Keys.AI_ANSWERS_TODAY,
        Keys.AI_FALLBACKS_TODAY,
        Keys.AI_ERRORS_TODAY,
        Keys.MANUAL_RUNS_TODAY,
        Keys.MANUAL_SUCCESS_TODAY,
        Keys.MANUAL_FAIL_TODAY,
        Keys.MANUAL_FOREST_WHACK_MOLE_TODAY,
        Keys.MANUAL_FOREST_ENERGY_RAIN_TODAY,
        Keys.MANUAL_FARM_SEND_BACK_ANIMAL_TODAY,
        Keys.MANUAL_FARM_GAME_LOGIC_TODAY,
        Keys.MANUAL_FARM_CHOUCHOULE_TODAY,
        Keys.MANUAL_FARM_SPECIAL_FOOD_TODAY,
        Keys.MANUAL_FARM_USE_TOOL_TODAY,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Snapshot(
        val dayKey: String = "",
        val updatedAtMs: Long = 0L,
        val values: MutableMap<String, Long> = LinkedHashMap(),
        /** 每个指标的采集时间，便于 dashboard 展示“数据新鲜度”。 */
        val updatedAt: MutableMap<String, Long> = LinkedHashMap(),
    )

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val cache = ConcurrentHashMap<String, Snapshot>()

    private fun ownerKey(userId: String? = null): String =
        (userId ?: UserMap.currentUid)?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    private fun metricsFile(owner: String): File =
        if (owner == "default") {
            Files.child(Files.CONFIG_DIR, FILE_NAME)
        } else {
            Files.child(Files.child(Files.CONFIG_DIR, owner), FILE_NAME)
        }

    @Synchronized
    private fun load(owner: String): Snapshot {
        cache[owner]?.let { return it }
        val snapshot = runCatching {
            val file = metricsFile(owner)
            if (!file.exists() || file.length() <= 0L) {
                Snapshot(dayKey = ItemStateStore.dayKey())
            } else {
                mapper.readValue(Files.readText(file), Snapshot::class.java)
            }
        }.getOrElse { error ->
            Log.printStackTrace(TAG, "读取指标文件失败", error)
            Snapshot(dayKey = ItemStateStore.dayKey())
        }
        cache[owner] = snapshot
        return snapshot
    }

    private fun persist(
        owner: String,
        snapshot: Snapshot,
    ) {
        runCatching {
            Files.writeAtomically(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot), metricsFile(owner))
        }.onFailure { Log.printStackTrace(TAG, "保存指标文件失败", it) }
    }

    /** 跨天滚动：只清当日类指标。 */
    private fun normalized(current: Snapshot): Snapshot {
        val today = ItemStateStore.dayKey()
        if (current.dayKey == today) return current
        val kept = current.values.filterKeys { it !in DAILY_KEYS }
        val keptAt = current.updatedAt.filterKeys { it !in DAILY_KEYS }
        return current.copy(dayKey = today, values = LinkedHashMap(kept), updatedAt = LinkedHashMap(keptAt))
    }

    @Synchronized
    private fun mutate(
        owner: String,
        block: (Snapshot) -> Unit,
    ): Snapshot {
        val current = normalized(load(owner))
        block(current)
        val next = current.copy(updatedAtMs = System.currentTimeMillis())
        cache[owner] = next
        persist(owner, next)
        return next
    }

    /** 写入指标；[value] 为 null 时忽略。 */
    @JvmStatic
    fun put(
        key: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            snapshot.values[key] = value
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 仅当新值大于当前值时写入，用于“今日最大值”这类单调指标。 */
    @JvmStatic
    fun putMax(
        key: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            val current = snapshot.values[key]
            if (current != null && value <= current) return@mutate
            snapshot.values[key] = value
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 累加当日类指标（如今日获得肥料）。 */
    @JvmStatic
    fun add(
        key: String,
        delta: Long,
        userId: String? = null,
    ) {
        if (delta == 0L || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            snapshot.values[key] = (snapshot.values[key] ?: 0L) + delta
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 批量写入指标，避免一次查询触发多次落盘。null 值忽略。 */
    @JvmStatic
    fun putAll(
        values: Map<String, Long?>,
        userId: String? = null,
    ) {
        if (values.isEmpty()) return
        mutate(ownerKey(userId)) { snapshot ->
            val now = System.currentTimeMillis()
            values.forEach { (key, value) ->
                if (key.isBlank() || value == null) return@forEach
                snapshot.values[key] = value
                snapshot.updatedAt[key] = now
            }
        }
    }

    /**
     * 记录余额类指标，并维护“日初基线 → 今日增量”。
     *
     * 当日第一次观测时把 [value] 记为 [baselineKey]；之后 [deltaKey] = 当前余额 - 日初基线，
     * 余额被消耗导致下降时按 0 处理。跨天由 [DAILY_KEYS] 清空后重新建基线。
     */
    @JvmStatic
    fun observeDailyDelta(
        balanceKey: String,
        baselineKey: String,
        deltaKey: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || value < 0L) return
        if (balanceKey.isBlank() || baselineKey.isBlank() || deltaKey.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            val now = System.currentTimeMillis()
            if (snapshot.values[baselineKey] == null) {
                snapshot.values[baselineKey] = value
                snapshot.updatedAt[baselineKey] = now
            }
            val start = snapshot.values[baselineKey] ?: value
            snapshot.values[balanceKey] = value
            snapshot.updatedAt[balanceKey] = now
            snapshot.values[deltaKey] = (value - start).coerceAtLeast(0L)
            snapshot.updatedAt[deltaKey] = now
        }
    }

    @JvmStatic
    fun get(
        key: String,
        userId: String? = null,
    ): Long? = normalized(snapshot(userId)).values[key]

    @JvmStatic
    fun snapshot(userId: String? = null): Snapshot = load(ownerKey(userId))

    /** 供状态导出使用：扁平键 → 值。 */
    @JvmStatic
    fun exportValues(userId: String? = null): Map<String, Long> =
        LinkedHashMap(normalized(snapshot(userId)).values)

    /** 供状态导出使用：按分组聚合，便于面板直接渲染。 */
    @JvmStatic
    fun exportGroups(userId: String? = null): Map<String, Map<String, Long>> {
        val result = LinkedHashMap<String, MutableMap<String, Long>>()
        normalized(snapshot(userId)).values.forEach { (key, value) ->
            val separator = key.indexOf('.')
            val group = if (separator > 0) key.substring(0, separator) else "other"
            val name = if (separator > 0) key.substring(separator + 1) else key
            result.getOrPut(group) { LinkedHashMap() }[name] = value
        }
        return result
    }

    @JvmStatic
    fun resetUser(userId: String? = null) {
        val owner = ownerKey(userId)
        val fresh = Snapshot(dayKey = ItemStateStore.dayKey(), updatedAtMs = System.currentTimeMillis())
        cache[owner] = fresh
        persist(owner, fresh)
    }
}
