# 大项 / 小项清单（lxSelf）

> 本文档由 `ItemPolicies` 与各模块 `getFields()` 对齐维护。
> 类型：`B`=开关小项（参与统计与风控屏蔽）｜`P`=参数（不参与统计）｜`G`=大项总开关。
> 默认值：新配置首次生成时按下表应用；已存在的配置不会被覆盖。

## 一、大项与执行波次

波次越小越先执行；`parallel=true` 的组内可同波并发，其余串行（默认并发数 = 1）。

| 波次 | 大项代码 | 名称 | 依赖 | 并发组 | 可并行 |
| --- | --- | --- | --- | --- | --- |
| 0 | `AntSports` | 运动 | — | `pre` | 否 |
| 0 | `YouthPrivilege` | 青春特权 | AntSports | `pre` | 否 |
| 1 | `AntForest` | 蚂蚁森林 | YouthPrivilege | `forest` | 否 |
| 1 | `AntForestPatrol` | 保护地巡护 | AntSports, AntForest | `forest` | 否 |
| 1 | `AntOcean` | 神奇海洋 | AntForestPatrol | `forest` | 否 |
| 2 | `AntOrchard` | 农场 | AntForest | `consume` | 否 |
| 2 | `AntFarm` | 蚂蚁庄园 | AntOrchard | `consume` | 否 |
| 2 | `AntMember` | 会员 | AntFarm | `consume` | 否 |
| 2 | `AntDodo` | 神奇物种 | AntForest, AntMember | `consume` | 否 |
| 2 | `AntSesameCredit` | 芝麻信用 | AntMember | `consume` | 否 |
| 2 | `GoldenBeanTreasure` | 金豆夺宝 | AntOrchard, AntSesameCredit | `consume` | 否 |
| 3 | `AntStall` | 蚂蚁新村 | AntForest | `tail` | **是** |
| 3 | `GreenFinance` | 绿色经营 | — | `tail` | **是** |
| 3 | `MyBankWelfare` | 网商福利金 | — | `tail` | **是** |
| 4 | `AntCooperate` | 合种 | AntForest | `forest-tail` | 否 |
| 4 | `EcoProtection` | 古树保护 | AntForest | `forest-tail` | 否 |
| 4 | `Reserve` | 保护地 | AntForest | `forest-tail` | 否 |
| 5 | `ManualTaskModel` | 手动任务 | — | `manual` | 否 |
| 5 | `AnswerAI` | AI 答题 | — | `manual` | 否 |

> 波次 4 的合种/古树/保护地**必须**在所有森林能量消费者之后执行，否则会抢先把能量花掉。
> 该顺序由 `dashboard/verify-batch-order.py` 对照旧 12 段批次自动校验。

## 二、小项清单

### 小项类型（`ItemKind`）

| 类型 | 含义 | 参与统计 | 参与屏蔽 |
| --- | --- | --- | --- |
| `SWITCH` | 布尔开关型功能 | 是 | 是 |
| `BUSINESS` | **非布尔但承载真实业务**：好友列表、兑换列表、策略枚举等，各自对应独立的查询/使用 RPC | 是 | 是 |
| `PARAM` | 纯参数：次数、阈值、时间窗、并发数等 | 否 | 否 |
| `GROUP` | 大项总开关 | 是 | 是 |

`BUSINESS` 的判定依据是**实际日志里的动作量**，不是字段类型。例如森林的「双击卡（141 次）」
「保护罩（603 次）」「浇水好友列表（220 次）」虽然是参数/列表字段，但每个都有独立 RPC，
必须参与统计，否则面板上看不到这些业务。真机验证后森林由 34 项提升到 54 项。

> 列表/策略型 `BUSINESS` 可以声明 `requiresEnabled` 依附父开关（如庄园的
> `getFeedlList` 依附 `getFeed`、`notifyFriendList` 依附 `notifyFriend`）。
> 父开关关闭时该小项不登记、不参与每日计划，面板显示「未启用」，
> 不会出现「父功能没开、列表小项却已完成」的假完成。

> 实现约束：`ItemPolicies.items` 用**两阶段构造**——先登记开关与参数，最后统一应用
> `business()`。这样同一字段同时被 `params()` 和 `business()` 登记时，
> 一定是 BUSINESS 生效。

### 1. 基础 `BaseModel`（配置容器）

配置 v3 起，BaseModel 按「常用 / 高级 / 已移除」三层展示：

**常用（简单模式，8 个 + 总开关）**

| 小项 | 名称 | 类型 | 默认 |
| --- | --- | --- | --- |
| `enable` | 启用模块 | G | 开 |
| `checkInterval` | 执行间隔(分钟) | P | 50 |
| `execAtTimeList` | 定时执行 | P | -1 |
| `energyTime` | 只收能量时间 | P | -1 |
| `modelSleepTime` | 模块休眠时间 | P | -1 |
| `riskMode` | 风险模式 | C | 均衡 |
| `dailyDeadline` | 日结时间（次日结算上一天） | T | 00:10 |
| `bootLaunchTargetApp` | 开机自动拉起 | B | 开 |
| `errNotify` | 异常通知 | B | 关 |

**高级（默认折叠）**

| 小项 | 名称 | 类型 | 默认 |
| --- | --- | --- | --- |
| `stayAwake` | 保持唤醒 | B | 开 |
| `taskTimeout` | 连续无活动超时(分钟) | P | 10 |
| `taskMaxConcurrency` | 任务并发数（riskMode 的手动覆盖） | P | 1 |
| （无手动排序） | 执行顺序由 DailyPlan 决定 | — | — |
| `allowPersistentForegroundLaunch` | 允许前台拉起 | B | 关 |
| `defaultCityCode` | 默认城市代码 | P | — |

