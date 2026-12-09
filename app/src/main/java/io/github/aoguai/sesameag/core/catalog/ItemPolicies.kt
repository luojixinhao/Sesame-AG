package io.github.aoguai.sesameag.core.catalog

/**
 * [LOCAL FEATURE] 大项策略表：执行顺序、依赖、并发组。
 *
 * 只登记大项级规则，替代 TaskRunner.buildExecutionBatches() 里的 12 段硬编码。
 */
data class MajorPolicy(
    val code: String,
    val name: String,
    val tier: ItemTier,
    /** 波次序号：小的先跑。同号可以在同一波次内并发（需 parallel=true）。 */
    val wave: Int,
    val dependsOn: List<String> = emptyList(),
    val group: String? = null,
    /** 是否与同波次其他大项并行；默认 false（并发=1 时等价串行）。 */
    val parallel: Boolean = false,
    /** 只在该时间窗内执行（如能量雨），格式交由 TimeTriggerParser 处理。 */
    val timeWindow: String? = null,
    /** 服务端整模块受限时 dashboard 给出的建议文案。 */
    val moduleWideRiskHint: String? = null,
)

/**
 * [LOCAL FEATURE] 大项与关键小项的策略登记。
 *
 * 设计原则：
 * - 大项全部显式登记（19 个任务大项）；
 * - 小项只登记需要特殊语义的（每日一次性、次数型、需并行、RPC 归因）；
 * - 其余小项走 [ItemPolicy.DEFAULT]，由 ItemCatalog 自动派生。
 */
object ItemPolicies {
    private fun major(
        code: String,
        name: String,
        tier: ItemTier,
        wave: Int,
        dependsOn: List<String> = emptyList(),
        group: String? = null,
        parallel: Boolean = false,
        timeWindow: String? = null,
        moduleWideRiskHint: String? = null,
    ) = MajorPolicy(code, name, tier, wave, dependsOn, group, parallel, timeWindow, moduleWideRiskHint)

    /** 大项策略：顺序即波次，依赖即资源链。 */
    val majors: List<MajorPolicy> = listOf(
        major("AntSports", "运动", ItemTier.REWARD, wave = 0, group = "pre"),
        major("YouthPrivilege", "青春特权", ItemTier.REWARD, wave = 0, dependsOn = listOf("AntSports"), group = "pre"),
        major(
            "AntForest", "蚂蚁森林", ItemTier.ONCE_DAILY, wave = 1,
            dependsOn = listOf("YouthPrivilege"), group = "forest",
            moduleWideRiskHint = "暂时无法使用蚂蚁森林",
        ),
        major(
            "AntForestPatrol", "保护地巡护", ItemTier.REWARD, wave = 1,
            dependsOn = listOf("AntSports", "AntForest"), group = "forest",
        ),
        major("AntOcean", "神奇海洋", ItemTier.REWARD, wave = 1, dependsOn = listOf("AntForestPatrol"), group = "forest"),
        major("AntOrchard", "农场", ItemTier.CONSUME, wave = 2, dependsOn = listOf("AntForest"), group = "consume"),
        major("AntFarm", "蚂蚁庄园", ItemTier.CONSUME, wave = 2, dependsOn = listOf("AntOrchard"), group = "consume"),
        major("AntMember", "会员", ItemTier.CONSUME, wave = 2, dependsOn = listOf("AntFarm"), group = "consume"),
        major(
            "AntDodo", "神奇物种", ItemTier.CONSUME, wave = 2,
            dependsOn = listOf("AntForest", "AntMember"), group = "consume",
        ),
        major("AntSesameCredit", "芝麻信用", ItemTier.CONSUME, wave = 2, dependsOn = listOf("AntMember"), group = "consume"),
        major(
            "GoldenBeanTreasure", "金豆夺宝", ItemTier.CONSUME, wave = 2,
            dependsOn = listOf("AntOrchard", "AntSesameCredit"), group = "consume",
        ),
        major("AntStall", "蚂蚁新村", ItemTier.REWARD, wave = 3, dependsOn = listOf("AntForest"), group = "tail", parallel = true),
        major("GreenFinance", "绿色经营", ItemTier.REWARD, wave = 3, group = "tail", parallel = true),
        major("MyBankWelfare", "网商福利金", ItemTier.REWARD, wave = 3, group = "tail", parallel = true),
        // 合种 / 古树 / 保护地共用森林能量，必须排在所有森林能量消费者的最后一批，
        // 否则会抢在农场/会员之前把能量花掉（旧实现即放在末批）。这里给它们独立的末波。
        major("AntCooperate", "合种", ItemTier.CONSUME, wave = 4, dependsOn = listOf("AntForest"), group = "forest-tail"),
        major("EcoProtection", "古树保护", ItemTier.LOW, wave = 4, dependsOn = listOf("AntForest"), group = "forest-tail"),
        major("Reserve", "保护地", ItemTier.LOW, wave = 4, dependsOn = listOf("AntForest"), group = "forest-tail"),
        major("ManualTaskModel", "手动任务", ItemTier.LOW, wave = 5, group = "manual"),
        major("AnswerAI", "AI 答题", ItemTier.LOW, wave = 5, group = "manual"),
    ).sortedWith(compareBy({ it.wave }, { it.code }))

