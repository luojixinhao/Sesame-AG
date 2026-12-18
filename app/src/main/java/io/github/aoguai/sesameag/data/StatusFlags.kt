package io.github.aoguai.sesameag.data

/**
 * 用于统一管理所有【每日 / 状态 Flag】的常量定义。
 *
 * 设计目标：
 * 1. 避免项目中散落字符串常量
 * 2. 统一命名规范，便于搜索和维护
 * 3. 明确业务模块归属
 *
 * 命名规范：
 * - 常量名：全大写 + 下划线（FLAG_XXX）
 * - 常量值：实际存储使用的 Key
 *
 * 状态语义：
 * - 完成态：任务或奖励已经确认完成，通常用于同日短路，避免重复请求。
 * - 止损态：服务端明确返回今日上限、未开通、无可执行项、风控/冷却等结果，本日不再继续撞接口。
 * - 计数态：记录当日已执行次数或已消费的时间槽索引，用于和用户配置的上限做比较。
 *
 * 使用约束：
 * - 只有成功闭环或明确业务终态才能落完成/止损标记。
 * - 完成态/止损态通常通过 Status.setFlagToday() 写入，以继承全局离线后的今日标识保护；需要在 offline 后记录的兑换风控止损态使用受控的 Status.setFlagTodayWhileOffline()。
 * - 计数态只记录进度、次数或触发槽，不应复用为“今日已完成/停止”的闭环标识。
 * - 参数错误、RPC 未验证、抓包不足不应伪装成完成态；需要保留日志上下文或进入待支持/补抓流程。
 * - 新增 flag 时优先使用“模块名::业务名::状态”的值格式；是否保留历史 key 由对应重构策略决定。
 */
object StatusFlags {
    // 任务动作的当日止损；错误详情和提交进度仍保存在业务状态中。
    const val FLAG_ANTFOREST_CHOUCHOULE_ACTION_STOP_PREFIX = "AntForest::chouChouLeActionStop::"
    const val FLAG_ANTFOREST_GAME_CENTER_ACTION_STOP_PREFIX = "AntForest::gameCenterActionStop::"
    const val FLAG_FARM_GAME_CENTER_ACTION_STOP_PREFIX = "AntFarm::gameCenterActionStop::"
    const val FLAG_ANTDODO_TASK_ACTION_STOP_PREFIX = "AntDodo::taskActionStop::"
    const val FLAG_SESAME_TASK_ACTION_STOP_PREFIX = "AntSesameCredit::taskActionStop::"
    const val FLAG_SESAME_ALCHEMY_ACTION_STOP_PREFIX = "AntSesameCredit::alchemyActionStop::"
    const val FLAG_GOLDEN_BEAN_TASK_ACTION_STOP_PREFIX = "GoldenBeanTreasure::taskActionStop::"
    const val FLAG_GOLDEN_BEAN_GAME_ACTION_STOP_PREFIX = "GoldenBeanTreasure::gameActionStop::"
    const val FLAG_FARM_LOVE_CHICKEN_DAILY_STOP_PREFIX = "AntFarm::loveChickenDailyStop::"
    const val FLAG_ANTSPORTS_TRAIN_FRIEND_ZERO_COIN_COUNT = "AntSports::trainFriendZeroCoinCount"

    // ============================================================
    // 通用 / 调度
    // ============================================================

    /** 单次日常模式：今日已完成 */
    const val FLAG_ONCE_DAILY_FINISHED: String = "OnceDaily::Finished"

    /** 自定义 RPC 定时任务：每日计数前缀 */
    const val FLAG_CUSTOM_RPC_SCHEDULE_COUNT_PREFIX: String = "customRpcSchedule::"

    /** 好友中心：今日已从目标应用侧同步好友快照 */
    const val FLAG_FRIEND_CENTER_SYNC_TODAY: String = "friendCenter::syncToday"

    // ============================================================
    // Neverland（健康岛）
    // ============================================================

    /** 今日步数任务是否已完成 */
    const val FLAG_NEVERLAND_STEP_COUNT: String = "Flag_Neverland_StepCount"

    /** 今日健康岛签到是否已处理 */
    const val FLAG_NEVERLAND_SIGN_DONE: String = "AntSports::neverlandDoSign::已签到"

    /** 健康岛：今日独立浏览任务是否已处理 */
    const val FLAG_NEVERLAND_LIGHT_FEEDS_DONE = "AntSports::neverlandLightFeedsDone"

    /** 健康岛：按 mapId 维度记录今日奖励明确不可领取前缀 */
    const val FLAG_NEVERLAND_REWARD_UNAVAILABLE_PREFIX = "AntSports::neverlandRewardUnavailable::"

    // ============================================================
    // AntForest（蚂蚁森林）
    // ============================================================

    /** 森林 PK：今日已判定无需处理（未加入/赛季未开启），用于避免重复请求触发风控 */
    const val FLAG_ANTFOREST_PK_SKIP_TODAY: String = "AntForest::pkSkipToday"

    /** 森林：今日是否已签到 */
    const val FLAG_ANTFOREST_SIGN_DONE: String = "AntForest::signed"

    /** 森林七日礼包：今日已领取（每天只需一次） */
    const val FLAG_ANTFOREST_GIFT7TH_SIGN_DONE: String = "AntForest::gift7thSignDone"

    /** 森林集市：今日绿色知识打卡已处理 */
    const val FLAG_ANTFOREST_MARKET_CHECKIN_DONE: String = "AntForest::marketCheckInDone"

    /** 绿植浏览：服务端已确认当日任务完成 */
    const val FLAG_FOREST_PLANT_BROWSE_DONE = "AntForest::plantBrowseDone"

    /** 森林 1V1 能量挑战赛：今日已查询并处理待领奖励 */
    const val FLAG_ANTFOREST_ENERGY_PVP_CHALLENGE_DONE: String = "AntForest::energyPvpChallengeDone"

