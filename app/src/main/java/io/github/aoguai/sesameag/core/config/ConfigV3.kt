package io.github.aoguai.sesameag.core.config

/**
 * [LOCAL FEATURE] 配置 v3 的目标结构。
 *
 * 文件仍然是 `config/<账号>/lxself-config.json`，但只保留少量用户可见字段：
 * - `schedule`：什么时候跑、跑多快、什么时候停；
 * - `modules`：每个大项的启用状态与功能开关；
 * - `optional`：AI、手动任务等可选能力；
 * - `developer`：调试、日志、Hook 等排障项。
 *
 * 兼容策略见 [ConfigFieldPolicy]：
 * - 旧 v2 的 `modelFieldsMap` 由 ConfigV3Adapter 在加载时转换；
 * - 删除字段通过 [ConfigFieldPolicy.REMOVED_BASE_FIELDS] 给默认值；
 * - 高级字段仍保留在内部 modelFieldsMap，只是不在简单模式展示。
 */
data class ConfigV3(
    val schemaVersion: Int = 3,
    val legalAcceptedAppVersion: String = "",
    val schedule: ScheduleConfig = ScheduleConfig(),
    /** BaseModel 高级字段：taskTimeout、taskMaxConcurrency 等。 */
    val advanced: Map<String, String> = emptyMap(),
    /** v3 没有独立分组的 BaseModel 字段（定时唤醒、开机拉起、异常通知）。 */
    val preferences: Map<String, String> = emptyMap(),
    val modules: Map<String, ModuleConfig> = emptyMap(),
    val optional: OptionalConfig = OptionalConfig(),
    val developer: DeveloperConfig = DeveloperConfig(),
)

data class ScheduleConfig(
    /** 自动任务的基础轮询间隔（分钟）。 */
    val intervalMinutes: Int = 50,
    /** 每天主动执行的时间点，格式 HH:mm。 */
    val runAt: List<String> = listOf("07:00", "12:30", "18:00", "21:30"),
    /** 只收能量的时间窗，格式 HH:mm-HH:mm。 */
    val energyWindows: List<String> = listOf("07:00-09:00", "17:00-19:00"),
    /** 模块休眠时间窗，格式 HH:mm-HH:mm。 */
    val sleepWindows: List<String> = listOf("00:00-06:00"),
    /** 日结时间，格式 HH:mm；次日到点结算上一天，超过只补 MUST_DONE。 */
    val dailyDeadline: String = "00:10",
    /** 风险模式，决定并发、重试、退避和会话判定强度。 */
    val riskMode: RiskMode = RiskMode.BALANCED,
)

/**
 * 一个功能大项的 v3 配置。
 *
 * `features` 只放功能开关；`advanced` 只放确实需要人工选择的高级项
 * （好友列表、策略、城市、兑换目标等）。间隔、次数、并发由 riskMode 推导。
 */
data class ModuleConfig(
    val enabled: Boolean = true,
    val features: Map<String, Boolean> = emptyMap(),
    val advanced: Map<String, String> = emptyMap(),
)

data class OptionalConfig(
    /** AI 答题凭据；为空表示不启用。 */
    val ai: Map<String, String> = emptyMap(),
    /** 手动任务开关；默认全部关闭。 */
    val manual: Map<String, Boolean> = emptyMap(),
)

/**
 * 排障项：调试抓包、日志、Hook 转发。
 *
 * 这些字段仍写入 `modelFieldsMap`（运行时读取路径不变），
 * 但只从这里配置，不再散落在基础设置的常用区。
 */
data class DeveloperConfig(
    val debugMode: Boolean = false,
    val recordLog: Boolean = false,
    val runtimeLog: Boolean = false,
    val logTotalSizeCapMb: Int = 256,
    val sendHookData: Boolean = false,
    val sendHookDataUrl: String = "http://127.0.0.1:9527/hook",
    val customRpcScheduleEnable: Boolean = false,
    val externalConfigWatchEnabled: Boolean = true,
)

/**
 * [LOCAL FEATURE] 风险模式。
 *
 * 当前已接入运行路径的参数：
 * - [RiskProfile.maxConcurrency]：TaskRunner 并发上限（配置只能收紧，不能突破）；
 * - [RiskProfile.transientRetries]：RPC 瞬时错误的最多重试次数；
 * - [RiskProfile.backoffLadderMinutes]：屏蔽/验证/硬阻断的退避阶梯；
 * - [RiskProfile.frequencyPauseMinutes]：频控暂停阶梯；
 * - [RiskProfile.sessionEvidenceModels] / [RiskProfile.sessionEvidenceWindowMinutes]：
 *   升级全局离线所需的会话失效证据。
 *
 * `setMaxErrorCount`、`offlineCooldown` 等仍保留为传输层兜底，不由本模式覆盖。
 */
enum class RiskMode(
    val code: Int,
    val displayName: String,
    val description: String,
) {
    CONSERVATIVE(
        0,
        "保守",
        "串行执行，瞬时错误最多重试 1 次，屏蔽退避 10→20→40→60→120 分钟；适合刚掉线或风控频繁的账号。",
    ),
    BALANCED(
        1,
        "均衡",
        "默认。串行执行，瞬时错误最多重试 2 次，屏蔽退避 5→10→20→40→60→120 分钟；完成率与风控平衡。",
    ),
    AGGRESSIVE(
        2,
        "激进",
        "允许 2 并发，瞬时错误最多重试 3 次，屏蔽退避 3→5→10→20→40→120 分钟；耗时更短，但风控概率更高。",
    ),
    ;

    companion object {
        val nickNames: Array<String?> = arrayOf("保守", "均衡", "激进")

        fun fromCode(code: Int?): RiskMode =
            entries.firstOrNull { it.code == code } ?: BALANCED
    }
}