**已移除 / 合并（旧配置仅迁移一次）**

`manualTriggerAutoSchedule`、`offlineCooldown`、`riskItemSuspendEnabled`、`taskExecutionRounds`、`taskOrderMode`、`taskOrderPriority`、`timedTaskModel`、`timeoutRestart`、`waitWhenException`、`exceptionPauseThreshold`、`setMaxErrorCount`、`onceDailyActionShortCircuit`、`showToast`、`toastPerfix`、`languageSimplifiedChinese`、`enableOnGoing`、`batteryPerm`。

这些字段由 `riskMode`、`dailyDeadline` 和开发者分区统一承接；删除前的旧值由 `ConfigFieldPolicy.REMOVED_BASE_FIELDS` 提供迁移默认值。

**v3 preferences（无独立分组）**

`wakenAtTimeList`、`bootLaunchTargetApp`、`errNotify` 在 v3 里没有独立的 `schedule/advanced/developer` 位置，统一放在 `preferences` 段，避免保存 v3 时丢值。

**开发者分区（`developer`）**

`debugMode`、`recordLog`、`runtimeLog`、`logTotalSizeCapMb`、`sendHookData`、`sendHookDataUrl`、`customRpcScheduleEnable`、`externalConfigWatchEnabled`。运行时仍写回 `modelFieldsMap`，但配置只从该分区维护，不出现在常用区。

> 已移除 `riskSuspendedItems`：屏蔽清单是运行时状态，见第三节。

### 2. 蚂蚁森林 `AntForest`

| 小项 | 名称 | 类型 | 档位 |
| --- | --- | --- | --- |
| `collectEnergy` | 收集能量 | B | 每日一次性 |
| `batchRobEnergy` | 一键收取 | B | 每日一次性 |
| `takeLookEnergy` | 找能量 | B | 常规 |
| `pkEnergy` | 能量PK榜 | B | 常规 |
| `energyPvpChallenge` | 能量挑战赛 | B | 常规 |
| `energyPvpSwitchDefender` | 能量挑战赛：落后时使用换对手卡 | B | 常规 |
| `energyPvpSwitchDefenderTime` | 能量挑战赛：换对手卡最早使用时间 | P | — |
| `energyPvpQuiz` | 能量挑战赛竞猜 | B | 常规 |
| `whackMoleMode` | 6秒拼手速 | P | — |
| `whackMoleTime` | 拼手速执行时间 | P | — |
| `energyRain` | 能量雨 | B | 常规（时间窗） |
| `energyRainTime` | 能量雨执行时间 | P | — |
| `CollectSelfEnergyType` | 自家能量策略 | P | — |
| `CollectSelfEnergyThreshold` | 自家能量阈值 | P | — |
| `robExpandCardLimt` | N倍卡领取阈值 | P | — |
| `CollectBombEnergyLimit` | 炸弹卡收取阈值 | P | — |
| `dontCollectList` | 不收好友列表 | P | — |
| `giveEnergyRainList` | 能量雨赠送好友 | P | — |
| `energyRainChance` | 能量雨机会道具 | B | 常规 |
| `collectWateringBubble` | 浇水金球 | B | 常规 |
| `doubleCard` | 双击卡消耗类型 | P | — |
| `doubleCountLimit` | 双击卡使用次数 | P | — |
| `doubleCardTime` | 双击卡使用时间 | P | — |
| `bubbleBoostCard` | 时光加速器 | P | — |
| `bubbleBoostTime` | 加速器时间 | P | — |
| `shieldCard` | 能量保护罩 | P | — |
| `shieldCardConstant` | 保护罩自动兑换 | B | 常规 |
| `shieldRenewThresholdHours` | 保护罩续用阈值 | P | — |
| `robExpandCard` | 收好友N倍卡 | P | — |
| `robExpandCardGoal` | N倍卡使用目标 | P | — |
| `robExpandCardDowngrade` | N倍卡降倍限制 | P | — |
| `robExpandCardTime` | N倍卡时间 | P | — |
| `stealthCard` | 隐身卡 | P | — |
| `stealthCardConstant` | 隐身卡自动兑换 | B | 常规 |
| `wateringEnabled` | 浇水 | B | 次数型 |
| `waterFriendEnergyFirst` | 浇水先于收能量 | B | 常规 |
| `waterFriendList` | 浇水好友与次数 | P | — |
| `waterFriendCount` | 单次浇水克数 | P | — |
| `vitalityExchange` | 活力值兑换 | B | 次数型 |
| `continuousCarbonOffset` | 连续减碳证书 | B | 每日一次性 |
| `receiveForestTaskAward` | 森林任务 | B | 常规 |
| `forestChouChouLe` | 森林寻宝 | B | 次数型 |
| `forestCharityWater` | 公益林浇水 | B | 次数型 |
| `forestDailyDress` | 每日换装 | B | 每日一次性 |
| `forestRead` | 无纸阅读 | B | 每日一次性 |
| `collectGiftBox` | 种树礼盒 | B | 每日一次性 |
| `medicalHealth` | 健康医疗 | B | 常规 |
| `forestMarket` | 森林集市 | B | 每日一次性 |
| `greenRent` | 绿色租赁 | B | 常规 |
| `ecoLife` | 绿色行动 | B | 每日一次性 |
| `ecoLifeOpen` | 绿色行动自动开通 | B | 每日一次性 |
| `balanceNetworkDelay` | 平衡网络延迟 | B | 常规 |
| `showBagList` | 显示背包内容 | B | 常规 |
| `friendProcessConcurrency` | 好友处理并发数 | P | 默认 1 |
| `tryCount` | 尝试收取次数 | P | 默认 1 |
| `retryInterval` | 重试间隔(ms) | P | 默认 1500 |

