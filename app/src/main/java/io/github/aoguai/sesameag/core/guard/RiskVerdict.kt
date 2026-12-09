package io.github.aoguai.sesameag.core.guard

/**
 * [LOCAL FEATURE] 风控信号分级。
 *
 * 依据真实日志与服务端文案归类，替代原先散落在各模块的字符串判断：
 * - `AntForest.kt` 里 9 处硬编码的“暂时无法使用蚂蚁森林”；
 * - `ForestUtil.isFrequencyError` 只覆盖森林好友；
 * - `USER_HAS_BEEN_PUNISHED` 全项目无通用识别。
 */
enum class RiskLevel {
    /** 服务端明确惩罚（“请 N 天后再试”）。只屏蔽命中项，时长按文案解析。 */
    PUNISH,

    /** 需要人工验证（滑块/验证码）。全局离线。 */
    VERIFY,

    /** 硬阻断（访问受限/被拒绝）。全局离线。 */
    HARD_BLOCK,

    /** 频控（手速太快/操作频繁/系统繁忙）。只对小项退避，不进全局离线。 */
    FREQUENCY,

    /** 当日额度耗尽。小项当天不再执行。 */
    DAILY_LIMIT,

    /** 会话类离线（I07/2000/登录超时）。沿用现有离线逻辑。 */
    OFFLINE,

    /** 普通业务失败，不构成风控。 */
    NORMAL,
}

/**
 * [LOCAL FEATURE] 一次风控判定结果。
 *
 * @param level 级别
 * @param code 服务端返回码
 * @param message 服务端文案
 * @param punishUntilMs 惩罚到期时间（仅 [RiskLevel.PUNISH]）
 * @param punishDays 服务端声明天数（0 表示未声明，走退避）
 * @param moduleWide 服务端文案是否暗示整个大项受限
 */
data class RiskVerdict(
    val level: RiskLevel,
    val code: String = "",
    val message: String = "",
    val punishUntilMs: Long = 0L,
    val punishDays: Int = 0,
    val moduleWide: Boolean = false,
    /**
     * [LOCAL FEATURE] 本次信号是否真的升级成了全局离线。
     *
     * 由 [RiskGovernor] 在治理时判定并回填：单个大项报会话失效只按小项退避，
     * 只有窗口内多个大项同时失效才置为 true。
     * 调用方必须用它（而不是 [level]）决定是否暂停整轮任务。
     */
    val offlineEscalated: Boolean = false,
) {
    val isRisk: Boolean get() = level != RiskLevel.NORMAL

    /**
     * 是否需要进入全局离线。
     *
     * [LOCAL FEATURE] 只有会话失效（[RiskLevel.OFFLINE]）才可能全局暂停，
     * 且必须由 [RiskGovernor] 确认证据充足（[offlineEscalated]）：
     * 单个接口返回 2000 只屏蔽命中项，其余任务继续跑。
     */
    val needsGlobalOffline: Boolean
        get() = level == RiskLevel.OFFLINE && offlineEscalated
}