    /** 森林每日竞猜：今日已处理。 */
    const val FLAG_ANTFOREST_ENERGY_PVP_QUIZ_DONE = "AntForest::energyPvpQuizDone"

    /** 森林：光盘行动今日已完成 */
    const val FLAG_ANTFOREST_ECOLIFE_PHOTO_GUANGPAN = "EcoLife::photoGuangPan"

    /** 森林：绿色行动打卡今日已完成（无待打卡项或全部打卡成功） */
    const val FLAG_ANTFOREST_ECOLIFE_TICK_DONE = "EcoLife::tickDone"

    /** 森林：光盘行动今日已提示“缓存中无照片” */
    const val FLAG_ANTFOREST_ECOLIFE_PLATE_NOTIFY_EMPTY_CACHE = "EcoLifeNotify::plateNotify0"

    /** 森林：光盘行动今日已提示“请先完成一次光盘打卡” */
    const val FLAG_ANTFOREST_ECOLIFE_PLATE_NOTIFY_NO_PHOTO = "EcoLifeNotify::plateNotify1"

    /** 森林：打地鼠今日已执行 */
    const val FLAG_ANTFOREST_WHACK_MOLE_EXECUTED = "forest::whackMole::executed"

    /** 当日选中的保护地 ID；0 表示合成后需要重新评估。 */
    const val FLAG_ANTFOREST_PATROL_TARGET = "AntForest::patrolTarget"

    /** 森林：保护地巡护机会兑换今日已达上限 */
    const val FLAG_ANTFOREST_PATROL_CHANCE_EXCHANGE_LIMIT = "AntForest::exchangePatrolChanceLimit"

    /** 保护地巡护：今日巡护已无剩余次数且无可兑换步数，当日不再查询巡护任务 */
    const val FLAG_ANTFOREST_PATROL_DONE_TODAY: String = "AntForestPatrol::legacyPatrolDoneToday"

    /** 森林：双击卡时间槽已消费到的索引 */
    const val FLAG_ANTFOREST_DOUBLE_CARD_TRIGGER_INDEX = "antForest::doubleCard::triggerIndex"

    /** 森林：能量球增强时间槽已消费到的索引 */
    const val FLAG_ANTFOREST_BUBBLE_BOOST_TRIGGER_INDEX = "antForest::bubbleBoost::triggerIndex"

    /** 森林：偷能量倍率卡时间槽已消费到的索引 */
    const val FLAG_ANTFOREST_ROB_MULTIPLIER_CARD_TRIGGER_INDEX = "antForest::robMultiplierCard::triggerIndex"

    /** 森林：当天已确认消耗的收好友N倍卡次数。 */
    const val FLAG_ANTFOREST_ROB_MULTIPLIER_CARD_USE_COUNT = "antForest::robMultiplierCard::useCount"

    /** 森林：收到服务端业务限制后，当日停止收好友N倍卡消费。 */
    const val FLAG_ANTFOREST_ROB_MULTIPLIER_CARD_STOPPED = "antForest::robMultiplierCard::stopped"

    /** 森林：活力值兑换次数上限前缀 */
    const val FLAG_ANTFOREST_VITALITY_EXCHANGE_LIMIT_PREFIX = "forest::VitalityExchangeLimit::"

    /** 森林抽抽乐：常规场景今日已完成 */
    const val FLAG_ANTFOREST_CHOUCHOULE_NORMAL_COMPLETED = "forest::chouChouLe::normal::completed"
    const val FLAG_ANTFOREST_DAILY_DRESS = "forest::dailyDress"

    /** 森林抽抽乐：活动场景今日已完成 */
    const val FLAG_ANTFOREST_CHOUCHOULE_ACTIVITY_COMPLETED = "forest::chouChouLe::activity::completed"

    /** 森林抽抽乐：场景完成标记前缀 */
    const val FLAG_ANTFOREST_CHOUCHOULE_COMPLETED_PREFIX = "forest::chouChouLe::"

    /** 森林抽抽乐：动态场景完成标记后缀 */
    const val FLAG_ANTFOREST_CHOUCHOULE_COMPLETED_SUFFIX = "::completed"

    // ============================================================
    // YouthPrivilege（青春特权）
    // ============================================================

    /** 青春特权：森林道具已由服务端回查确认。 */
    const val FLAG_YOUTH_PRIVILEGE_FOREST_PROPS_DONE = "YouthPrivilege::forestPropsDone"

    /** 青春特权：签到已由服务端回查确认。 */
    const val FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE = "YouthPrivilege::checkInDone"

    /** 青春特权：签到明确返回非目标用户，今日跳过重复尝试。 */
    const val FLAG_YOUTH_PRIVILEGE_CHECK_IN_NOT_TARGET = "YouthPrivilege::checkInNotTarget"

    /** 青春特权：今日任务列表已确认无可执行项。 */
    const val FLAG_YOUTH_PRIVILEGE_TASKS_DONE = "YouthPrivilege::tasksDone"

    /** 青春特权：今日体验金发放已确认（每天只需一次） */
    const val FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE = "YouthPrivilege::trialPrizeDone"

    /** 青春特权：体验金领取已被服务端标记不重试或结果不确定，今日只回查不重复触发。 */
    const val FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_NO_RETRY = "YouthPrivilege::trialPrizeNoRetry"

    /** 青春特权：青春豆十连抽今日已由服务端额度回查确认消耗。 */
    const val FLAG_YOUTH_PRIVILEGE_MULTI_DRAW_DONE = "YouthPrivilege::multiDrawDone"

    // ============================================================
    // AntMember（会员频道 / 积分）
    // ============================================================