### 3. 保护地巡护 `AntForestPatrol`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `monopolyPatrol` | 新版巡护 | B |
| `monopolyTasks` | 新版巡护自动任务 | B |
| `legacyPatrol` | 旧版巡护 | B |
| `combineAnimalPiece` | 合成动物碎片 | B |
| `collectAnimalEnergy` | 动物伙伴领取能量 | B |
| `dispatchAnimal` | 动物伙伴自动派遣 | B |
| `dispatchPriority` | 派遣优先级 | P |
| `dispatchStrategy` | 派遣策略 | P |
| `exchangeCertificate` | 自动兑换保护证书 | B |
| `earlyExchangeCertificate` | 提前兑换保护证书 | B |
| `certificateEnergyReserve` | 兑换后保留能量 | P |
| `autoSwitchMap` | 满星后切换地图 | B |

### 4. 农场 `AntOrchard`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `plantMode` | 种植模式 | P |
| `orchardAutoPlant` | 自动播种 | B |
| `orchardGrownRecords` | 查询种成记录 | B |
| `executeInterval` | 操作间隔(ms) | P |
| `receiveSevenDayGift` | 七日礼包 | B |
| `receiveOrchardTaskAward` | 农场任务领奖 | B |
| `orchardChouChouLe` | 抽抽乐 | B |
| `orchardSpreadManureCount` | 每日施肥次数 | P |
| `orchardSpreadManureCountYeb` | 摇钱树施肥次数 | P |
| `assistFriendList` | 助力好友列表 | B |

### 5. 蚂蚁庄园 `AntFarm`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `feedAnimal` | 喂小鸡 | B |
| `harvestProduce` | 收获爱心鸡蛋 | B |
| `doFarmTask` | 饲料任务 | B |
| `kitchen` | 小鸡厨房 | B |
| `aiKitchen` | 小鸡大厨 | B |
| `aiKitchenShareFriendList` | 小鸡大厨赠送好友与次数 | B |
| `recordFarmGame` | 小游戏改分 | B |
| `enableChouchoule` | 装扮抽抽乐 | B |
| `enableDdrawGameCenterAward` | 小鸡乐园开宝箱 | B |
| `diaryTietze` | 小鸡日记贴贴 | B |
| `listOrnaments` | 每日换装 | B |
| `useFullRewardTool` | 道具满时自动领奖 | B |
| `useBigEaterTool` | 加饭卡 | B |
| `useAccelerateTool` | 加速卡 | B |
| `useSpecialFood` | 特殊食品 | B |
| `useNewEggCard` | 新蛋卡 | B |
| `useFenceTool` | 篱笆卡 | B |
| `useDollTool` | 数字公仔补签卡 | B |
| `hireAnimal` | 雇佣小鸡 | B |
| `sendBackAnimal` | 遣返 | B |
| `rewardFriend` | 打赏好友 | B |
| `getFeed` | 一起拿饲料 | B |
| `getFeedlList` | 一起拿饲料好友列表 | B |
| `acceptGift` | 好友麦子收取 | B |
| `visitAnimal` | 到访小鸡送礼 | B |
| `visitFriendList` | 到访小鸡送礼好友与次数 | B |
| `notifyFriend` | 通知赶鸡 | B |
| `notifyFriendList` | 通知赶鸡好友列表 | B |
| `family` | 家庭 | B |
| `familyShareList` | 家庭好友分享名单 | B |
| `donation` | 每日捐蛋 | B |
| `loveChickenGathering` | 爱心鸡结号 | B |
| `loveChickenAnytimeCheck` | 稳定模式评估 | B |
| `loveChickenTrySpecialFood` | 蛋不足用特殊食品 | B |
| `autoExchange` | 装扮最优兑换 | B |
| `autoExchangeList` | 装扮抽抽乐自定义兑换列表 | B |
| `paradiseCoinExchangeBenefit` | 小鸡乐园兑换权益 | B |
| `paradiseCoinExchangeBenefitList` | 小鸡乐园权益列表 | B |
| `queryOrnamentMall` | 装扮商城 | B |
| `autoExchangeOrnamentLevel` | 装扮商城自动兑换等级 | B |

### 6. 运动 `AntSports`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `walk` | 行走路线 | B |
| `walkCustomPath` | 自定义路线 | B |
| `walkThemeLoop` | 主题循环 | B |
| `walkRouteLoop` | 路线循环 | B |
| `walkReviveSteps` | 复活步数 | B |
| `walkReviveTask` | 复活任务 | B |
| `sportsTasks` | 运动任务 | B |
| `sportsEnergyBubble` | 运动球 | B |
| `sportsEnergyExchange` | 能量兑换 | B |
| `receiveCoinAsset` | 能量气球 | B |
| `threeHoursDonate` | 健康能量捐赠 | B |
| `threeHoursVote` | 今日热议投票 | B |
| `threeHoursWish` | 心愿助力 | B |
| `threeHoursSteps` | 人人3小时捐步 | B |
| `neverlandTask` | 健康岛任务 | B |
| `neverlandGrid` | 自动走路建造 | B |
| `neverlandAutoReward` | 自动领奖 | B |
| `neverlandPreferMedal` | 优先奖牌 | B |
| `battleForFriends` | 抢好友 | B |
| `battleAutoUnlockRoom` | 自动解锁场地 | B |
| `trainFriend` | 训练好友 | B |
| `tiyubiz` | 文体中心 | B |
| `syncStepCount` | 自定义步数 | P |
| `earliestSyncStepTime` | 最早同步时间 | P |
| `minExchangeCount` | 旧版捐步最小步数 | P |