    private fun onceDaily(model: String, vararg fields: String) =
        fields.associate { "$model/$it" to ItemPolicy(kind = ItemKind.SWITCH, tier = ItemTier.ONCE_DAILY, onceDaily = true) }

    private fun consume(model: String, vararg fields: String) =
        fields.associate { "$model/$it" to ItemPolicy(kind = ItemKind.SWITCH, tier = ItemTier.CONSUME) }

    private fun params(model: String, vararg fields: String) =
        fields.associate { "$model/$it" to ItemPolicy.PARAM }

    /**
     * [LOCAL FEATURE] 非布尔但承载真实业务的小项。
     *
     * 它们不是开关，却对应独立动作（好友列表驱动浇水/摆摊/助力、兑换列表驱动领奖等），
     * 必须参与统计与风控屏蔽，否则这些业务在面板上完全不可见。
     */
    private fun business(model: String, vararg fields: String) =
        fields.associate { "$model/$it" to ItemPolicy(kind = ItemKind.BUSINESS, tier = ItemTier.CONSUME) }

    private fun switch(
        model: String,
        field: String,
        policy: ItemPolicy,
    ) = "$model/$field" to policy

    /**
     * 小项显式策略。
     *
     * 说明：只登记「非默认」的小项，其余由 ItemCatalog 根据字段类型自动判定：
     * BooleanModelField → SWITCH(REWARD)，其他 → PARAM。
     *
     * [LOCAL FEATURE] 构造分两阶段：先登记开关/参数，最后统一覆盖业务型，
     * 保证 `business()` 永远优先——否则同名字段被 `params()` 后写覆盖后，
     * 该业务会在面板上凭空消失（真机验证踩过）。
     */
    val items: Map<String, ItemPolicy> = run {
        val switchAndParam = buildMap {
        // ---------- 基础 ----------
        putAll(params("BaseModel",
            "checkInterval", "offlineCooldown", "taskExecutionRounds",
            "taskMaxConcurrency", "taskOrderMode", "taskOrderPriority", "taskTimeout",
            "modelSleepTime", "execAtTimeList", "wakenAtTimeList", "energyTime",
            "timedTaskModel", "waitWhenException", "exceptionPauseThreshold",
            "setMaxErrorCount", "logTotalSizeCapMb", "sendHookDataUrl", "toastPerfix",
            "defaultCityCode",
        ))
        put("BaseModel/enable", ItemPolicy.GROUP)
        put("BaseModel/riskItemSuspendEnabled", ItemPolicy(kind = ItemKind.SWITCH, tier = ItemTier.REWARD))

        // ---------- 蚂蚁森林 ----------
        putAll(onceDaily("AntForest",
            "collectEnergy", "batchRobEnergy", "forestDailyDress", "forestRead", "forestMarket",
            "ecoLife", "ecoLifeOpen", "collectGiftBox", "continuousCarbonOffset",
        ))
        putAll(consume("AntForest", "vitalityExchange", "forestChouChouLe", "forestCharityWater", "wateringEnabled"))
        // 只保留真正的数值/时间参数；承载业务的字段统一在下方 business() 登记，
        // 否则这里的 PARAM 会覆盖掉 BUSINESS（真机验证发现 doubleCard 等未被统计）。
        putAll(params("AntForest",
            "whackMoleTime", "energyRainTime", "ecoLifeTime",
            "CollectSelfEnergyThreshold", "robExpandCardLimt", "CollectBombEnergyLimit",
            "doubleCountLimit", "doubleCardTime", "bubbleBoostTime",
            "shieldRenewThresholdHours", "robExpandCardTime",
            "robExpandCardReplaceRemainDays", "robExpandCardForceReplaceExpireDays",
            "waterFriendCount", "friendProcessConcurrency", "tryCount", "retryInterval",
            "helpFriendCollectType", "helpFriendCollectListLimit",
            "returnWater10", "returnWater18", "returnWater33",
            "queryInterval", "collectInterval", "doubleCollectInterval",
        ))
        put(
            "AntForest/energyRain",
            ItemPolicy(
                tier = ItemTier.REWARD, timeWindow = "energyRainTime",
                rpcHints = listOf("energyRain"),
            ),
        )
        put("AntForest/whackMoleMode", ItemPolicy(kind = ItemKind.PARAM, tier = ItemTier.REWARD))

        // ---------- 保护地巡护 ----------
        putAll(params("AntForestPatrol", "dispatchPriority", "dispatchStrategy", "certificateEnergyReserve"))
        putAll(consume("AntForestPatrol", "exchangeCertificate", "earlyExchangeCertificate"))

        // ---------- 农场 ----------
        putAll(params("AntOrchard", "plantMode", "executeInterval", "orchardSpreadManureCount",
            "orchardSpreadManureCountYeb", "assistFriendList"))
        putAll(onceDaily("AntOrchard", "receiveSevenDayGift"))
        putAll(consume("AntOrchard", "orchardChouChouLe", "orchardAutoPlant"))

        // ---------- 蚂蚁庄园 ----------
        putAll(params("AntFarm"))
        putAll(onceDaily("AntFarm", "family", "donation", "enableChouchoule"))
        putAll(consume("AntFarm",
            "useBigEaterTool", "useAccelerateTool", "useSpecialFood", "useNewEggCard",
            "useFenceTool", "useDollTool", "useFullRewardTool", "autoExchange",
            "paradiseCoinExchangeBenefit", "queryOrnamentMall",
        ))

        // ---------- 运动 ----------
        putAll(params("AntSports", "syncStepCount", "earliestSyncStepTime", "minExchangeCount"))
        putAll(onceDaily("AntSports",
            "threeHoursDonate", "threeHoursVote", "threeHoursWish", "threeHoursSteps",
            "receiveCoinAsset", "tiyubiz",
        ))
        putAll(consume("AntSports", "sportsEnergyExchange", "neverlandGrid", "walk"))

        // ---------- 会员 ----------
        putAll(onceDaily("AntMember",
            "memberSign", "enableGameCenter", "beanSignIn", "collectInsuredGold",
            "merchantSign", "merchantKmdk", "enableGoldTicket", "CollectStickers",
        ))
        putAll(consume("AntMember",
            "memberTask", "memberSignPageTask", "memberSignInAdTask", "yebExpGold",
            "memberPointExchangeBenefit", "enableGoldTicketConsume", "beanExchangeRight",
            "beanDrawPrize", "billBlockWorld", "expressWelfare", "merchantMoreTask",
        ))

        // ---------- 芝麻信用 ----------
        putAll(onceDaily("AntSesameCredit",
            "sesameSplitActivity", "collectSesame", "collectSesameWithOneClick", "sesameGrainExchange",
        ))
        putAll(consume("AntSesameCredit",
            "sesameTask", "sesameAchievements", "sesameAlchemy", "sesameAlchemyConsume",
            "enableZhimaTree",
        ))
        put("AntSesameCredit/sesameGrainExchangeList", ItemPolicy.PARAM)

        // ---------- 金豆夺宝 ----------
        putAll(params("GoldenBeanTreasure",
            "executeInterval", "goldenBeanManureExchangeDailyReserveAmount",
            "goldenBeanManureRemainingAmount", "goldenBeanSesameExchangeDailyBeanAmount",
            "goldenBeanMallExchangeList",
        ))
        putAll(onceDaily("GoldenBeanTreasure", "goldenBeanTreasure"))
        putAll(consume("GoldenBeanTreasure", "goldenBeanMallExchange"))

        // ---------- 蚂蚁新村 ----------
        // 摆摊/收摊/新村任务共用 `com.alipay.antstall.shop.list`，方法名本身无法区分，
        // 所以调用点用 ItemContext 显式标注归属；这里的 rpcHints 只覆盖各自动作独有的接口。
        putAll(onceDaily("AntStall", "roadmap", "stallDonate"))
        putAll(consume("AntStall",
            "stallAutoTicket", "stallThrowManure",
            "stallInviteShop", "stallAllowOpenReject", "stallInviteRegister", "stallAssistFriend",
        ))
        put(
            "AntStall/stallAutoTask",
            ItemPolicy(
                kind = ItemKind.SWITCH, tier = ItemTier.ONCE_DAILY, onceDaily = true,
                rpcHints = listOf("antstall.task.list", "antiep.finishTask", "antiep.receiveTaskAward"),
            ),
        )
        put(
            "AntStall/stallAutoOpen",
            ItemPolicy(
                kind = ItemKind.SWITCH, tier = ItemTier.CONSUME,
                rpcHints = listOf("antstall.user.shop.open", "antstall.user.shop.oneKeyInviteOpenShop"),
            ),
        )
        put(
            "AntStall/stallAutoClose",
            ItemPolicy(
                kind = ItemKind.SWITCH, tier = ItemTier.CONSUME,
                rpcHints = listOf("antstall.user.shop.close"),
            ),
        )
        putAll(params("AntStall",
            "stallOpenType", "stallOpenList", "stallSelfOpenTime", "stallTicketType",
            "stallTicketList", "stallThrowManureType", "stallThrowManureList",
            "stallInviteShopType", "stallInviteShopList", "stallAllowOpenTime",
            "stallWhiteList", "stallBlackList", "stallInviteRegisterList", "assistFriendList",
        ))

        // ---------- 神奇海洋 ----------
        putAll(onceDaily("AntOcean", "dailyOceanTask"))
        putAll(consume("AntOcean",
            "cleanOcean", "cleanOceanFriend", "exchangeProp", "usePropByType",
            "PDL_task", "aiFishEnable", "aiFishAutoTask", "aiFishExchangeCertificate",
        ))
        putAll(params("AntOcean", "cleanOceanType", "cleanOceanList", "userprotectType", "protectOceanList"))

        // ---------- 神奇物种 ----------
        putAll(onceDaily("AntDodo", "scratchCard"))
        putAll(consume("AntDodo",
            "collectToFriend", "useProp", "usePropCollectTimes7Days",
            "usePropCollectHistoryAnimal7Days", "usePropCollectToFriendTimes7Days", "autoGenerateBook",
        ))
        putAll(params("AntDodo", "collectToFriendType", "collectToFriendList", "sendFriendCard"))

        // ---------- 青春特权 ----------
        putAll(onceDaily("YouthPrivilege",
            "youthPrivilegeCheckIn", "youthPrivilegeForestProps", "youthPrivilegeTasks",
        ))
        putAll(consume("YouthPrivilege", "youthPrivilegeMultiDraws"))

        // ---------- 合种 ----------
        putAll(params("AntCooperate",
            "cooperateWaterList", "cooperateWaterTotalLimitList", "loveCooperateWaterNum",
            "teamCooperateWaterNum", "teamCooperateWaterTotalLimit",
        ))
        putAll(consume("AntCooperate", "cooperateWater", "loveCooperateWater"))
        putAll(onceDaily("AntCooperate", "cooperateSendCooperateBeckon"))

        // ---------- 绿色经营 ----------
        putAll(onceDaily("GreenFinance",
            "greenFinanceLsxd", "greenFinanceLscg", "greenFinanceLsbg",
            "greenFinanceWdxd", "greenFinanceLswl",
        ))
        putAll(consume("GreenFinance", "greenFinancePointFriend", "greenFinanceDonation"))

        // ---------- 网商福利金 ----------
        putAll(onceDaily("MyBankWelfare", "myBankWelfareSign"))
        putAll(consume("MyBankWelfare", "myBankWelfareTask", "myBankWelfareExchange"))
        put("MyBankWelfare/myBankWelfareExchangeList", ItemPolicy.PARAM)

        // ---------- 古树 / 保护地 ----------
        putAll(consume("EcoProtection", "ancientTreeOnlyWeek"))
        putAll(params("EcoProtection", "ancientTreeCityCodeList", "marathonEnergyLimit"))
        putAll(params("Reserve", "reserveList", "certificateTargets", "reserveEnergy"))

        // ---------- 手动任务 ----------
        putAll(consume("ManualTaskModel",
            "forestWhackMole", "forestEnergyRain", "exchangeEnergyRainCard",
            "farmSendBackAnimal", "farmGameLogic", "farmChouChouLe",
        ))

        // ---------- AI 答题 ----------
        putAll(params("AnswerAI", "aiApiKey", "aiBaseUrl", "aiModel", "aiMaxTokens", "aiProvider", "aiApiFormat"))
        }
        switchAndParam + buildMap {
        // ---------- 非布尔但承载真实业务的小项（第二阶段，强制覆盖上面的参数登记）----------
        //
        // 依据：真机日志里这些业务各自有独立动作量（forest.log 中保护罩 603 次、
        // 炸弹卡 318 次、浇水 220 次、双击卡 141 次…），但对应字段不是布尔开关，
        // 之前被当成纯参数，导致面板完全看不到它们。
        putAll(business("AntForest",
            // 道具消耗类：每个都有独立的查询/使用 RPC
            "doubleCard", "bubbleBoostCard", "shieldCard", "energyBombCardType",
            "robExpandCard", "robExpandCardGoal", "robExpandCardDowngrade", "stealthCard",
            // 好友列表驱动的动作
            "waterFriendList", "waterFriendGramList", "dontCollectList",
            "giveEnergyRainList", "whoYouWantToGiveTo", "helpFriendCollectList",
            // 兑换与项目选择
            "vitalityExchangeList", "vitalityExchangeStockLimits", "medicalHealthOption",
            "ecoLifeOption",
            // 手速/能量雨的可执行模式（非纯数值）
            "whackMoleMode", "CollectSelfEnergyType",
        ))
        putAll(business("AntSports",
            "sportsEnergyExchangeList", "originBossIdList", "battleForFriendType",
            "walkPathTheme", "threeHoursDonateTier", "threeHoursVoteStrategy",
        ))
        putAll(business("AntFarm",
            "aiKitchenStrategy", "aiKitchenShareFriendList",
            "getFeedlList", "visitFriendList", "notifyFriendList", "familyShareList",
            "autoExchangeList", "autoExchangeOrnamentLevel", "paradiseCoinExchangeBenefitList",
        ))
        putAll(business("AntOrchard", "assistFriendList"))
        putAll(business("AntStall",
            "stallOpenList", "stallOpenType",
            "stallTicketList", "stallTicketType",
            "stallThrowManureList", "stallThrowManureType",
            "stallInviteShopList", "stallInviteShopType",
            "stallWhiteList", "stallBlackList", "stallInviteRegisterList",
            "assistFriendList",
        ))
        putAll(business("AntOcean", "cleanOceanList", "cleanOceanType", "protectOceanList", "userprotectType"))
        putAll(business("AntDodo", "collectToFriendList", "collectToFriendType", "sendFriendCard"))
        putAll(business("AntMember",
            "memberPointExchangeBenefitList", "beanExchangeRightList", "billCoinExchangeList",
        ))
        putAll(business("AntSesameCredit", "sesameGrainExchangeList"))
        putAll(business("GoldenBeanTreasure", "goldenBeanMallExchangeList"))
        putAll(business("MyBankWelfare", "myBankWelfareExchangeList"))
        putAll(business("EcoProtection", "ancientTreeCityCodeList"))
        putAll(business("Reserve", "reserveList", "certificateTargets"))
        putAll(business("AntCooperate", "cooperateWaterList", "cooperateWaterTotalLimitList"))
        }
    }

    /** 大项代码 → 策略。 */
    val majorByCode: Map<String, MajorPolicy> = majors.associateBy { it.code }

    fun major(code: String): MajorPolicy? = majorByCode[code]

    fun item(key: ItemKey): ItemPolicy = items[key.toString()] ?: ItemPolicy.DEFAULT
}