    /** 今日是否已处理「会员签到」 */
    const val FLAG_ANTMEMBER_MEMBER_SIGN_DONE: String = "AntMember::memberSignDone"

    const val FLAG_ANTMEMBER_MEMBER_FLOATING_BALL_FAILED_TODAY = "AntMember::memberFloatingBallFailedToday"

    /** 今日会员任务已处理到无需继续刷新 */
    const val FLAG_ANTMEMBER_MEMBER_TASK_EMPTY_TODAY: String = "AntMember::memberTaskEmptyToday"

    /** 会员签到页任务：今日分页查询与任务处理完成 */
    const val FLAG_ANTMEMBER_MEMBER_SIGN_PAGE_DONE: String = "AntMember::memberSignPageTaskDone"

    /** 会员签到广告任务：今日列表查询与任务处理完成 */
    const val FLAG_ANTMEMBER_MEMBER_SIGN_IN_AD_DONE: String = "AntMember::memberSignInAdTaskDone"

    /** RPC 今日硬阻塞停止标识；后缀为完整 RPC 方法名。 */
    const val FLAG_RPC_DAILY_RISK_STOP_PREFIX: String = "Rpc::dailyRiskStop::"

    /** 会员积分权益兑换：今日已完成权益列表刷新/扫描 */
    const val FLAG_ANTMEMBER_MEMBER_BENEFIT_REFRESH_DONE: String = "memberBenefit::refresh"

    /** 安心豆权益兑换：今日已完成列表扫描与已勾选处理 */
    const val FLAG_ANTMEMBER_BEAN_EXCHANGE_DONE: String = "AntMember::beanExchangeDone"

    /** 网商福利金：今日签到已处理 */
    const val FLAG_MYBANK_WELFARE_SIGN_DONE: String = "MyBankWelfare::signDone"

    /** 网商福利金：今日签到进入业务终态（奖励/预算耗尽等），当日不再重复请求；不代表签到已完成 */
    const val FLAG_MYBANK_WELFARE_SIGN_STOP: String = "MyBankWelfare::signStop"

    /** 网商福利金：今日兑换列表已刷新并处理已勾选项 */
    const val FLAG_MYBANK_WELFARE_EXCHANGE_REFRESH_DONE: String = "MyBankWelfare::exchangeRefreshDone"

    /** 网商福利金：今日任务中心已确认无可执行项 */
    const val FLAG_MYBANK_WELFARE_TASKS_DONE: String = "MyBankWelfare::tasksDone"

    /** 今日游戏中心签到、平台任务、乐豆和赚现金签到是否已处理 */
    const val FLAG_ANTMEMBER_GAME_CENTER_DONE = "AntMember::gameCenterDone"

    /** 游戏中心：今日签到、平台任务、乐豆与赚现金等基础部分已处理（外部游戏/宝箱仍待确认） */
    const val FLAG_ANTMEMBER_GAME_CENTER_BASE_DONE = "AntMember::gameCenterBaseDone"

    /** 游戏中心：今日签到已处理（每天只需一次，独立于聚合完成标记） */
    const val FLAG_ANTMEMBER_GAME_CENTER_SIGN_DONE = "AntMember::gameCenterSignDone"

    /** 游戏中心：今日赚现金签到已处理（每天只需一次，独立于聚合完成标记） */
    const val FLAG_ANTMEMBER_GAME_CENTER_P2E_SIGN_DONE = "AntMember::gameCenterP2eSignDone"

    /** 今日安心豆签到与守护者奖励是否已处理 */
    const val FLAG_ANTMEMBER_BEAN_SIGN_DONE = "AntMember::beanSignInDone"

    /** 今日安心豆抽奖是否已处理 */
    const val FLAG_ANTMEMBER_BEAN_DRAW_PRIZE_DONE = "AntMember::beanDrawPrizeDone"

    /** 今日蚂蚁保保障金是否已处理 */
    const val FLAG_ANTMEMBER_INSURED_GOLD_DONE = "AntMember::insuredGoldDone"

    /** 蚂蚁保保障金：任务中心今日完成标记前缀 */
    const val FLAG_ANTMEMBER_INSURED_TASK_CENTER_DONE_PREFIX = "AntMember::insuredTaskCenterDone::"

    /** 余额宝体验金：任务完成前缀 */
    const val FLAG_ANTMEMBER_YEB_EXP_GOLD_TASK_PREFIX = "AntMember::yebExpGoldTask::"

    /** 余额宝体验金：今日签到已处理 */
    const val FLAG_ANTMEMBER_YEB_EXP_GOLD_SIGN_DONE = "AntMember::yebExpGoldSignDone"

    /** 余额宝体验金：今日兑换检查已处理 */
    const val FLAG_ANTMEMBER_YEB_EXP_GOLD_EXCHANGE_DONE = "AntMember::yebExpGoldExchangeDone"

    /** 余额宝体验金：签到、券处理、兑换检查与任务流全部完成 */
    const val FLAG_ANTMEMBER_YEB_EXP_GOLD_DONE = "AntMember::yebExpGoldDone"

    /** 余额宝体验金：今日待使用券已转换 */
    const val FLAG_ANTMEMBER_YEB_EXP_GOLD_VOUCHER_CONVERT_DONE = "AntMember::yebExpGoldVoucherConvertDone"

    /** 账单贴纸：今日可领取贴纸及后续奖励已处理 */
    const val FLAG_ANTMEMBER_STICKERS_DONE = "AntMember::stickersDone"

    /** 账单拼贴世界：今日首页已确认无可继续处理项 */
    const val FLAG_ANTMEMBER_BILL_BLOCK_WORLD_DONE = "AntMember::billBlockWorldDone"

    // ============================================================
    // 芝麻信用 / 芝麻粒
    // ============================================================