### 7. 会员 `AntMember`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `memberSign` | 会员积分签到 | B |
| `memberTask` | 会员积分任务 | B |
| `memberSignPageTask` | 签到页任务 | B |
| `memberSignInAdTask` | 签到广告任务 | B |
| `yebExpGold` | 余额宝体验金 | B |
| `memberPointExchangeBenefit` | 兑换权益 | B |
| `collectInsuredGold` | 蚂蚁保保障金 | B |
| `enableGoldTicket` | 黄金票签到与收取 | B |
| `enableGoldTicketConsume` | 黄金票提取/兑换 | B |
| `enableGameCenter` | 游戏中心签到 | B |
| `expressWelfare` | 我的快递福利任务 | B |
| `merchantSign` | 商家服务签到 | B |
| `merchantKmdk` | 商家开门打卡 | B |
| `merchantMoreTask` | 商家积分任务 | B |
| `beanSignIn` | 安心豆签到 | B |
| `beanExchangeRight` | 安心豆兑换权益 | B |
| `beanDrawPrize` | 安心豆抽奖 | B |
| `CollectStickers` | 账单贴纸 | B |
| `billBlockWorld` | 账单拼贴世界 | B |

> 会员小项的“完成”以服务端/流程确认的当日标记为准：会员任务列表随时可能出现新任务，按轮刷新且不再写全天
> 完成标记；签到页任务、签到广告任务同样按轮处理，且都依附“会员积分 | 任务”父开关；余额宝体验金需签到、券处理（无待用券也算
> 处理完成）、兑换检查与任务流全部完成；黄金票需签到、首页任务与福利任务全部完成；开门打卡需报名与
> 上午签到均完成；会员积分/安心豆兑换需本轮列表扫描与已勾选处理完成；游戏中心需基础签到/任务/乐豆/
> 赚现金与外部游戏任务均完成；商家积分任务需任务中心与活动中心均完成。`账单贴纸 | 权益目录`
> (`billCoinExchangeList`) 只是设置页目录，按参数处理，不作为小项统计。

### 8. 芝麻信用 `AntSesameCredit`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `sesameTask` | 信用任务 | B |
| `sesameSplitActivity` | 瓜分活动报名 | B |
| `sesameAchievements` | 成就馆领取 | B |
| `collectSesame` | 芝麻粒领取 | B |
| `collectSesameWithOneClick` | 芝麻粒一键收取 | B |
| `sesameGrainExchange` | 芝麻粒兑换道具 | B |
| `sesameGrainExchangeList` | 兑换列表 | B |
| `sesameAlchemy` | 芝麻炼金 | B |
| `sesameAlchemyConsume` | 炼金消耗芝麻粒 | B |
| `enableZhimaTree` | 芝麻树 | B |

> 芝麻信用小项的“完成”以服务端/流程确认的当日标记为准：信用任务需涨分任务全部处理且成长锦囊接取确认
> （`FLAG_SESAME_TASK_DONE`）；瓜分活动按本轮报名确认标记（`splitSigned::<轮次>`）；成就馆需所有页签查询完成且
> 领取队列回查无待处理；芝麻粒领取/一键收取共用领取完成标记，一键收取依附“芝麻粒 | 领取”；芝麻粒兑换需本轮
> 已勾选列表处理完成（单件失败不标记整项完成），兑换列表依附“芝麻粒 | 兑换道具”且列表为空时不参与统计；炼金需
> 签到、时段奖励、任务列表与次日奖励全部确认（`FLAG_SESAME_ALCHEMY_DONE`），消耗芝麻粒依附“芝麻炼金”；芝麻树
> 需任务来源查询完整且无可执行/未知任务。上限/止损类标记（如当日领取上限、动作止损前缀）不作为完成依据。

### 9. 金豆夺宝 `GoldenBeanTreasure`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `executeInterval` | 操作间隔(ms) | P |
| `goldenBeanTreasure` | 签到/求签/任务/矿工/乐园 | B |
| `goldenBeanManureExchangeDailyReserveAmount` | 肥料换豆额度 | P |
| `goldenBeanManureRemainingAmount` | 换豆后保留肥料 | P |
| `goldenBeanSesameExchangeDailyBeanAmount` | 芝麻粒换豆额度 | P |
| `goldenBeanMallExchange` | 金豆商城兑换 | B |
| `goldenBeanMallExchangeList` | 商城商品与次数 | B |

