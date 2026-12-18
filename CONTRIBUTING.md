# CONTRIBUTING

`Sesame-AG` 的维护目标是学习研究、代码整理、调试辅助与公开协作，不是商业化产品支持仓库。

在提交 Issue 或 Pull Request 之前，请先阅读 [README.md](README.md) 和 [LEGAL.md](LEGAL.md)。如果你的诉求与项目定位、法律边界或现有模板明显冲突，相关内容可能会被直接关闭或忽略。

---

## 支持维护范围

为避免滥用，确保模块以学习研究为主的定位，目前仅对以下环境组合提供支持维护：

- `LSPosed（libxposed API 102+；模块框架 min/target API 均为 102）`
- `已 Root`
- `Android 16+`

这意味着：

- 超出上述范围的兼容性问题、环境适配诉求或功能异常，默认按 best effort 看待，不承诺修复、跟进或持续维护。
- 如果问题只在非官方支持环境中出现，请在 Issue 或 PR 描述中明确说明，避免误判优先级和处理预期。

---

## 可编译环境

请优先对齐当前维护环境和 GitHub Actions 中的构建基线，不要自行升级 Gradle、AGP、Kotlin 或 Android SDK 版本。除非你有能力解决编译失败问题。

当前可编译基线：

- CI 环境：`ubuntu-latest`。
- JDK：Oracle JDK `17.0.1` x64
- Android SDK：`platform-tools`、`platforms;android-37`、`build-tools;37.0.0`。
- Gradle： `9.5.1`。
- Android Gradle Plugin：`9.2.1`。
- Kotlin：`2.2.10`。
- 编译配置：`compileSdk = 37`，`targetSdk = 36`，`minSdk = 29`，Java/Kotlin 目标版本均为 17。

Windows 本地 debug 构建命令：

```powershell
.\gradlew.bat --no-daemon --stacktrace :app:assembleDebug
```

如需尽量复现 GitHub Actions 的 release 构建路径，可在 PowerShell 中显式开启 `CI` 环境变量后构建：

```powershell
$env:CI = "true"
.\gradlew.bat --no-daemon --stacktrace :app:assembleRelease
```

### APK 产物命名规范

本分支（`luojixinhao.Sesame-AG.lxSelf`）的产物命名格式与主线 `luojixinhao.Sesame-AG` 完全一致，仅把构建时间标记中的 `lx` 改为 `lxS`：

```
Sesame-AG-<abi>-<buildType>-<版本号>(<构建时间标记>)-<版本名>.apk
```

- `abi`：`armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64` 或 `universal`
- `buildType`：`debug` 或 `release`
- `版本号`：当前 git tag 中的版本码，例如 `4430`
- `构建时间标记`：构建时的中国时区时间 `lxS<yyyyMMddHHmm>`（主线用 `lx`，本分支用 `lxS`），由 Gradle `buildTag` 属性或构建时当前时间生成，与 APK 内部版本展示使用同一个值
- `版本名`：当前 git tag 中的版本名，例如 `0.3.0`

示例：`Sesame-AG-arm64-v8a-debug-4446(lxS202612071948)-0.3.0.apk`

如需固定标记，构建时传入 `-PbuildTag=lxS<yyyyMMddHHmm>`；未传入时由构建脚本按当前时间生成。模块首页版本会展示为 `0.3.0 (4446,lxS202612071948)`。

重命名后的产物统一复制到仓库根目录的 `dist/`（该目录内 `*.apk` 已被 `.gitignore` 排除，不提交）；`app/build/outputs/apk/` 只作为构建中间产物，不作为交付位置。

---

## 本地功能记录与上游同步

本仓库是 `aoguai.Sesame-AG`（源自 `github.com/Sesame-AG/Sesame-AG`）的本地分支。`origin` 指向上游仓库，同步更新时可能覆盖本地新增功能，因此所有本地新增功能必须同时满足以下要求：

- 代码标记：新增/修改的本地逻辑统一用 `[LOCAL FEATURE]` 注释标记，便于同步时检索。
- 文档登记：在下表登记功能名称、行为、涉及文件与入口，未登记的功能不视为本仓库的正式功能。
- 同步检查：从上游合并/拉取更新前后，用 `git grep -n '\[LOCAL FEATURE\]'` 核对下表所有条目，确认代码与文档都仍然存在；发现冲突时优先保留本地功能，再手动对齐上游改动。
- 提交 PR 或合并上游前，必须确认新功能已登记、旧功能未被覆盖。

### lxSelf 重构（框架层）