    /** 芝麻信用：今日可执行任务轮次已确认完成 */
    const val FLAG_SESAME_DO_ALL_AVAILABLE_TASK: String = "AntSesameCredit::doAllAvailableSesameTask"

    /** 芝麻信用：成长锦囊接取已完成 */
    const val FLAG_SESAME_GROWTH_GUIDE_ACCEPT: String = "AntSesameCredit::doAllAvailableSesameTask::growthGuideAccept"

    /** 芝麻信用：信用任务与成长锦囊接取均已完成（聚合完成标记） */
    const val FLAG_SESAME_TASK_DONE: String = "AntSesameCredit::taskDone"

    /** 芝麻信用：今日可领取成就已全部扫描并领取 */
    const val FLAG_SESAME_ACHIEVEMENTS_DONE: String = "AntSesameCredit::achievementsDone"

    /** 芝麻树：今日任务奖励已确认处理完成 */
    const val FLAG_SESAME_ZHIMA_TREE_TASK_HANDLED_TODAY: String =
        "AntSesameCredit::zhimaTreeTaskHandledToday"

    /** 芝麻树：同一任务快照的不可重试动作当日止损。 */
    const val FLAG_SESAME_ZHIMA_TREE_ACTION_STOP_PREFIX = "AntSesameCredit::zhimaTreeActionStop::"

    /** 芝麻信用：当日加入任务次数已达上限 */
    const val FLAG_SESAME_JOIN_LIMIT_REACHED: String = "AntSesameCredit::sesameJoinLimitReached"

    /** 芝麻信用：瓜分报名已完成前缀（后缀为轮次，每天只需一次） */
    const val FLAG_SESAME_SPLIT_SIGNED_PREFIX: String = "AntSesameCredit::splitSigned::"

    /** 芝麻信用：今日是否已处理芝麻粒福利签到 */
    const val FLAG_SESAME_ZML_CHECKIN_DONE: String = "AntSesameCredit::zmlCheckInDone"

    /** 芝麻信用：今日是否已处理芝麻粒领取 */
    const val FLAG_SESAME_COLLECT_DONE: String = "AntSesameCredit::collectSesameDone"

    /** 芝麻炼金：今天普通任务列表已确认无待处理项 */
    const val FLAG_SESAME_ALCHEMY_TASKS_DONE = "AntSesameCredit::alchemy::tasksDone"

    /** 芝麻炼金：今日每日签到已处理（每天只需一次） */
    const val FLAG_SESAME_ALCHEMY_CHECKIN_DONE = "AntSesameCredit::alchemy::checkInDone"

    /** 芝麻炼金：今日时段奖励已确认处理（无任务/已领取/明日任务） */
    const val FLAG_SESAME_ALCHEMY_TIME_LIMIT_DONE = "AntSesameCredit::alchemy::timeLimitDone"

    /** 芝麻信用：芝麻粒炼金次日奖励是否已领取 */
    const val FLAG_SESAME_ALCHEMY_NEXT_DAY_AWARD: String = "AntSesameCredit::alchemy::nextDayAward"

    /** 芝麻炼金：签到、时段奖励、任务与次日奖励全部确认完成（聚合完成标记） */
    const val FLAG_SESAME_ALCHEMY_DONE = "AntSesameCredit::alchemy::done"

    /** 庄园芝麻大表鸽：最新炼金列表已确认今天没有后续雇佣任务 */
    const val FLAG_FARM_ZHIMA_PIGEON_HIRE_DONE: String =
        "AntFarm::zhimaPigeonHireDone"

    /** 芝麻信用：芝麻粒兑换今日是否已处理 */
    const val FLAG_SESAME_GRAIN_EXCHANGE_DONE: String = "AntSesameCredit::sesameGrainExchangeDone"

    /** 商家服务：每日签到 */
    const val FLAG_ANTMEMBER_MERCHANT_SIGN_DONE: String = "AntMember::merchantSignDone"

    /** 商家服务：今日积分任务是否已处理 */
    const val FLAG_ANTMEMBER_MERCHANT_MORE_TASK_DONE: String = "AntMember::merchantMoreTaskDone"

    /** 商家服务：开门打卡签到（06:00-12:00） */
    const val FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNIN_DONE: String = "AntMember::merchantKmdkSignInDone"

    /** 商家服务：开门打卡报名 */
    const val FLAG_ANTMEMBER_MERCHANT_KMDK_SIGNUP_DONE: String = "AntMember::merchantKmdkSignUpDone"

    /** 商家服务：开门打卡报名与上午签到均已处理 */
    const val FLAG_ANTMEMBER_MERCHANT_KMDK_DONE: String = "AntMember::merchantKmdkDone"

    /** 黄金票：今日是否已处理签到 */
    const val FLAG_ANTMEMBER_GOLD_TICKET_SIGN_DONE: String = "AntMember::goldTicketSignDone"

    /** 黄金票：首页收取/任务扫描是否已处理 */
    const val FLAG_ANTMEMBER_GOLD_TICKET_HOME_DONE: String = "AntMember::goldTicketHomeDone"

    /** 黄金票：福利中心任务是否已处理 */
    const val FLAG_ANTMEMBER_GOLD_TICKET_WELFARE_DONE: String = "AntMember::goldTicketWelfareDone"

    /** 黄金票：签到、首页任务与福利任务全部完成 */
    const val FLAG_ANTMEMBER_GOLD_TICKET_DONE: String = "AntMember::goldTicketDone"

    /** 黄金票：今日是否已完成提取检查，无需再次尝试 */
    const val FLAG_ANTMEMBER_GOLD_TICKET_CONSUME_DONE: String = "AntMember::goldTicketConsumeDone"

    // ============================================================
    // 运动任务（AntSports）
    // ============================================================

    /** 运动任务大厅：今日是否已循环处理 */
    const val FLAG_ANTSPORTS_TASK_CENTER_DONE: String = "Flag_AntSports_TaskCenter_Done"