### 10. 蚂蚁新村 `AntStall`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `stallAutoOpen` | 摆摊 | B |
| `stallOpenType` | 摆摊动作 | P |
| `stallOpenList` | 摆摊好友列表 | P |
| `stallAutoClose` | 收摊 | B |
| `stallSelfOpenTime` | 摆摊时长(分钟) | P |
| `stallAutoTicket` | 贴罚单 | B |
| `stallTicketType` | 罚单动作 | P |
| `stallTicketList` | 罚单好友列表 | P |
| `stallThrowManure` | 丢肥料 | B |
| `stallThrowManureType` | 丢肥料动作 | P |
| `stallThrowManureList` | 丢肥料好友列表 | P |
| `stallInviteShop` | 邀请摆摊 | B |
| `stallInviteShopType` | 邀请动作 | P |
| `stallInviteShopList` | 邀请好友列表 | P |
| `stallAllowOpenReject` | 请走小摊 | B |
| `stallAllowOpenTime` | 允许摆摊时长(分钟) | P |
| `stallWhiteList` | 请走白名单 | P |
| `stallBlackList` | 请走黑名单 | P |
| `stallAutoTask` | 新村任务 | B |
| `stallReceiveAward` | 新村任务领奖 | B |
| `stallDonate` | 公益捐赠 | B |
| `roadmap` | 新村进度下一村 | B |
| `stallInviteRegister` | 邀请好友开通 | B |
| `stallInviteRegisterList` | 邀请好友列表 | P |
| `stallAssistFriend` | 好友助力 | B |
| `assistFriendList` | 助力好友列表 | P |

### 11. 神奇海洋 `AntOcean`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `dailyOceanTask` | 海洋任务 | B |
| `cleanOcean` | 清理 | B |
| `cleanOceanType` | 清理动作 | P |
| `cleanOceanList` | 清理好友列表 | P |
| `cleanOceanFriend` | 帮助好友 | B |
| `exchangeProp` | 万能拼图制作 | B |
| `usePropByType` | 万能拼图使用 | B |
| `userprotectType` | 生态保护范围 | P |
| `protectOceanList` | 生态保护列表 | P |
| `PDL_task` | 潘多拉任务 | B |
| `aiFishEnable` | 海洋摸鱼 | B |
| `aiFishAutoTask` | 摸鱼自动做任务 | B |
| `aiFishExchangeCertificate` | 摸鱼兑换科学证书 | B |

### 12. 神奇物种 `AntDodo`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `collectToFriend` | 帮抽卡 | B |
| `collectToFriendType` | 帮抽卡动作 | P |
| `collectToFriendList` | 帮抽卡好友列表 | P |
| `sendFriendCard` | 赠送卡片好友列表 | P |
| `useProp` | 道具使用全部 | B |
| `usePropCollectTimes7Days` | 抽卡道具 | B |
| `usePropCollectHistoryAnimal7Days` | 抽历史卡道具 | B |
| `usePropCollectToFriendTimes7Days` | 抽好友卡道具 | B |
| `scratchCard` | 自动刮卡 | B |
| `autoGenerateBook` | 图鉴勋章自动合成 | B |

### 13. 青春特权 `YouthPrivilege`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `youthPrivilegeCheckIn` | 签到青春豆 | B |
| `youthPrivilegeForestProps` | 森林道具 | B |
| `youthPrivilegeTasks` | 青春任务 | B |
| `youthPrivilegeMultiDraws` | 青春豆十连抽 | B |

### 14. 合种 `AntCooperate`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `cooperateWater` | 合种浇水 | B |
| `cooperateWaterList` | 合种浇水列表 | B |
| `cooperateWaterTotalLimitList` | 累计浇水上限 | B |
| `cooperateSendCooperateBeckon` | 召唤队友浇水 | B |
| `loveCooperateWater` | 真爱合种浇水 | B |
| `loveCooperateWaterNum` | 真爱每日浇水总量 | P |
| `teamCooperateWaterNum` | 组队每日浇水总量 | B |
| `teamCooperateWaterTotalLimit` | 组队累计上限 | P |

### 15. 绿色经营 `GreenFinance`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `greenFinanceLsxd` | 绿色行动打卡 | B |
| `greenFinanceLscg` | 绿色采购打卡 | B |
| `greenFinanceLsbg` | 绿色办公打卡 | B |
| `greenFinanceWdxd` | 绿色销售打卡 | B |
| `greenFinanceLswl` | 绿色物流打卡 | B |
| `greenFinancePointFriend` | 好友金币收取 | B |
| `greenFinanceDonation` | 捐助快过期金币 | B |

### 16. 网商福利金 `MyBankWelfare`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `myBankWelfareTask` | 福利金任务 | B |
| `myBankWelfareSign` | 福利金签到 | B |
| `myBankWelfareExchange` | 兑换权益 | B |
| `myBankWelfareExchangeList` | 兑换列表 | B |

> `myBankWelfareExchangeList` 依附父开关 `myBankWelfareExchange`，且勾选列表为空时不参与统计。

### 17. 古树保护 `EcoProtection`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `ancientTreeOnlyWeek` | 仅周一三五 | B |
| `ancientTreeCityCodeList` | 城市区划 | B |
| `marathonEnergyLimit` | 马拉松能量上限(g) | B |

### 18. 保护地 `Reserve`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `reserveList` | 每日申请次数 | B |
| `certificateTargets` | 证书持有目标 | B |
| `reserveEnergy` | 保留能量(g) | P |

### 19. 手动任务 `ManualTaskModel`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `forestWhackMole` | 6秒拼手速 | B |
| `forestEnergyRain` | 能量雨 | B |
| `exchangeEnergyRainCard` | 能量雨机会道具 | B |
| `farmSendBackAnimal` | 遣返小鸡 | B |
| `farmGameLogic` | 游戏改分 | B |
| `farmChouChouLe` | 装扮抽抽乐 | B |