| 功能 | 说明 | 主要文件 / 入口 |
| --- | --- | --- |
| 大项/小项目录 | 从 `Model.getModelConfigMap()` 自动派生 19 个任务大项与约 150 个小项，`ItemPolicies` 提供波次、依赖、并发组、每日一次性、RPC 归因提示等策略；完整清单见 `docs/ITEMS.md`。 | `core/catalog/ItemKey.kt`、`ItemPolicy.kt`、`ItemPolicies.kt`、`ItemCatalog.kt`、`docs/ITEMS.md` |
| 小项状态与统计 | 每个小项的当前状态、执行次数、失败次数、风控次数、最后执行/完成时间、耗时、间隔、依赖、最近 3 条异常，落盘 `config/<账号>/lxself-state.json`；当日计数跨天清零。 | `core/state/ItemState.kt`、`ItemStateStore.kt`、`core/guard/ItemRecorder.kt`、`task/ModelTask.kt` |
| 配置只读 | 运行期自动化（风控屏蔽、额度耗尽、失败退避、统计）**不再写配置**；`Config.save` 增加调用来源白名单与拒绝名单。风控屏蔽从“关闭配置开关”改为“写状态文件”。 | `data/Config.kt`（`CONFIG_WRITE_ALLOWLIST`/`DENYLIST`）、`util/RiskItemSuspender.kt`、`core/guard/RiskGovernor.kt` |
| 风控分级与惩罚识别 | 新增 `PUNISH`（`USER_HAS_BEEN_PUNISHED`、暂时无法使用等）/`VERIFY`/`HARD_BLOCK`/`FREQUENCY`/`DAILY_LIMIT`/`OFFLINE` 六级；惩罚从文案解析“N 天/小时/分钟后”（夹在 1 分钟~30 天），无天数走 1h→24h 退避；只屏蔽命中的小项，服务端暗示整模块受限时仅给面板建议。 | `core/guard/RiskSignal.kt`、`RiskVerdict.kt`、`RiskGovernor.kt`、`util/RpcOfflineRisk.kt`、`util/ResChecker.kt` |
| RPC 节流 | 全局 1.0–2.2s 随机间隔、同大项额外间隔、每大项每日预算（默认 120，超限只降频不冻结）。**采用「等够了再发」**：必要时阻塞到最小间隔（单次上限 3 秒），不跳过请求——真机验证确认「跳过并返回软失败」会让业务层误判为真实失败、单轮 7 个模块整轮失败。挂载点是全部 RPC 的唯一出口。 | `core/guard/RpcPacer.kt`、`hook/RequestManager.kt` |
| 小项归因 | `ItemContext`（线程上下文 + 协程兜底）→ 调用栈 token → RPC 方法名 → 大项兜底，四级归因。 | `core/guard/ItemContext.kt`、`core/catalog/ItemCatalog.kt`（`matchByStack`） |
| 默认全开 | 新配置首次生成时所有功能小项为开、间隔取最优基线；诊断项保持关闭；已存在的配置不覆盖。 | `core/config/DefaultConfigSeeder.kt`、`data/Config.kt`（`loadAccount`） |
| 业务指标采集 | 按账号落盘 `config/<账号>/lxself-metrics.json`：森林能量/今日获得/能量雨/打地鼠/乐园开箱能量/其他来源、肥料余额与今日获得、家庭亲密度、会员/商家积分及今日新增（日初基线差值）、芝麻粒、芝麻粒今日领取/领取项数/领取任务次数/任务动作/跳过数/芝麻粒兑换/成就领取、芝麻树净化值/等级/最高等级/剩余净化次数/今日净化、芝麻炼金产出/次数/剩余次数/消耗/等级/升级进度/剩余百分比/每日上限/精力/提现次数、金豆、金豆夺宝今日求签金豆/芝麻粒换豆/肥料换豆/商城兑换/任务完成与领奖/乐园抽奖/矿工抓取与补次/浮动金豆、网商福利金/今日签到福利金/任务总数完成待处理、运动今日步数/目标步数/已捐步数/健康岛能量/今日得能量/今日建造/健康岛连续签到/问答绿色能量/公益时/爱能待领取/今日捐赠/3小时捐步/今日收金币/运动任务领奖/今日兑换/抢好友能量/今日训练好友/今日抢好友、绿色经营经营金币/绿叶与今日收金币、神奇海洋今日清理/证书/万能拼图/重复碎片/鱼类进度/摸鱼次数与能量、合种棵数/普通今日浇水/今日召唤/真爱今日与目标/组队今日与累计/目标与上限、生态保护今日古树/古树能量/马拉松证书/马拉松能量、神奇物种今日抽卡/帮抽卡/领奖/刮卡/刮卡能量/道具/勋章/送卡/换卡、新村金币/今日收金币/肥料/今日收肥料/今日丢肥料/今日贴罚单/今日助力/今日任务领奖/今日捐赠等；余额类跨天保留、当日类清零。 | `core/state/MetricStore.kt`、`hook/status/RuntimeMetrics.kt`、`task/antForest/EnergyRainCoroutine.kt`、`task/antForest/WhackMole.kt`、`task/antMember/AntMemberRpcCall.kt`、`task/antSesameCredit/AntSesameCredit.kt`、`task/greenFinance/GreenFinance.kt`、`task/myBankWelfare/MyBankWelfare.kt`、`task/antSports/AntSports.kt`、`task/antOcean/AntOcean.kt`、`task/antCooperate/AntCooperate.kt`、`task/EcoProtection/EcoProtection.kt`、`task/antDodo/AntDodo.kt`、`task/goldenBean/GoldenBeanTreasureSupport.kt`、`task/goldenBean/GoldenBeanWorkflow.kt` |
| 芝麻信用完成态与指标修复 | 信用任务按“涨分任务完成 + 成长锦囊接取确认”写聚合完成标记；瓜分/成就馆/芝麻粒兑换/炼金补上真实完成标记，炼金聚合签到、时段奖励、任务与次日奖励，上限/止损标记不再算完成；小目标 `RESTART` 重新走续期报名并核对新实例；修复任务列表查询不完整状态跨轮粘滞、兑换单件失败提前标完成、炼金时段任务字段缺失中断流程、炼金精力瓶入口任务在普通任务流中误阻塞任务完成、瓜分续期前误写当日完成；子开关（一键收取/炼金消耗/兑换列表）依附父开关且列表非空才启用；面板新增芝麻信用与芝麻树指标行（今日领取芝麻粒/领取项/领取任务/任务动作/跳过任务/芝麻粒兑换/成就领取、芝麻树净化值/等级/最高等级/剩余净化次数/今日净化）。 | `task/antSesameCredit/AntSesameCredit.kt`、`task/antSesameCredit/AntSesameCreditWorkflow.kt`、`data/StatusFlags.kt`、`data/TodayFlagRegistry.kt`、`data/DailyActionCatalog.kt`、`core/catalog/ItemPolicies.kt`、`ui/dto/ModelFieldTodayStateResolver.kt`、`core/state/MetricStore.kt`、`dashboard/sesame-status-dashboard.html`、`dashboard/README.md`、`docs/ITEMS.md` |
| 绿色经营 / 网商银行修复 | 网商签到补充真正执行动作 `signinPlay(operation=signApply)` 并以 `signApplyDone` + `signPrizeSentPoint` 判定完成/记录指标；任务流补齐 `TO_RECEIVE`→receive、终态状态映射，事件类待业务处理任务不再阻塞当日任务收敛，兑换列表列表项依附父开关且非空才启用；绿色经营修复评级奖品判断反转、签到失败显式记录并在不可用终态当日止损、好友金币/捐助按真实结果回写小项，分类打卡明细与签到 sceneId 面板友好化；面板新增经营金币与网商签到/任务指标。 | `task/myBankWelfare/MyBankWelfare.kt`、`task/myBankWelfare/MyBankWelfareRpcCall.kt`、`task/greenFinance/GreenFinance.kt`、`core/catalog/ItemPolicies.kt`、`core/state/MetricStore.kt`、`data/DailyActionCatalog.kt`、`data/StatusFlags.kt`、`dashboard/sesame-status-dashboard.html`、`dashboard/README.md`、`docs/ITEMS.md` |
| 状态导出 v2 | 状态文件新增 `lxself` 段（大项→小项全量状态 + 指标 + 风控屏蔽 + RPC 预算）；旧字段保留一个版本用于兼容。`schemaVersion=2`。 | `core/state/StatusSnapshot.kt`、`hook/status/StatusExport.kt` |
| 青春特权完成态与指标修复 | 签到/任务报名返回 `NOT_TARGET_USER` 按业务终态处理：签到写当日跳过标记（非完成），任务加入当日自动黑名单且不再报告失败；体验金 `needRetry=false`/异常写当日不重试标记并清理历史 `pending` 日期记录，不再每轮重复触发；十连抽待确认标记改为按周 key 并带周过期时间，清理旧固定日期 key，未实际抽取时只记跳过不再把“十连抽”小项误标完成，确认消耗后写当日完成标记；异常向任务报告并正确传递取消；面板新增“青春特权”指标行（签到 / 森林道具 / 任务总数完成待处理 / 体验金订单 / 理财权益 / 青春豆余额 / 十连抽成本与可抽次数 / 今日十连抽）。 | `task/youthPrivilege/YouthPrivilege.kt`、`data/StatusFlags.kt`、`data/TodayFlagRegistry.kt`、`ui/dto/ModelFieldTodayStateResolver.kt`、`core/state/MetricStore.kt`、`dashboard/sesame-status-dashboard.html`、`dashboard/README.md` |
| AI答题 / 手动调度任务修复 | AI答题：答案解析不再按裸数字抢答，支持 JSON/字母/选项文本/显式序号；正确缓存改为 DataStore 事务更新并维护缓存条数；`ConfigV3Adapter` 解码字符串值避免配置回写带引号；服务实例状态改为 `@Volatile`；编辑器服务商/格式显示中文名；面板新增“AI答题”指标行（配置已启用 / 正确缓存条目 / 今日题目 / 缓存命中 / AI回答 / 兜底回答 / AI异常）。手动调度：修复广播对遣返小鸡/游戏改分/抽抽乐误报无效指令；无 `task` 广播改用 `startManualTask` 并等待，模型式手动任务不再 fire-and-forget；`ManualTask.run` 用 CAS 互斥并按子任务返回真实成功/失败，记录 `manual.*` 当日指标；配置重载后不复用已销毁的 `AntForest`/`AntFarm` 旧静态实例；`exchangeEnergyRainCard` 依附能量雨开关；`TodayFlagRegistry` 去掉手动任务误占的 `customRpcSchedule::` 前缀；面板新增“手动调度任务”指标行（今日执行 / 成功 / 失败与各子任务次数）。 | `task/AnswerAI/AnswerAI.kt`、`task/AnswerAI/OfficialAIService.kt`、`task/customTasks/ManualTask.kt`、`task/customTasks/ManualTaskModel.kt`、`hook/ApplicationBroadcastDispatcher.kt`、`task/ModelTask.kt`、`task/antForest/AntForest.kt`、`task/antFarm/AntFarm.kt`、`core/catalog/ItemPolicies.kt`、`core/state/MetricStore.kt`、`core/state/StatusSnapshot.kt`、`core/config/ConfigV3Adapter.kt`、`data/TodayFlagRegistry.kt`、`dashboard/sesame-status-dashboard.html`、`dashboard/README.md`、`docs/ITEMS.md`、`app/src/test/java/io/github/aoguai/sesameag/task/AnswerAI/AnswerResponseParserTest.kt` |
| 新版面板 | 独立 HTML：顶部指标卡、红色惩罚告警条（含天数/到期/来源）、大项可展开小项表、行内状态徽章、最近 3 条异常、RPC 预算条、整模块受限建议。支持新版与旧版状态文件。 | `dashboard/sesame-status-dashboard.html`、`dashboard/verify-punish-parse.py` |
| 文件命名隔离 | 配置 `lxself-config.json`、状态 `lxself-state.json`、指标 `lxself-metrics.json`、外部镜像 `lxself-config-<账号>.json`、状态导出 `lxself-status-<账号>.json`；与上游 `config_v2.json`/`status-<账号>.json` 互不覆盖。首次升级自动复制老配置，老文件保留可回退；外部文件读新名、缺失回退老名。 | `util/Files.kt`（`CONFIG_FILE_NAME`/`LEGACY_CONFIG_FILE_NAME`）、`service/CommandService.kt`、`hook/status/StatusExport.kt`、`hook/ExternalConfigWatcher.kt`、`hook/AccountSlotRegistry.kt`、`storage/StorageBackup.kt` |
| 目录驱动执行波次 | `TaskRunner.buildExecutionBatches` 的 12 段硬编码改为读 `ItemPolicies.majors[].wave`；合种/古树/保护地独立末波（forest-tail），避免抢在农场/会员前消耗森林能量。顺序由脚本对照旧批次校验。 | `task/TaskRunner.kt`、`core/catalog/ItemPolicies.kt`、`dashboard/verify-batch-order.py` |
| 真机验收（测试机） | Android 16 / 支付宝 12.12.60：16 大项 208 条小项记录落盘、跨轮累加正确；状态导出 v2（19 大项 / 202 开关 / 192 有记录）；真实注入 `USER_HAS_BEEN_PUNISHED` 后仅屏蔽单小项 5 天且面板告警正确；大项级屏蔽整轮跳过；限速改造后连续两轮零失败。踩坑与排查步骤见 `docs/ITEMS.md` 第五节。 | `docs/ITEMS.md`（五、实测结论）、`dashboard/sample-status.json`、`dashboard/verify-preview.html` |