    /** 人人3小时：已确认的捐赠次数及独立业务完成状态 */
    const val FLAG_THREE_HOURS_DONATE_COUNT = "AntSports::threeHoursDonateCount"
    const val FLAG_THREE_HOURS_DONATE_NO_REWARD = "AntSports::threeHoursDonateNoReward"
    const val FLAG_THREE_HOURS_VOTE_DONE = "AntSports::threeHoursVoteDone"
    const val FLAG_THREE_HOURS_WISH_DONE = "AntSports::threeHoursWishDone"
    const val FLAG_THREE_HOURS_STEPS_DONE = "AntSports::threeHoursStepsDone"

    /** 今日步数同步是否已完成 */
    const val FLAG_ANTSPORTS_SYNC_STEP_DONE: String = "FLAG_ANTSPORTS_syncStep_Done"

    /** 绿色经营：签到完成前缀（后缀为 sceneId，每天只需一次） */
    const val FLAG_GREEN_FINANCE_SIGN_DONE_PREFIX: String = "GreenFinance::signDone::"

    /** 绿色经营：签到明确不可用前缀（场景失效、未报名、次数限制等止损态，不展示为已完成） */
    const val FLAG_GREEN_FINANCE_SIGN_STOP_PREFIX: String = "GreenFinance::signStop::"

    /** 绿色经营：分类打卡完成前缀（后缀为打卡类型，每天只需一次） */
    const val FLAG_GREEN_FINANCE_TICK_DONE_PREFIX: String = "GreenFinance::tickDone::"

    /** 今日运动日常任务是否已完成 */
    const val FLAG_ANTSPORTS_DAILY_TASKS_DONE: String = "FLAG_ANTSPORTS_dailyTasks_Done"

    /** 文体中心：今日每日签到任务组已处理 */
    const val FLAG_ANTSPORTS_DAILY_SIGN_GROUP_DONE: String = "AntSports::sportsDailySignGroupDone"

    /** 文体中心：今日每日任务组已处理 */
    const val FLAG_ANTSPORTS_DAILY_GROUP_DONE: String = "AntSports::sportsDailyGroupDone"

    /** 运动：今日金币气泡已全部收取 */
    const val FLAG_ANTSPORTS_COIN_BUBBLE_DONE: String = "AntSports::coinBubbleReceivedToday"

    /** 今日运动问答是否已处理 */
    const val FLAG_ANTSPORTS_MOTION_DAILY_QUIZ_DONE: String = "AntSports::motionDailyQuizDone"

    /** 运动问答：健康奖励泡泡已完成领取回查 */
    const val FLAG_ANTSPORTS_MOTION_QUIZ_HEALTH_CONFIRMED = "AntSports::motionQuizHealthConfirmed"

    /** 运动问答：绿色能量已取得收取回执 */
    const val FLAG_ANTSPORTS_MOTION_QUIZ_GREEN_CONFIRMED = "AntSports::motionQuizGreenConfirmed"
    const val FLAG_ANTSPORTS_MOTION_QUIZ_WELFARE_CONFIRMED = "AntSports::motionQuizWelfareConfirmed"
    const val FLAG_ANTSPORTS_MOTION_QUIZ_WELFARE_LIMITED = "AntSports::motionQuizWelfareLimited"

    /** 运动签到：今日已处理或已进入业务止损 */
    const val FLAG_ANTSPORTS_CHECK_IN_HANDLED_TODAY: String = "AntSports::checkInHandledToday"

    /** 运动首页气泡任务：按 taskId 维度的当日冷却前缀 */
    const val FLAG_ANTSPORTS_HOME_BUBBLE_COOLDOWN_PREFIX = "AntSports::homeBubbleCooldown::"

    /** 运动首页气泡任务：完成动作已提交、等待服务端状态推进 */
    const val FLAG_ANTSPORTS_HOME_BUBBLE_SUBMITTED_PREFIX = "AntSports::homeBubbleSubmitted::"

    /** 运动首页气泡任务：已确认完成 */
    const val FLAG_ANTSPORTS_HOME_BUBBLE_DONE_PREFIX = "AntSports::homeBubbleDone::"

    /** 运动首页气泡奖励：按服务端记录 ID 确认已领取 */
    const val FLAG_ANTSPORTS_HOME_BUBBLE_REWARD_RECEIVED_PREFIX = "AntSports::homeBubbleRewardReceived::"

    /** 健康岛泡泡奖励：按服务端记录 ID 确认已领取 */
    const val FLAG_NEVERLAND_BUBBLE_REWARD_RECEIVED_PREFIX = "AntSports::neverlandBubbleRewardReceived::"

    /** 健康岛浏览任务或浏览泡泡：按 encryptValue 确认已领取 */
    const val FLAG_NEVERLAND_BUBBLE_ENCRYPT_RECEIVED_PREFIX = "AntSports::neverlandBubbleEncryptReceived::"

    /** 健康岛权益中心下拉奖励：按服务端 encryptValue 刷新确认已领取 */
    const val FLAG_NEVERLAND_RIGHTS_CENTER_DROPDOWN_RECEIVED_PREFIX =
        "AntSports::neverlandRightsCenterDropdownReceived::"

    /** 健康岛任务中心：任务动作已提交、等待服务端状态推进 */
    const val FLAG_NEVERLAND_TASK_SUBMITTED_PREFIX = "AntSports::neverlandTaskSubmitted::"

    /** 健康岛任务中心：按 taskId 确认已完成 */
    const val FLAG_NEVERLAND_TASK_DONE_PREFIX = "AntSports::neverlandTaskDone::"

    /** 走路挑战赛线上赛：今日运动进展已确认 */
    const val FLAG_ANTSPORTS_WALK_CHALLENGE_PROGRESS_DONE =
        "AntSports::walkChallengeProgressDoneToday"