> `exchangeEnergyRainCard` 依附 `forestEnergyRain`。手动调度入口在「更多 → 手动任务」：
> 页面直接按 `CustomTask` 发送广播，覆盖上述 6 项、庄园特殊美食/庄园道具 2 项以及 17 个任务模块整体触发；
> 模块触发走 `startManualTask` 复用模块生命周期与互斥，模型式无 `task` 广播也会等待 `ManualTaskModel` 真正执行完毕，
> 并按实际成功/失败回写对应小项结果，失败项不会被误标完成。
> 执行结果按子任务逐个记录到 `manual.*` 指标（今日执行/成功/失败与各子任务次数，当日清零）。

### 20. AI 答题 `AnswerAI`

| 小项 | 名称 | 类型 |
| --- | --- | --- |
| `aiApiKey` | AI服务 API Key | P |
| `aiBaseUrl` | AI服务 BaseUrl | P |
| `aiModel` | 模型名称 | P |
| `aiMaxTokens` | 输出 Token 上限 | P |
| `aiProvider` | 服务商 | P |
| `aiApiFormat` | API 格式 | P |

> 支持 OpenAI Responses / Chat Completions、Gemini 原生 / OpenAI 兼容、Claude 原生 / OpenAI 兼容。
> 答题顺序为：已验证正确缓存 → AI 请求 → 兜底选项；命中缓存或 AI 成功/兜底/异常均记入 `ai.*` 指标（当日清零）。
> 正确缓存按 `日志通道|题目` 存放在 `DataStore`，更新与移除走事务；`ai.enabled` 与 `ai.cacheEntries` 由状态导出实时派生。

## 三、状态字段（`lxself-state.json`）

### 3.0 文件路径（与老版本隔离）

| 用途 | 老版本（保留、不删） | 本分支（唯一写入） |
| --- | --- | --- |
| 内部配置 | `config/<账号>/config_v2.json` | `config/<账号>/lxself-config.json` |
| 内部状态 | `config/<账号>/status.json` | `config/<账号>/lxself-state.json` |
| 每日计划 | — | `config/<账号>/lxself-plan.json`（schemaVersion=1） |
| 业务指标 | `config/runtime-metrics.json` | `config/<账号>/lxself-metrics.json` |
| 外部配置镜像 | `Download/sesame-AG/status/config-<账号>.json` | `Download/sesame-AG/status/lxself-config-<账号>.json` |
| 状态导出 | `Download/sesame-AG/status/status-<账号>.json` | `Download/sesame-AG/status/lxself-status-<账号>.json` |

首次升级时：如果只有老配置文件，会自动复制一份到 `lxself-config.json`，**老文件保留不动**，可以随时回退旧版本。
外部配置与状态导出也都做了「读新名、缺失回退老名」，旧文件会在下次写入后自动清理。

状态文件顶层 `schemaVersion` 当前为 **3**；旧文件缺失新字段时使用默认值，下次写入自动升级。

每个小项记录：

| 字段 | 含义 |
| --- | --- |
| `enabled` | 该小项当前是否启用（`SWITCH` 看开关值，`BUSINESS` 还要求父开关与列表/阈值满足）；面板据此显示「未启用」并排除出“未执行”统计 |
| `state` | 完成 / 未完成 / 未到期 / 暂停 / 屏蔽 / 失败 / 跳过 |
| `blockedUntilMs` | 风控屏蔽到期时间 |
| `blockReason` | 屏蔽原因（服务端码或 `frequency`） |
| `blockDays` | 服务端声明天数（0 = 走退避） |
| `blockedSource` | 触发来源（RPC / 调用栈） |
| `pausedUntilMs` / `pauseReason` | 暂停窗口（频控、预算耗尽） |
| `sessionEpoch` | 产生该状态时的账号会话档位；换会话后旧 PENDING/FAILED 会重置 |
| `nextEligibleAtMs` | 下一次允许尝试的时间（0 = 无额外等待） |
| `completionKind` | `MUST_DONE` / `SHOULD_DO` / `BEST_EFFORT` / `WINDOWED` |
| `checkpoint` | 多步骤流程断点（JSON 字符串，由业务层解释） |
| `runCount` / `failCount` / `riskCount` | lifetime 累计计数（仅历史诊断，面板主指标已改为“近期/近3天”） |
| `failCountYesterday` / `failCountDayBefore` | 昨天 / 前天的失败次数，跨天时从 `today.failCount` 依次迁移；面板“近3天失败” = 今日 + 昨天 + 前天 |
| `lateRunCounts` / `lateRiskCounts` | 当日 12:00-24:00 的每小时执行/风控次数（下标 = hour-12） |
| `previousLateRunCounts` / `previousLateRiskCounts` | 前一天 12:00-24:00 的每小时执行/风控次数；“近期”从这里按时间加权 |
| `lastRunAtMs` / `lastDoneAtMs` | 最后执行 / 完成时间 |
| `lastDurationMs` | 最后耗时 |
| `intervalMs` | 当前间隔基线（0 = 由波次决定） |
| `dependsOn` | 依赖项 |
| `today` | `dayKey` + 当日 `attemptCount/runCount/failCount/riskCount`（跨天清零） |
| `errors` | 最近 **3** 条异常 / 风控记录 |

## 四、风控等级与处理

码表已统一到 `core/guard/ErrorPolicy.kt`：`RiskSignal` / `RpcOfflineRisk` / `ResChecker` / `AriverRpcBridge` 只消费判定结果，不再各自维护码集合。