### 历史功能

| 功能 | 说明 | 主要文件 / 入口 |
| --- | --- | --- |
| 风控项自动屏蔽 | 命中风控/验证后屏蔽触发该风控的小项，时长统一由 `RiskSignal` 的分钟级阶梯决定（5→10→20→40→60→120 分钟；服务端声明天数时按天）。支持 RPC 方法名/包名归因与调用栈兜底；无法定位具体小项时只记「未归因风控」并上报警示，不再回退屏蔽模块总开关。屏蔽只写 `lxself-state.json`，不改配置。 | `util/RiskItemSuspender.kt`（`resolveItemKey`）、`util/RpcOfflineRisk.kt`（`enterOfflineIfNeeded`）、`hook/rpc/bridge/AriverRpcBridge.kt`（`handleAuthLikeError`）、`task/ModelTask.kt`（`check`）、`hook/ApplicationHook.kt`（`initHandler`）、`model/BaseModel.kt`（`riskItemSuspendEnabled`） |
| 会话失效不拖停整轮 | `2000`/`I07`/「登录超时」先按小项退避并主动发重登广播，其余大项继续执行；只有 5 分钟窗口内**多个不同大项**都报会话失效，才升级为全局离线等重载（证据由 `RiskGovernor` 判定并回填到 `RiskVerdict.offlineEscalated`，调用方不得自行 `enterOffline`）。真机 12-08 测试机：单个 `orchardIndex` 的 2000 曾让每轮只跑到农场就被 `stopAllTask`，全天停在「成功 0 / 失败 1 / 中断 2」。 | `core/guard/RiskGovernor.kt`（`noteSessionEvidence`、`SESSION_EVIDENCE_MODELS`、`reloginSink`）、`core/guard/RiskVerdict.kt`（`needsGlobalOffline`）、`util/RpcOfflineRisk.kt`、`hook/rpc/bridge/AriverRpcBridge.kt`（`handleAuthLikeError`）、`hook/ApplicationHookConstants.kt`（`exitOffline` 清理证据） |
| 执行门控自愈与 ShellManager 单例 | `CommandService.ensureShellManager()` 加锁单例化，消除 `onStartCommand`/`registerListener` 并发初始化出两个 `ShellManager` 导致 `isExecutionAllowed` 瞬时读到 `no_executor` 的竞态；`ensureRootAccessForWorkflow` 失败后按 10s→20s→…→120s 退避重试初始化，避免一次瞬态门控失败让 `workflowAllowed=false` 永久卡死、后续调度全部 `route_deferred`。 | `service/CommandService.kt`（`ensureShellManager`、`shellManagerLock`）、`hook/ApplicationHook.kt`（`scheduleExecutionPrerequisiteRetry`、`resetExecutionPrerequisiteRetry`）、`hook/keepalive/ScheduledTaskRouter.kt`（未就绪日志） |
| 风控屏蔽项查询 | 屏蔽清单只读展示当前被屏蔽小项、原因与恢复时间，数据源统一为 `lxself-state.json`（旧 `RiskItemSuspender` 记录与 `riskSuspendedItems` 配置字段已移除）；初始化/到期变更时写日志。 | `core/state/ItemStateStore.kt`（`snapshot`、`purgeExpired`）、`hook/status/StatusExport.kt`（`suspendedItems`）、`core/guard/RiskGovernor.kt` |
| 只读文本兼容修复 | 设置页 `decodeJsonString` 对普通文本原样展示，JSON 解析失败不再抛异常，避免 `READ_TEXT` 字段导致闪退。 | `ui/screen/AccountSettingsScreen.kt`（`decodeJsonString`） |
| 离线自动恢复看门狗 | 进入离线后，冷却到期由看门狗自动重载配置并恢复任务，不再依赖目标应用 `onResume`；解决“目标应用已在前台导致重登录被跳过、离线状态永久不解除、只能杀进程”的卡死。 | `hook/ApplicationHookConstants.kt`（`ensureOfflineRecoveryWatchdog`）、`hook/ApplicationHook.kt`（`reOpenApp` 前台补恢复）、`hook/ApplicationHookEntry.kt`（`risk_offline_reload`） |
| 风控定时重载/重启 | 离线冷却到期后直接重载配置并重启任务；15 秒后仍未恢复且开启“超时重启”时，通过 Shell 强制结束并重新拉起目标应用。冷却分钟数即“离线冷却(分钟)”（0 时跟随执行间隔）。Shizuku 执行器基于 `Runtime.exec(String)`，不解释 `;`/`&&`/`sleep`，重启命令改为多行由 ShellManager 顺序执行。 | `hook/ApplicationResumeCoordinator.kt`（`tryRecoverOffline`、`scheduleReloadVerification`、`forceRestartTargetApp`）、`service/ShellManager.kt`（`exec` 多行顺序执行） |
| 会员积分兑换失败保护 | 会员积分兑换连续失败 3 次后，当日不再重复请求同一失败 RPC，避免“闪兑第 1 页失败或中断”每轮刷屏。 | `task/antMember/AntMember.kt`（`replenishMemberPointExchangeByNeed`） |
| 构建时间标记 | APK 文件名与模块首页/更多页/诊断日志中的版本统一追加 `lxS<yyyyMMddHHmm>`（主线为 `lx`，本分支限定 `lxS`）。 | `app/build.gradle.kts`（`buildTag`、`BUILD_TAG`）、`ui/screen/card/ModuleStatusCard.kt`、`ui/screen/content/MoreContent.kt`、`util/ModuleDiagnostics.kt`、`CONTRIBUTING.md`（“APK 产物命名规范”） |
| 状态导出 dashboard | 目标进程定期将运行状态经模块命令服务的 Root 通道直接覆盖写入主用户（user 0）`Download/sesame-AG/status/status-<账号>.json`，供电脑端 Syncthing 同步；Root 不可用时回退到目标应用所在用户的 MediaStore 导出。由 `tools/sesame-status-dashboard.html` 本地读取；包含风控屏蔽列表、record.log 最后 100 行（经模块存储服务读取，60 秒缓存）以及业务指标（森林今日获得(服务端)/收取/帮助/浇水/被收/当前能量、农场今日施肥次数/今日获得肥料/肥料余额、家庭今日与累计亲密度、会员/商家积分、芝麻粒、金豆）。业务指标持久化到 DataStore，进程重启不归零；dashboard 明确区分“服务端”与“本模块/模块记录”来源。另含按功能的执行次数统计，分为“今日”（按本地日期跨天清零）与“累计”（跨天与重启保留）两组，各含总次数/成功/失败/跳过/中断/待续接。 | `hook/status/StatusExport.kt`、`hook/status/RuntimeMetrics.kt`、`hook/status/TaskExecutionStats.kt`、`storage/StoreLogs.kt`（`readTail`）、`service/CommandService.kt`、`aidl/io/github/aoguai/sesameag/ICommandService.aidl`（`readLogTail`）、`util/CommandUtil.kt`、`util/RiskItemSuspender.kt`（`activeItems`）、`task/antForest/AntForest.kt`、`task/antOrchard/AntOrchard.kt`、`task/antOrchard/OrchardHomeGameTask.kt`、`task/antFarm/AntFarmFamily.kt`、`task/antMember/AntMemberRpcCall.kt`、`task/antSesameCredit/AntSesameCreditRpcCall.kt`、`task/goldenBean/GoldenBeanTreasureSupport.kt`、`tools/sesame-status-dashboard.html` |
| 开机自动拉起目标应用 | 设备重启（`BOOT_COMPLETED`）后，在完成持久调度重排的同时按开关直接拉起目标应用，避免一直等到下一个定时点；开关默认开启，模块总开关关闭时不拉起，且需要 Root / Shizuku 执行器在重启后可用。 | `model/BaseModel.kt`（`bootLaunchTargetApp`）、`hook/keepalive/PersistentLaunchPolicy.kt`（`isBootLaunchEnabled`）、`hook/keepalive/SystemWakeScheduler.kt`（`launchTargetOnBoot`）、`hook/keepalive/ScheduleReconcileReceiver.kt`（`launchTargetOnBootIfEnabled`） |
| 外部配置双向镜像 | 开启“基础 → 外部配置自动载入”后，`Download/sesame-AG/status/config-<账号>.json` 与内部 `config/<账号>/config_v2.json` 保持同一份内容（逐字镜像，不是导出交换包）：① 内部变更（设置页保存、风控屏蔽、任务统计等）→ 写入外部文件，内部写入时经 `StoreAccess.observe` 立即镜像，另有 15 秒轮询兜底；② 外部变更（电脑端编辑、Syncthing 同步）→ 原子覆盖内部并 `restartWorkflow("external_config_reload")`；③ 两侧都变时以外部为准。用「上次同步基线哈希」区分谁变了，写入内部期间抑制观察器避免回声死循环，两侧内容已一致时不写文件也不重启任务。文件读写经模块命令服务 Root 通道完成，内容以 `ParcelFileDescriptor` 跨 Binder 传输（上限 8 MB）。特权命令优先走 `ShellManager`（su / Shizuku 皆可），仅在执行器不可用时回退直连 su；Shizuku 走 `Runtime.exec(String)` 不解释引号与 `&&`，因此只下发多行简单命令、路径不带空格。非法 JSON 只在日志提示一次且不生效；开关关闭时不镜像。 | `hook/ExternalConfigWatcher.kt`、`hook/ApplicationHook.kt`（`initHandler` 启动、`destroyHandlerInternal` 停止）、`model/BaseModel.kt`（`externalConfigWatchEnabled`）、`service/CommandService.kt`（`readStatusConfig`、`writeStatusConfig`、`readStatusConfigAsRoot`、`writeStatusConfigAsRoot`）、`aidl/io/github/aoguai/sesameag/ICommandService.aidl`、`util/CommandUtil.kt`（`readStatusConfig`、`writeStatusConfig`） |
| 状态导出与 Syncthing 协作 | 状态文件（含外部配置镜像）**必须原地覆盖**：内容先落到模块缓存，再由特权通道 `cp -f` 覆盖同名文件，**保持目标 inode 不变**。不能用「写 `.tmp` → `mv` 覆盖」——Android 16+/17（含 HyperOS）的 FUSE 上 rename 会换掉 inode，Syncthing 扫描时「路径 stat」与「句柄 stat」拿到不同元数据，报 `hashing: file changed during hashing`，文件长期无法上传、电脑端停在旧版本。**真机实测对照**：`mv` 覆盖在 10s/60s 间隔下每次扫描 100% 失败；`cp -f` 原地覆盖同样间隔 0 失败，inode 保持 680466 不变。注意这与刷新频率无关，调大间隔不能解决。另：内容无实质变化时不重写（`updatedAt`/`reason`/`updatedAtText` 不计入指纹，超 5 分钟强制心跳）。 | `hook/status/StatusExport.kt`（`snapshotFingerprint`、`lastWrittenFingerprint`）、`service/CommandService.kt`（`copyInPlace`、`writeStatusExportAsRoot`、`writeStatusConfigAsRoot`） |
| APK 产物命名规范 | 与主线一致：`Sesame-AG-<abi>-<buildType>-...`；本分支仅把构建时间标记前缀由 `lx` 改为 `lxS`。 | `CONTRIBUTING.md`（“APK 产物命名规范”） |
| 外部掉线看护（自动任务 App） | 应用自身闹钟被系统清理后无法自救（实测 MIUI `LockScreenClean` 会在锁屏清理时 force-stop 支付宝并连带取消模块已排的 AlarmManager 闹钟），改由“自动任务”App 每分钟执行 `checkAlive-Task.sh` 兜底：按 Android 用户判断进程（多用户设备上 `pidof` 会同时返回主用户与分身，只看包名会漏判分身）、按账号定位心跳文件 `lxself-status-<账号>.json`（旧版模块 `status-<账号>.json` 兜底），异常时脚本内直接拉起；支付宝在前台时不打扰；10 分钟起步、最长 60 分钟退避。注意文件名随 0.3.0 的 `lxself-` 前缀隔离一起改过，脚本仍读旧名会把健康实例误判为“心跳未更新”并每小时强杀支付宝。任务名统一为 `支-掉线看护-<TAG>`，已在多个用户实例部署。配套 AutoTask 侧修复见 `luojixinhao.AutoTask` 的 `docs/10-task-sync.md`。 | `tools/autotask/checkAlive-Task.sh`、`tools/autotask/tasks/*.xtsk`、`tools/autotask/README.md` |