    /** 运动路线：今日已尝试复活步数且无可继续复活资源 */
    const val FLAG_ANTSPORTS_ROUTE_REVIVE_TRIED = "AntSports::routeReviveTried"

    /** 健康岛：今日能量不足以执行单倍建造 */
    const val FLAG_ANTSPORTS_NEVERLAND_ENERGY_LIMIT = "AntSports::neverlandEnergyLimit"

    /** 健康岛任务：今日签到、任务大厅与独立浏览任务均已确认完成 */
    const val FLAG_ANTSPORTS_NEVERLAND_TASK_DONE = "AntSports::neverlandTaskDone"

    /** 健康岛自动建造：今日已达次数上限或能量不足停止 */
    const val FLAG_ANTSPORTS_NEVERLAND_GRID_DONE = "AntSports::neverlandGridDone"

    /** 人人3小时：健康能量捐赠今日已确认达到设定次数 */
    const val FLAG_THREE_HOURS_DONATE_DONE = "AntSports::threeHoursDonateDone"

    /** 运动任务：今日面板任务与运动问答均已确认完成 */
    const val FLAG_ANTSPORTS_TASKS_ALL_DONE = "AntSports::sportsTasksAllDone"

    /** 文体中心：今日签到组与日常任务组均已确认闭环 */
    const val FLAG_ANTSPORTS_TIYUBIZ_DONE = "AntSports::tiyubizDone"

    // ============================================================
    // 合种 / 海洋
    // ============================================================

    /** 真爱合种：今日已浇水 */
    const val FLAG_ANTCOOPERATE_LOVE_TEAM_WATER = "love::teamWater"

    /** 合种：今日召唤队友已处理 */
    const val FLAG_ANTCOOPERATE_BECKON_DONE = "AntCooperate::beckonDone"

    /** 神奇海洋：帮助好友清理垃圾今日已达到上限 */
    const val FLAG_ANTOCEAN_HELP_CLEAN_ALL_FRIEND_LIMIT = "Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT"

    /** 神奇海洋：今日任务列表已确认无可执行项 */
    const val FLAG_ANTOCEAN_TASKS_DONE = "AntOcean::tasksDone"

    /** 神奇海洋：连续访问任务今天已取得有效进度 */
    const val FLAG_ANTOCEAN_CONSECUTIVE_VISIT_DONE = "AntOcean::consecutiveVisitDone"

    /** 神奇海洋：完成动作被明确拒绝后，仅停止同一快照的当日重放。 */
    const val FLAG_ANTOCEAN_ACTION_STOP_PREFIX = "AntOcean::taskActionStop::"

    /** 海洋摸鱼：不可重试动作与主任务分开保存，便于独立清理。 */
    const val FLAG_ANTOCEAN_AIFISH_ACTION_STOP_PREFIX = "AntOcean::aiFishActionStop::"

    /** 海洋摸鱼：点赞回包已确认今日奖励额度耗尽。 */
    const val FLAG_ANTOCEAN_AIFISH_APPRAISE_LIMIT = "AntOcean::aiFishAppraiseLimit"

    // ============================================================
    // 神奇物种
    // ============================================================

    /** 神奇物种：今日卡片收集已由服务端确认完成 */
    const val FLAG_ANTDODO_DAILY_COLLECT_DONE = "AntDodo::dailyCollectDone"

    /** 神奇物种：今天连续抽卡已处理，累计进度仍待跨日推进 */
    const val FLAG_ANTDODO_CONSECUTIVE_COLLECT_DONE = "AntDodo::consecutiveCollectDone"

    /** 神奇物种：今天任务列表已确认无待处理项 */
    const val FLAG_ANTDODO_TASKS_DONE = "AntDodo::tasksDone"

    /** 神奇物种：今日可刮卡片已确认处理完毕 */
    const val FLAG_ANTDODO_SCRATCH_DONE = "AntDodo::scratchDone"

    // ============================================================
    // 生态保护
    // ============================================================

    /** 生态保护：今日古树保护已处理完所有配置城市 */
    const val FLAG_ECOPROTECTION_ANCIENT_TREE_DONE = "EcoProtection::ancientTreeDone"

    /** 生态保护：今日马拉松证书已处理完所有可申请活动 */
    const val FLAG_ECOPROTECTION_MARATHON_DONE = "EcoProtection::marathonDone"

    // ============================================================
    // 农场 / 新村 / 团队
    // ============================================================

    /** 团队浇水：今日次数统计 */
    const val FLAG_TEAM_WATER_DAILY_COUNT: String = "Flag_Team_Weater_Daily_Count"

    /** 农场：今天日常任务列表已确认无待处理项 */
    const val FLAG_ANTORCHARD_TASKS_DONE = "AntOrchard::tasksDone"
    const val FLAG_ANTORCHARD_HOME_GAME_DONE_PREFIX = "AntOrchard::homeGameDone::"
    const val FLAG_ANTFOREST_READ_DONE = "AntForest::readDone"

    /** 农场组件：每日回访奖励 */
    const val FLAG_ANTORCHARD_WIDGET_DAILY_AWARD: String = "Flag_Antorchard_Widget_Daily_Award"

    /** 农场：今日签到已处理（每天只需一次） */
    const val FLAG_ANTORCHARD_SIGN_DONE: String = "AntOrchard::signDone"

    /** 农场：今日每日肥料礼盒已处理 */
    const val FLAG_ANTORCHARD_DAILY_FERTILIZER_DONE: String = "AntOrchard::dailyFertilizerDone"

    /** 农场：今日营地接管已处理 */
    const val FLAG_ANTORCHARD_CAMP_TAKEOVER_DONE: String = "AntOrchard::campTakeoverDone"