| 等级 | 识别示例 | 处理 | 时长 | 改配置 |
| --- | --- | --- | --- | --- |
| `PUNISH` | `USER_HAS_BEEN_PUNISHED`、暂时无法使用 | 屏蔽命中**小项** | 解析“N 天/小时/分钟后” | 否 |
| `VERIFY` | `1009`、滑块/验证码 | 屏蔽命中**小项**并提醒 | 5→10→20→40→60 分钟 | 否 |
| `HARD_BLOCK` | 访问受限/被拒绝 | 屏蔽命中**小项** | 5→10→20→40→60 分钟 | 否 |
| `RATE_LIMIT` | 手速太快、`USER_FREQUENTLY_LOCK`、`OP_REPEAT_CHECK` | 仅小项暂停 | 2→10→30 分钟 | 否 |
| `TRANSIENT` | `3000`、`SYSTEM_BUSY`、网络错误 | 短退避重试 | 1 秒起，按 RPC 退避 | 否 |
| `DAILY_LIMIT` / `TERMINAL_DONE` | 上限/资格不足/已领取/已完成 | 小项当日完成 | 到次日 | 否 |
| `SESSION_LOST` | `2000 + 登录超时`、`I07 + 源错误` | 单大项退避 + 重登；5 分钟内多个大项命中才全局离线 | 5→60 分钟 / 离线冷却 | 否 |
| `LOCAL_IO` / `OFFLINE_ECHO` / `DAILY_CIRCUIT_STOP` | 本地网络包装、离线回声、每日熔断 | 不构成新会话证据 | — | 否 |

无“N 天后”文案的惩罚按退避阶梯：5→10→20→40→60 分钟；时长夹在 1 分钟 ~ 30 天。`1009` 不再作为任务层 `RETRYABLE_RPC`，统一走 `VERIFY`。

退避阶梯读取的是 **近期风控**，不是 lifetime `riskCount`：今日风控次数 + 前一天最后 `(12 - 当前小时)` 小时的加权次数。00:00 含前一天 12:00-24:00（12 小时），05:30 含前一天 17:30-24:00（6.5 小时，按小时桶加权后四舍五入），12:00 后前一天部分归零。lifetime `riskCount` 只用于历史展示。

### 全局 RPC 限速与方法熔断

- 全局同一时刻只发一个 RPC，默认请求间隔 200ms；各业务自己的 `intervalLimit` 继续生效。
- 同一方法连续 3 次瞬时/风控失败后熔断 5→10→20→30 分钟；成功一次清零。
- 熔断期间该 RPC 返回本地兜底响应（`I07 + RPC 熔断中，请稍后再试`），不进入风控证据、不触发重登。

## 五、实测结论（测试机 / Android 16 / 支付宝 12.12.60.8100）

真机跑通后确认的行为与踩过的坑，供后续部署参考：

| 项目 | 实测结果 |
| --- | --- |
| 版本 | `0.4.0`（`gradle.properties` 的 `appVersion`；debug 包版本名为 `0.4.0-debug`） |
| 配置迁移 | 首次启动从 `config_v2.json` 复制出 `lxself-config.json`，老文件保留可回退 |
| 大项统计 | 16 个大项、208 条小项记录全部落盘，跨轮 `runCount` 正确累加 |
| 业务型小项 | 引入 `BUSINESS` 后森林由 34 项提升到 54 项、运动由 24 提升到 30，双击卡/保护罩/浇水列表等全部可见 |
| 状态导出 | `schemaVersion=2`，19 个大项、202 个开关小项、192 个有执行记录 |
| 多设备面板 | 固定 6 台设备目录（与老版本一致）：只选一次同步根目录，面板自动读 `<设备>/sesame-AG/status/lxself-status-*.json`，全部设备同屏展示；未扫到的设备显示为「未找到」。详见 `dashboard/README.md` |
| 业务指标 | 森林能量 370765g、今日获得 2951g、会员积分 4731、芝麻粒 143927、肥料 540、网商福利金 12110 |
| 单审批量限制 | 真实注入 `USER_HAS_BEEN_PUNISHED` 后：仅屏蔽 `AntCooperate/cooperateWater` 5 天，面板顶部出现红色告警条 + 整模块建议，配置零改动 |
| 大项级屏蔽 | 注入 `AntOrchard/*` 后，该大项整轮不执行，其余 16 个模块照常 |
| 限速 | 改为“等够了再发”，连续两轮全部模块「成功 1 / 失败 0」 |
| 协议门禁 | debug 包的 `VERSION_NAME` 带 `-debug` 后缀（如 `0.4.0-debug`），配置里 `legalAcceptedAppVersion` 必须与之一致，否则任务完全不执行 |

### 排查提示

如果任务“装好了但完全不动”，按顺序检查：

1. LSPosed 日志 `instance_accepted: process_role=main` —— 模块是否注入成功
2. `Download/sesame-AG/status/lxself-status-*.json` 的 `account.legalAccepted` 与 `workflowAllowed` —— 协议是否已确认
3. `config/<账号>/lxself-state.json` 的 `items` 是否为空 —— 是否真的跑过一轮
4. `execAtTimeList` / `wakenAtTimeList` / `checkInterval` —— 当前是否在调度窗口内

### 面板上「很多任务未完成」怎么读

同一份状态文件里可能同时出现三种看起来像失败的状态，含义完全不同：

| 展示 | 数据来源 | 含义 |
| --- | --- | --- |
| `未执行`（灰虚线） | PENDING + 无任何执行计数 | 本轮还没轮到它，后面的波次未开始，**不是失败** |
| `本轮排队中` | 本轮 `lastRun.tasks` 里没有它 | 同上，按轮次视角的另一种呈现 |
| `未完成` | PENDING + 有执行计数 | 真的跑了但没给出结论（中断/异常） |
| `本轮失败` | `lastRun.tasks[].outcome = FAILED` | 本轮确实失败；累计徽章可能仍是「完成」，两者不冲突 |