新增小项若来源字符串无法自动归因，可在 `RiskItemSuspender.explicitTargets` 中补充“来源前缀 → 模块.字段”映射，并在上表对应行同步更新。

以下是“每日单次动作当天跳过”的登记：

| 功能 | 说明 | 主要文件 / 入口 |
| --- | --- | --- |
| 每日单次动作当天跳过 | 每天只产出一次结果的动作（签到、打卡、求签、七日礼包、瓜分报名、合种浇水）在确认完成后写入当日标记，当天后续轮次不再发查询/提交 RPC；未完成或失败时不写标记，保持原有重试。开关「基础 → 每日单次动作当天跳过」默认开启，关闭后恢复逐轮检查。已覆盖：森林签到/七日礼包/集市打卡/集市浏览/装扮/拼手速/光盘/阅读/绿植浏览、保护地巡护、青春特权签到/道具/任务/体验金、会员会员签到/游戏中心签到/赚现金签到/安心豆/蚂蚁保/商家/开门打卡/黄金票/贴纸、网商福利金签到、芝麻信用芝麻粒签到/炼金签到/炼金时段奖励/炼金任务/芝麻粒领取/芝麻树/芝麻粒兑换/瓜分报名/信用任务/成就馆、运动签到/步数同步/问答/健康岛签到/文体中心签到组与任务组/金币气泡/人人3小时、庄园签到/家庭各子项/七日礼包/小游戏/答题、农场签到/七日礼包/每日肥料/回访奖励/摇钱树/营地接管、新村签到/村庄升级、金豆签到/求签、物种每日抽卡/自动刮卡/每日任务、真爱合种浇水/召唤队友浇水、生态保护古树保护/马拉松证书。健康岛任务、运动任务与文体中心改为仅在各自子流程全部确认后写聚合完成标记（健康岛签到/任务大厅/浏览任务、面板任务/问答、签到组/任务组）。设置页“今日状态”同步展示，重置今日状态会一并清除。 | `util/DailyActionGuard.kt`、`data/DailyActionCatalog.kt`、`model/BaseModel.kt`（`onceDailyActionShortCircuit`）、`data/StatusFlags.kt`、`data/TodayFlagRegistry.kt`、`ui/dto/ModelFieldTodayStateResolver.kt`、`task/antForest/AntForest.kt`（`handleGift7thSign`）、`task/antForest/GreenLife.kt`（`checkIn`）、`task/antOrchard/AntOrchard.kt`（`orchardSign`、`drawLotteryPlus`、`extraInfoGet`）、`task/antOrchard/AntOrchardWorkflow.kt`（营地接管）、`task/antFarm/AntFarm.kt`（`drawLotteryPlus`）、`task/antFarm/AntFarmFamily.kt`（`familyDonateStep`）、`task/antStall/AntStall.kt`（`signToday`、`roadmap`）、`task/goldenBean/GoldenBeanTreasureSupport.kt`（`handleDailySign`）、`task/antSesameCredit/AntSesameCredit.kt`（`doSesameAlchemy`、`handleSplitActivity`）、`task/greenFinance/GreenFinance.kt`（`signIn`、`doTick`）、`task/antMember/AntMember.kt`（`enableGameCenter`、`doGameCenterP2eSignIn`）、`task/myBankWelfare/MyBankWelfare.kt`（`handleSign`）、`task/antCooperate/AntCooperate.kt`（`loveCooperateWater`）、`task/antSports/AntSports.kt`（`motionDailyQuiz`、`userTaskGroupQuery`、`userTaskRightsReceive`、`receiveCoinAsset`）、`task/antForestPatrol/LegacyPatrolWorkflow.kt`（`queryUserPatrol`）、`task/youthPrivilege/YouthPrivilege.kt`（`claimTrialPrize`） |
| 今日已完成一次性任务（dashboard） | 状态文件新增 `dailyActions` 段：按 `DailyActionCatalog` 把当日标记映射为「模块 / 动作 / 明细」，只列出今日已确认完成的一次性动作；`dashboard/sesame-status-dashboard.html` 在指标块下面新增“今日已完成”卡，按模块一行展示。未完成项不出现，避免把次数型进度误报为完成。小项同时导出 `enabled`：父开关关闭的列表/策略项显示「未启用」，不再被读成“未执行”。 | `data/DailyActionCatalog.kt`、`hook/status/StatusExport.kt`（`buildDailyActions`）、`core/state/StatusSnapshot.kt`、`core/catalog/ItemPolicy.kt`（`requiresEnabled`）、`dashboard/sesame-status-dashboard.html`（`renderDailyActions`） |