/**
 * 风险模式对应的运行参数。新增字段时优先从这里派生，不再暴露给用户。
 */
data class RiskProfile(
    val maxConcurrency: Int,
    val transientRetries: Int,
    val backoffLadderMinutes: List<Int>,
    val frequencyPauseMinutes: List<Int>,
    val sessionEvidenceModels: Int,
    val sessionEvidenceWindowMinutes: Int,
)

object RiskProfiles {
    fun of(mode: RiskMode): RiskProfile = when (mode) {
        RiskMode.CONSERVATIVE -> RiskProfile(
            maxConcurrency = 1,
            transientRetries = 1,
            backoffLadderMinutes = listOf(10, 20, 40, 60, 120),
            frequencyPauseMinutes = listOf(10, 30, 60),
            sessionEvidenceModels = 2,
            sessionEvidenceWindowMinutes = 5,
        )

        RiskMode.BALANCED -> RiskProfile(
            maxConcurrency = 1,
            transientRetries = 2,
            backoffLadderMinutes = listOf(5, 10, 20, 40, 60, 120),
            frequencyPauseMinutes = listOf(2, 10, 30),
            sessionEvidenceModels = 2,
            sessionEvidenceWindowMinutes = 5,
        )

        RiskMode.AGGRESSIVE -> RiskProfile(
            maxConcurrency = 2,
            transientRetries = 3,
            backoffLadderMinutes = listOf(3, 5, 10, 20, 40, 120),
            frequencyPauseMinutes = listOf(2, 5, 15),
            sessionEvidenceModels = 2,
            sessionEvidenceWindowMinutes = 5,
        )
    }
}

/**
 * [LOCAL FEATURE] 配置字段分层与迁移规则。
 *
 * 这是 P1-1 的唯一事实源：设置页、配置编辑器、ConfigV3Adapter 都从这里取字段分类。
 * 后续删除 Kotlin 字段时，必须同步更新本对象，并在 [REMOVED_BASE_FIELDS] 给出默认值。
 */
object ConfigFieldPolicy {
    /** 简单模式用户可见的 BaseModel 字段。 */
    val SIMPLE_BASE_FIELDS: List<String> = listOf(
        "checkInterval",
        "execAtTimeList",
        "energyTime",
        "modelSleepTime",
        "riskMode",
        "dailyDeadline",
        "bootLaunchTargetApp",
        "errNotify",
    )

    /** 高级模式保留、但默认折叠的 BaseModel 字段。 */
    val ADVANCED_BASE_FIELDS: List<String> = listOf(
        "taskTimeout",
        "taskMaxConcurrency",
        "allowPersistentForegroundLaunch",
        "defaultCityCode",
        "stayAwake",
    )

    /** v3 没有独立分组、但必须原样保留的 BaseModel 字段。 */
    val PREFERENCE_BASE_FIELDS: List<String> = listOf(
        "wakenAtTimeList",
        "bootLaunchTargetApp",
        "errNotify",
    )

    /**
     * 从配置中移除的 BaseModel 字段 → 迁移默认值。
     *
     * 旧配置里即使还有这些字段，也只在迁移时读取一次，不再写回。
     */
    val REMOVED_BASE_FIELDS: Map<String, Any> = linkedMapOf(
        "manualTriggerAutoSchedule" to false,
        "taskExecutionRounds" to 1,
        "timedTaskModel" to 0,
        "timeoutRestart" to false,
        "waitWhenException" to 60,
        "exceptionPauseThreshold" to 3,
        "setMaxErrorCount" to 8,
        "offlineCooldown" to 0,
        "riskItemSuspendEnabled" to true,
        "onceDailyActionShortCircuit" to true,
        "showToast" to false,
        "toastPerfix" to "",
        "languageSimplifiedChinese" to false,
        "enableOnGoing" to false,
        "batteryPerm" to false,
    )

    /**
     * 模块内由风险模式/历史耗时推导、不再暴露给用户的参数。
     *
     * 只列“纯节奏/次数”字段；好友列表、策略、目标列表仍保留在高级区。
     */
    val DERIVED_MODULE_FIELDS: Set<String> = linkedSetOf(
        // 森林
        "queryInterval", "collectInterval", "doubleCollectInterval",
        "retryInterval", "friendProcessConcurrency", "tryCount",
        // 农场/庄园
        "executeInterval", "sleepTime", "wakeupTime",
        // 运动
        "syncStepCount", "earliestSyncStepTime", "minExchangeCount",
    )

    /** 开发者分区字段，默认不出现在简单模式。 */
    val DEVELOPER_FIELDS: Set<String> = linkedSetOf(
        "debugMode", "recordLog", "runtimeLog", "sendHookData", "sendHookDataUrl",
        "customRpcScheduleEnable", "externalConfigWatchEnabled", "logTotalSizeCapMb",
    )

    fun isSimpleBaseField(code: String): Boolean = code in SIMPLE_BASE_FIELDS

    fun isRemovedBaseField(code: String): Boolean = code in REMOVED_BASE_FIELDS

    fun isDerivedModuleField(code: String): Boolean = code in DERIVED_MODULE_FIELDS
}