    /** 农场七日礼包：今日已领取（每天只需一次） */
    const val FLAG_ANTORCHARD_LOTTERY_PLUS_RECEIVED: String = "AntOrchard::lotteryPlusReceived"

    /** 庄园七日礼包：今日已领取（每天只需一次） */
    const val FLAG_FARM_LOTTERY_PLUS_RECEIVED: String = "AntFarm::lotteryPlusReceived"

    /** 农场：今日施肥次数 */
    const val FLAG_ANTORCHARD_SPREAD_MANURE_COUNT: String = "FLAG_Antorchard_SpreadManure_Count"

    /** 摇钱树：今日施肥次数 */
    const val FLAG_ANTORCHARD_SPREAD_MANURE_COUNT_YEB = "ANTORCHARD_SPREAD_MANURE_COUNT_YEB"

    // ============================================================
    // 金豆夺宝
    // ============================================================

    /** 金豆夺宝：今日自动换豆消耗的肥料 */
    const val FLAG_GOLDEN_BEAN_MANURE_EXCHANGE_AMOUNT =
        "GOLDEN_BEAN_MANURE_EXCHANGE_AMOUNT"

    /** 金豆夺宝：今日芝麻粒换豆已确认获得的金豆 */
    const val FLAG_GOLDEN_BEAN_ZHIMA_EXCHANGE_BEAN_AMOUNT =
        "GOLDEN_BEAN_ZHIMA_EXCHANGE_BEAN_AMOUNT"

    /** 金豆夺宝：今日任务列表已确认无可执行项 */
    const val FLAG_GOLDEN_BEAN_TASKS_DONE = "GoldenBeanTreasure::tasksDone"

    /** 金豆夺宝：今日求签已确认完成 */
    const val FLAG_GOLDEN_BEAN_FORTUNE_DRAWN = "GoldenBeanTreasure::fortuneDrawn"

    /** 金豆夺宝：今日签到已处理（每天只需一次） */
    const val FLAG_GOLDEN_BEAN_SIGN_DONE = "GoldenBeanTreasure::signDone"

    /** 金豆夺宝：签到后已成功登记新村联动子任务 */
    const val FLAG_GOLDEN_BEAN_STALL_RESUMED = "GoldenBeanTreasure::stallResumed"

    /** 金豆商城：按商品规格记录今日已确认兑换次数 */
    const val FLAG_GOLDEN_BEAN_MALL_EXCHANGE_COUNT_PREFIX = "GoldenBeanTreasure::mallExchangeCount::"

    /** 摇钱树：今日是否已收取金币树奖励 */
    const val FLAG_ANTORCHARD_MONEY_TREE_COLLECTED = "ANTORCHARD_MONEY_TREE_COLLECTED"

    /** 农场好友助力：好友关系无效前缀 */
    const val FLAG_ANTORCHARD_ASSIST_RELATION_INVALID_PREFIX = "orchard::assistRelationInvalid::"

    /** 农场抽抽乐：今日已探测新一轮活动（探测成功或服务端确认失效均消耗，当日不再探测，跨日自动重置） */
    const val FLAG_ANTORCHARD_DRAW_ACTIVITY_PROBED = "orchard::drawActivityProbed"

    /** 蚂蚁新村：今日丢肥料是否达到上限 */
    const val FLAG_ANTSTALL_THROW_MANURE_LIMIT: String = "Flag_AntStall_Throw_Manure_Limit"

    /** 蚂蚁新村：今日任务列表已确认无可执行项 */
    const val FLAG_ANTSTALL_TASKS_DONE: String = "AntStall::tasksDone"

    /** 蚂蚁新村：今日签到已处理（每天只需一次） */
    const val FLAG_ANTSTALL_SIGN_DONE: String = "AntStall::signDone"

    /** 蚂蚁新村：今日村庄升级检查已处理 */
    const val FLAG_ANTSTALL_ROADMAP_CHECKED_TODAY: String = "AntStall::roadmapCheckedToday"

    /** 蚂蚁新村：村庄路线图今日已进入前缀 */
    const val FLAG_ANTSTALL_ROADMAP_VISITED_PREFIX: String = "stall::roadmap::"

    /** 蚂蚁新村：今日公益捐赠已确认完成 */
    const val FLAG_ANTSTALL_DONATE_DONE: String = "AntStall::donateDone"

    /** 蚂蚁新村：今日好友助力已确认处理 */
    const val FLAG_ANTSTALL_ASSIST_DONE: String = "AntStall::assistDone"

    /** 蚂蚁新村：今日贴罚单已贴完 */
    const val FLAG_ANTSTALL_TICKET_DONE: String = "AntStall::ticketDone"

    /** 今日小鸡抽抽乐是否已完成 */
    const val FLAG_FARM_CHOUCHOULE_FINISHED = "antFarm::chouChouLeFinished"

    /** 今日改分/小游戏是否已完成 */
    const val FLAG_FARM_GAME_FINISHED = "antFarm::farmGameFinished"

    /** 庄园：今日已确认完成小鸡换装 */
    const val FLAG_FARM_ORNAMENT_DRESSED = "antFarm::ornamentDressed"

    /** 庄园：今日已确认完成小鸡日记贴贴 */
    const val FLAG_FARM_DIARY_TIETIE_DONE = "antFarm::diaryTietieDone"

    /** 庄园家庭：今日请客吃美食完成前缀（后缀为家庭与餐段） */
    const val FLAG_FARM_FAMILY_MEAL_PREFIX = "antFarm::familyMeal::"

    /** 今日多阶段任务是否已完成 */
    const val FLAG_FARM_MULTI_STAGE_TASK_FINISHED = "AntFarm::multiStageTaskFinished"

    /** 庄园：加速卡每日次数上限标记 */
    const val FLAG_FARM_ACCELERATE_LIMIT = "antFarm::accelerateLimit"