按 `wave` 串行执行（并发默认 1），一轮 19 个大项要跑很久；抓取快照时通常只跑完前几波。
先看面板顶部「本轮执行进度」（开始时间 / 耗时 / 成功失败数 / 正在执行的任务），
再展开「record.log 最近 100 行」定位具体原因。

#### 整轮取消不再算成小项失败

`ItemRecorder.begin()` 在大项启动前就为该大项下所有已启用小项登记了一次执行，
因此「整轮被取消」如果按失败结算，一次 `2000/登录超时` 会被放大成上百个小项「失败」，
连当日已经完成的项也会被改回去。真机 12-09 的表现：

| 设备 | 失败小项 | 其中同一毫秒被批量写入 | 今日已完成却被改成失败 |
| --- | --- | --- | --- |
| 测试机 A | 143 | 51 项都在 `07:27:26` | 2 |
| 测试机 B | 109 | 53 项都在 `07:27:04` | 53 |
| 测试机 C | 80 | 52 项都在 `07:27:07` | 66 |

现在的口径：

- 取消（会话失效、离线、停滞超时）走 `ItemRecorder.abort()` → `ItemStateStore.onRunAborted()`，
  只撤销本轮登记，**不写失败**；本轮已给出结论（完成/失败/屏蔽/暂停）的项原样保留；
- 每日一次性小项今日已完成就不再登记、也不再被后续轮次结算，避免「做完又被判失败」；
- `ItemRecorder.end()` 只在真正跑完时结算成功/失败。

所以排查时若看到大量「失败」且 `lastRunAtMs` 高度集中在同一毫秒，先看那段时间的
`record.log` 是不是一次 `2000/登录超时` 或 `enterOffline`，而不是逐个功能去找业务 bug。

#### 大项失败不再连坐小项

`ItemRecorder.settle()` 现在只把**业务层显式回写 FAILED** 的小项记为失败；
大项整体失败但某个小项没有自己的结论时，该小项保持「未完成/未执行」，
不会被一次共用查询异常批量刷红。大项本身的失败仍会在小项表的标题行显示「失败」，
并可对照 `record.log` 定位。这样面板上的红色只代表“这个小项确实失败了”，
而不是“同一模块里别的地方出过错”。

#### `2000/登录超时` 不是账号退出

日志里的 `登录超时，请重新登录。`（`2000`）**不代表账号掉线**，用户打开支付宝既看不到登录页、
也不需要重新登录。它表示**宿主进程里的会话已经失效**：进程内所有 RPC 都被拒，只有重建进程
才会重新握手拿回登录态。

真机 12-09 正是这样空转了一整天：重载配置后第一轮 2 秒内就撞 `2000` 被取消，
而校验逻辑看到「本地已退出离线」就判定恢复成功，于是 `冷却 → 重载 → 再撞` 循环往复。
用户手动结束支付宝再打开，登录取态立刻正常——这正是重建进程的效果。

现在的判定与恢复：

| 阶段 | 行为 |
| --- | --- |
| 撞 `2000` | `enterOffline(reason=relogin_required)`，按 3→5→10→20→30 分钟阶梯冷却 |
| 冷却期 | 不拉起前台（拉起界面不会恢复登录态），`RE_LOGIN` 广播会被直接跳过 |
| 冷却到期 | 重载配置，并在 15 秒后开始校验 |
| 校验 | 只有**重载后新开始的一轮**跑出成功/失败计数才算恢复；本轮还没开始则继续等待（最多 4 次） |
| 校验失败 | 升级为进程重建（`am force-stop` + 重启），等价于用户手动杀进程；会话失效不受 `timeoutRestart` 开关约束 |
| 长退避 | 档位超过 5 分钟后不再重启进程，避免把同一轮失败反复重放 |

### 状态文件的跨天滚动

`ItemStateStore` 跨天只清当日计数（`today`）；`runCount`/`failCount` 作为 lifetime 历史保留，
`lastRunAtMs`、间隔基线与屏蔽/暂停窗口也保留。**面板上的“近期”不是 lifetime 累计**：
当天 12:00 后的每小时次数记录在 `lateRunCounts`/`lateRiskCounts`，跨天时迁移到
`previousLateRunCounts`/`previousLateRiskCounts`，再按“今日 + 前一天最后 (12 - 当前小时) 小时”
加权求和，12:00 后自然只剩今日。这样跨天不会瞬间归零，也不会无限增长。
**“近3天失败”** 按自然日滚动：跨天时 `failCountYesterday = 昨天的 today.failCount`、
`failCountDayBefore = 昨天的 failCountYesterday`，面板求和今日 + 昨天 + 前天；中间停跑多天则清零重来。
早期实现会连 `items` 一起清空，导致每天第一次写入后所有小项都变回 PENDING，
面板显示成“全部任务未完成”、累计次数归零。

### 已知限制

- `Status` / `RuntimeInfo` / `TaskExecutionStats` 仍写旧文件（`status.json` 等），公开 API 被 20 个模块调用，改动面过大；目前新旧并行，`lxself-state.json` 是新的单一事实来源。
- `sports.todaySteps` 只在支付宝读取步数时才有值，未触及时为 0。
- 局域网设备需单独部署；本分支只在测试机完成验收。