---

## 🌟 欢迎的贡献类型

我们非常欢迎各种形式的贡献，包括但不限于：

- **代码贡献**：修复 Bug、优化性能、实现新功能或改进现有逻辑。
- **RPC 分享**：在 [Discussions](https://github.com/Sesame-AG/Sesame-AG/discussions/categories/rpc-%E5%88%86%E4%BA%AB) 分享你发现的实用 RPC 配置。
- **经验分享**：在讨论区分享你的调试技巧、环境配置经验或使用心得。
- **社区维护**：帮助回答其他用户的问题，参与讨论，共同维护积极健康的社区氛围。

---

## 提交 Issue 前

请先完成这些基本检查：

- 确认当前没有相同或高度相似的 Issue。
- 确认你已经更新到当前可获取的最新版本或最新提交环境。
- 确认你已经阅读 README，尤其是项目定位、兼容性和相关文档入口。
- 确认你愿意在后续继续补充信息、协助测试，而不是只抛出一句结论后失联。

这部分要求与仓库现有的 Bug 模板保持一致；如果你完全不打算配合补充信息，Issue 很难被有效处理。

---

## Bug 反馈要求

提交 Bug 时，至少请提供以下信息：

- 使用环境：Android 版本、Xposed 框架类型、模块版本或提交、目标应用版本。
- 复现步骤：从打开什么、点击什么、配置什么，到最终出现什么问题。
- 预期结果与实际结果。
- 相关日志、截图或报错信息。
- 是否使用了 Root / Shizuku、是否改过源码、是否使用第三方分发包。

日志要求：

- 请尽量使用可复现时段的原始日志，不要只截取一句“报错了”。
- 提交前请自行脱敏，不要泄露账号、Token、设备标识、路径隐私等信息。
- 不要破坏日志格式，便于后续检索和比对。

如果缺少复现步骤、环境信息和日志，Issue 通常没有足够上下文被处理。

---

## 功能建议要求

当前仓库已经存在“功能建议”模板，建议提交时至少说明：

- 建议类型：功能型增强、优化型增强或强迫症增强。
- 具体使用场景。
- 期望行为与现有行为的差异。
- 对兼容性、配置项、日志或 UI 的影响。

请避免提交以下类型的“建议”：

- 带有明显商业用途、售卖诉求或闭源分发诉求的需求。
- 需要规避法律、平台规则或安全边界的需求。
- 没有使用场景、没有验收标准、只有一句“顺手加一下”的模糊愿望。

---

## Pull Request 规则

如果你准备提交 PR，请遵循这些基本约束：

- 基于 `dev` 分支发起。
- 保持变更聚焦，不要把无关格式化、重命名、清理和功能修改混在一起。
- 修改行为、配置或边界时，同时更新相关文档。
- 尽量遵循当前仓库已经存在的命名、目录和模块划分方式。
- 如果你的改动依赖特殊环境、Root / Shizuku、外部服务或特定目标应用版本，请在描述里写清楚。
- 不要提交密钥、账号、Token、抓包数据或其他敏感内容。

建议在 PR 描述中写清楚：

- 改动目的。
- 主要改动点。
- 影响范围。
- 已做的静态自检或手工验证方式。
- 可能的风险点或回滚点。

---

## 可能被直接关闭的内容

以下内容通常不会被优先处理，严重时会直接关闭：

- 重复 Issue。
- 缺少环境信息、复现步骤和日志的 Bug 报告。
- 与项目学习研究定位明显不符的商业支持请求。
- 涉及闭源售卖、定制打包、灰色用途或规避边界的请求。
- 与当前仓库无关的上游历史争议，但没有给出具体提交、具体文件或具体版本。
- 大范围无解释重构，或明显破坏现有结构的一次性巨型 PR。

---

## 协作建议

如果你希望沟通更高效，最有效的方式通常是：

1. 先阅读仓库文档和现有模板。
2. 再给出最小可复现信息。
3. 明确你是在反馈 Bug、提出建议，还是已经准备好提交修复。

项目维护资源有限。信息完整、范围清晰、能持续跟进的问题，通常更容易得到有效响应。