    /** 庄园：加饭卡今日已使用次数（每日上限 2 次） */
    const val FLAG_FARM_BIG_EATER_USED_COUNT = "antFarm::bigEaterUsedCount"

    /** 庄园：日常特殊食品今日已使用数量 */
    const val FLAG_FARM_SPECIAL_FOOD_DAILY_COUNT = "antFarm::specialFoodDailyCount"

    /** 庄园：日常特殊食品今日已达自定义上限 */
    const val FLAG_FARM_SPECIAL_FOOD_LIMIT = "antFarm::specialFoodLimit"

    /** 庄园：排位赛与爱心鸡结号共用的特殊食品今日已使用数量 */
    const val FLAG_FARM_SPECIAL_FOOD_ACTIVITY_DAILY_COUNT = "antFarm::specialFoodActivityDailyCount"

    /** 庄园：活动特殊食品今日已达自定义上限 */
    const val FLAG_FARM_SPECIAL_FOOD_ACTIVITY_LIMIT = "antFarm::specialFoodActivityLimit"

    /** 庄园：今日成功赠送食材总次数 */
    const val FLAG_FARM_AI_KITCHEN_SHARE_DAILY_COUNT = "antFarm::aiKitchenShareDailyCount"

    /** 庄园：今日向对应好友成功赠送食材的次数 */
    const val FLAG_FARM_AI_KITCHEN_SHARE_FRIEND_COUNT_PREFIX = "antFarm::aiKitchenShareFriendCount::"

    /** 庄园：明确返回食谱未配置的库存项，次日重新尝试 */
    const val FLAG_FARM_UNUSABLE_CUISINE_PREFIX = "antFarm::unusableCuisine::"

    /** 庄园：今日是否已签到 */
    const val FLAG_FARM_SIGNED = "antFarm::signed"

    /** 庄园：今日帮喂次数已达上限 */
    const val FLAG_FARM_FEED_FRIEND_LIMIT = "antFarm::feedFriendLimit"

    /** 庄园：按好友维度记录帮喂上限的前缀 */
    const val FLAG_FARM_FEED_FRIEND_LIMIT_PREFIX = "antFarm::feedFriendLimit::"

    /** 庄园：乐园币兑换达到上限的前缀 */
    const val FLAG_FARM_PARADISE_COIN_EXCHANGE_LIMIT_PREFIX = "farm::paradiseCoinExchangeLimit::"

    /** 庄园：任务限流标记前缀 */
    const val FLAG_FARM_TASK_LIMIT_PREFIX = "farm::task::limit::"

    /** 庄园：好友串门邀请今日已处理 */
    const val FLAG_FARM_INVITE_FRIEND_VISIT_FAMILY = "antFarm::inviteFriendVisitFamily"

    /** 庄园答题：今日已答题 */
    const val FLAG_FARM_QUESTION_ANSWERED = "farmQuestion::answered"

    /** 庄园答题：今日已缓存明日答案 */
    const val FLAG_FARM_QUESTION_CACHE = "farmQuestion::cache"

    /** 庄园抽抽乐：限时任务今日已结束前缀 */
    const val FLAG_FARM_CHOUCHOULE_LIMITED_ENDED_PREFIX = "antFarm::chouchouleLimitedEnded::"

    /** 庄园：普通每日公益捐蛋今日已完成前缀 */
    const val FLAG_FARM_DAILY_DONATION_DONE_PREFIX = "antFarm::dailyDonationDone|"

    /** 庄园：今日已捐蛋总数，普通公益捐蛋与爱心鸡结号共享 */
    const val FLAG_FARM_DONATION_COUNT = "antFarm::donationCount|"

    /** 庄园：服务端明确报告活动入口未开启，今日停止爱心鸡结号入口 */
    const val FLAG_FARM_DONATION_COMPETITION_UNAVAILABLE = "antFarm::donationCompetitionUnavailable"

    /** 庄园家庭：今日签到已处理 */
    const val FLAG_FARM_FAMILY_SIGNED = "antFarm::familyDailySign"

    /** 庄园家庭：今日一起睡觉已处理 */
    const val FLAG_FARM_FAMILY_SLEEP_TOGETHER = "antFarm::familySleepTogether"

    /** 庄园家庭：今日道早安已处理 */
    const val FLAG_FARM_FAMILY_DELIVER_MSG_SEND = "antFarm::deliverMsgSend"

    /** 庄园家庭：今日好友分享已处理 */
    const val FLAG_FARM_FAMILY_SHARE_TO_FRIENDS = "antFarm::familyShareToFriends"

    /** 庄园家庭：今日家庭捐步已处理（每天只需一次） */
    const val FLAG_FARM_FAMILY_DONATE_STEP_DONE = "AntFarm::familyDonateStepDone"

    /** 庄园家庭装扮：按活动 ID 标记今日已完成检查 */
    const val FLAG_FARM_FAMILY_DECORATION_CHECK_DONE_PREFIX = "antFarm::familyDecorationCheckDone::"

    /** 森林：限时能量雨机会今日使用前缀 */
    const val FLAG_FOREST_RAIN_LIMIT_TIME_CHANCE_PREFIX = "AntForest::useEnergyRainChanceCard::LIMIT_TIME_ENERGY_RAIN_CHANCE::"

    /** 森林：能量雨赠送已达到今日上限标记 */
    const val FLAG_FOREST_RAIN_GRANT_EXCEED = "AntForest::grantEnergyRainExceed"

    /** 森林：能量雨附加游戏任务标记 */
    const val FLAG_FOREST_RAIN_GAME_TASK = "AntForest::EnergyRainGameTask"

    /** 森林：今日已实际完成至少一次能量雨 */
    const val FLAG_FOREST_RAIN_PLAYED_TODAY = "AntForest::energyRainPlayed"
}
