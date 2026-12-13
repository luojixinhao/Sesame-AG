package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.config.RiskMode
import io.github.aoguai.sesameag.core.config.RiskModeRuntime
import io.github.aoguai.sesameag.core.config.RiskProfile
import io.github.aoguai.sesameag.core.config.RiskProfiles

/**
 * [LOCAL FEATURE] 错误来源。
 *
 * 同一个字符串码可能来自不同通道，动作必须区分：
 * - 服务端业务 `resultCode`；
 * - 宿主 RPC 回调 `error/errorMessage`；
 * - 本地 RpcFallbackJsonFactory 包装；
 * - 第三方接口（如 XLight 广告）。
 */
enum class ErrorOrigin {
    SERVER_BUSINESS,
    HOST_RPC,
    LOCAL_WRAPPER,
    THIRD_PARTY,
    UNKNOWN,
}

/** 错误语义分类。一个码只能落在一个分类里。 */
enum class ErrorKind {
    /** 本地网络/空响应/账号会话变化，不构成服务端风控。 */
    LOCAL_IO,

    /** 已处于离线时的 I07 回声，不产生新证据。 */
    OFFLINE_ECHO,

    /** 今日硬阻塞包装，停止该 RPC 的当日自动请求。 */
    DAILY_CIRCUIT_STOP,

    /** 会话失效：2000 + 登录超时/请重新登录，或 I07 带源码。 */
    SESSION_LOST,

    /** 服务端明确惩罚（N 天/小时/分钟后）。 */
    PUNISH,

    /** 需要人工验证（1009、滑块、验证码）。 */
    VERIFY,

    /** 硬阻断（访问受限/被拒绝）。 */
    HARD_BLOCK,

    /** 频控（手速太快、操作频繁、USER_FREQUENTLY_LOCK）。 */
    RATE_LIMIT,

    /** 瞬时 RPC 失败（3000、系统繁忙、网络错误）。 */
    TRANSIENT,

    /** 当日额度耗尽。 */
    DAILY_LIMIT,

    /** 业务终态（已领取/已完成/重复领取）。 */
    TERMINAL_DONE,

    /** 业务上限（资格不足/当前链路停止）。 */
    BUSINESS_LIMIT,

    /** 当前任务类型不支持该 RPC。 */
    UNSUPPORTED,

    /** 参数/任务 ID 非法，重试无意义。 */
    INVALID_REQUEST,

    /** 第三方广告流量限制。 */
    AD_TRAFFIC_RISK,

    /** 无法归类。 */
    UNKNOWN,
}

/** 统一动作，供调度器/风控层消费。 */
enum class ErrorAction {
    /** 本地失败，忽略或短退避。 */
    IGNORE_LOCAL,

    /** 短退避后重试。 */
    RETRY_LATER,

    /** 暂停小项一段时间。 */
    PAUSE_ITEM,

    /** 屏蔽小项一段时间。 */
    BLOCK_ITEM,

    /** 小项当天完成。 */
    MARK_DONE_TODAY,

    /** 尝试重新登录。 */
    RELOGIN,

    /** 进入全局离线。 */
    OFFLINE,

    /** 停止当前任务链路。 */
    STOP_CHAIN,

    /** 加入黑名单，不再重试。 */
    BLACKLIST,

    /** 不处理。 */
    NONE,
}

data class ErrorContext(
    val origin: ErrorOrigin = ErrorOrigin.SERVER_BUSINESS,
    /** 本地包装字段 offlineReason。 */
    val offlineReason: String? = null,
    /** 本地包装字段 offlineSourceCode。 */
    val offlineSourceCode: String? = null,
    /** 本地包装字段 offlineSourceMessage。 */
    val offlineSourceMessage: String? = null,
    /** 第三方/广告接口的 sspErrorCode。 */
    val sspErrorCode: String? = null,
    /** 同一小项历史风控次数，用于退避档位。 */
    val priorRiskCount: Int = 0,
    /** 当前风险模式；未显式传入时读取运行时配置。 */
    val riskMode: RiskMode = RiskModeRuntime.current(),
    val nowMs: Long = System.currentTimeMillis(),
)

data class ErrorDecision(
    val kind: ErrorKind,
    val origin: ErrorOrigin,
    val action: ErrorAction,
    val code: String = "",
    val message: String = "",
    val retryable: Boolean = false,
    val retryAfterMs: Long = 0L,
    val holdMs: Long = 0L,
    /** 服务端声明的天数（仅 PUNISH 且文案可解析时非 0）。 */
    val holdDays: Int = 0,
    val markDoneToday: Boolean = false,
    val sessionEvidence: Boolean = false,
    val globalOfflineEligible: Boolean = false,
    val blacklist: Boolean = false,
    val reason: String = "",
)

/**
 * [LOCAL FEATURE] 全项目唯一错误码事实源。
 *
 * 优先级必须固定：
 * 本地包装 → 每日熔断 → 离线回声 → 会话失效 → 惩罚 → 验证 → 硬阻断
 * → 广告流量 → 频控 → 瞬时 → 额度 → 终态 → 业务上限 → 不支持 → 非法 → 未知。
 */
object ErrorPolicy {
    const val DAILY_CIRCUIT_STOP_REASON = "rpc_daily_risk_stop"

    private val LOCAL_FAILURE_MARKERS = listOf("请稍后再试", "网络或Bridge不可用", "返回数据为空", "账号会话已变化")
    private val OFFLINE_MARKERS = listOf("离线模式")
    private val RELOGIN_KEYWORDS = listOf("登录超时", "请重新登录", "重新登录")

    private val PUNISH_CODES = setOf(
        "USER_HAS_BEEN_PUNISHED",
        "USER_PUNISHED",
        "ACCOUNT_PUNISHED",
        "USER_BEEN_PUNISHED",
        "USER_FROZEN",
        "ACCOUNT_RESTRICTED",
    )
    private val PUNISH_KEYWORDS = listOf(
        "暂时无法使用", "遵守《", "限制使用", "无法参与", "禁止参与",
        "功能已被限制", "已被封禁", "账号被封禁", "暂时受限", "已被限制",
    )

    private val VERIFY_CODES = setOf("1009")
    private val VERIFY_KEYWORDS = listOf(
        "需要验证", "需要驗證", "进行验证", "進行驗證", "滑动验证", "滑塊", "滑块",
        "验证码", "驗證碼", "captcha", "保障你的正常访问", "保障你的正常存取",
    )

    private val HARD_BLOCK_KEYWORDS = listOf(
        "访问受限", "訪問受限", "访问被拒绝", "訪問被拒絕", "访问异常", "訪問異常",
    )

    private val RATE_LIMIT_CODES = setOf(
        "PLUGIN_FREQUENCY_INTERCEPT",
        "OP_REPEAT_CHECK",
        "USER_FREQUENTLY_LOCK",
    )
    private val RATE_LIMIT_KEYWORDS = listOf(
        "手速太快", "操作过于频繁", "操作频繁", "请求过于频繁",
        "访问频繁", "频率过高", "太频繁", "系统繁忙",
    )

    private val TRANSIENT_CODES = setOf(
        "3000",
        "400000004",
        "REMOTE_INVOKE_EXCEPTION",
        "SYSTEM_BUSY",
        "NETWORK_ERROR",
        "1004",
        "46",
        "48",
    )
    private val TRANSIENT_KEYWORDS = listOf(
        "繁忙", "网络不可用", "重试", "稍後再試", "稍后再试", "再試", "再试", "頻繁", "频繁",
    )

    private val DAILY_LIMIT_CODES = setOf("CAP_REACHED", "LIMIT_REACHED")
    private val DAILY_LIMIT_KEYWORDS = listOf(
        "次数已达上限", "今日已达上限", "达到上限", "次数超过限制", "资格不足",
        "已兑完", "兑完", "奖品已发完", "今日已处理", "重复领取", "已领取", "已兑换",
    )

    private val TERMINAL_DONE_CODES = setOf(
        "400000030",
        "400000012",
        "RECEIVE_REWARD_REPEATED",
        "TASK_ALREADY_FINISHED",
        "TASK_HAS_FINISHED",
        "REPEAT_FINISH",
        "REPEAT_REWARD",
        "FAMILY48",
        "PIECE_HAVE_GAVE",
    )

    private val BUSINESS_LIMIT_CODES = setOf(
        "CAMP_TRIGGER_ERROR",
        "331",
        "DRAW_MACHINE07",
        "HELP_CLEAN_LIMIT",
        "HELP_CLEAN_ALL_FRIEND_LIMIT",
        "RECEIVE_PIECE_LIMIT",
    )

    private val UNSUPPORTED_CODES = setOf("400000040")
    private val INVALID_CODES = setOf(
        "20020012",
        "TASK_ID_INVALID",
        "ILLEGAL_ARGUMENT",
        "PROMISE_TEMPLATE_NOT_EXIST",
    )

    private const val MINUTE_MS = 60L * 1000L
    private const val MIN_BLOCK_MS = 60_000L
    private const val MAX_BLOCK_MS = 30L * 24 * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val HOUR_MS = 60L * 60 * 1000

    private val DAY_PATTERN = Regex("""(\d+)\s*天(?:后|後)?(?:再试|可|才能|后)""")
    private val HOUR_PATTERN = Regex("""(\d+)\s*(?:小时|小時|h)(?:后|後)?(?:再试|可|才能|后)""")
    private val MINUTE_PATTERN = Regex("""(\d+)\s*(?:分钟|分鐘|min)(?:后|後)?(?:再试|可|才能|后)""")
    private val CODE_IN_TEXT_PATTERN = Regex("""(?:^|\s)code=([^\s|,;]+)""")

    fun classify(
        code: String,
        message: String,
        context: ErrorContext = ErrorContext(),
    ): ErrorDecision {
        val safeCode = code.trim().ifBlank { extractCodeFromText(message) }
        val safeMessage = message.trim()
        val origin = resolveOrigin(safeCode, safeMessage, context)
        val profile = RiskProfiles.of(context.riskMode)

        // 1. 本地包装：网络/空响应/账号会话变化，不构成服务端风控。
        if (isLocalFailure(safeCode, safeMessage, context)) {
            return decision(
                ErrorKind.LOCAL_IO, origin, ErrorAction.RETRY_LATER, safeCode, safeMessage,
                retryable = true, retryAfterMs = 1_000L, reason = "local_failure",
            )
        }

        // 2. 今日硬阻塞包装：只停止该 RPC，不再请求。
        if (context.offlineReason == DAILY_CIRCUIT_STOP_REASON ||
            safeMessage.contains("该 RPC 今日因硬阻塞停止自动请求")
        ) {
            return decision(
                ErrorKind.DAILY_CIRCUIT_STOP, ErrorOrigin.LOCAL_WRAPPER, ErrorAction.STOP_CHAIN,
                safeCode, safeMessage, reason = "daily_circuit_stop",
            )
        }

        // 3. 离线回声：已处于离线时的 I07，不产生新会话证据。
        if (safeCode == "I07" && OFFLINE_MARKERS.any { safeMessage.contains(it) }) {
            return decision(
                ErrorKind.OFFLINE_ECHO, ErrorOrigin.LOCAL_WRAPPER, ErrorAction.IGNORE_LOCAL,
                safeCode, safeMessage, reason = "offline_echo",
            )
        }

        // 4. 本地包装里保留了源错误：继承源错误的语义。
        val sourceCode = context.offlineSourceCode.orEmpty().trim()
        val sourceMessage = context.offlineSourceMessage.orEmpty().trim()
        if (safeCode == "I07" && (sourceCode.isNotBlank() || sourceMessage.isNotBlank())) {
            val nested = classify(
                sourceCode,
                sourceMessage,
                context.copy(
                    origin = ErrorOrigin.LOCAL_WRAPPER,
                    offlineSourceCode = null,
                    offlineSourceMessage = null,
                ),
            )
            if (nested.kind != ErrorKind.UNKNOWN) {
                return nested.copy(reason = "offline_source:${nested.reason}")
            }
        }

        // 5. 会话失效：2000/I07 + 登录超时文案；裸 2000 不升级。
        if ((safeCode == "2000" || safeCode == "I07") &&
            RELOGIN_KEYWORDS.any { safeMessage.contains(it) }
        ) {
            return decision(
                ErrorKind.SESSION_LOST, origin, ErrorAction.RELOGIN, safeCode, safeMessage,
                holdMs = blockBackoff(context.priorRiskCount, profile),
                sessionEvidence = true,
                globalOfflineEligible = true,
                reason = "session_lost",
            )
        }

        // 6. 惩罚。
        if (safeCode in PUNISH_CODES || PUNISH_KEYWORDS.any { safeMessage.contains(it) }) {
            val parsed = parseDurationMs(safeMessage)
            val hold = if (parsed > 0L) parsed else blockBackoff(context.priorRiskCount, profile)
            val days = if (parsed > 0L) ((parsed + DAY_MS - 1) / DAY_MS).toInt() else 0
            return decision(
                ErrorKind.PUNISH, origin, ErrorAction.BLOCK_ITEM, safeCode, safeMessage,
                holdMs = hold, holdDays = days, reason = "punish",
            )
        }

        // 7. 验证。
        if (safeCode in VERIFY_CODES || VERIFY_KEYWORDS.any { safeMessage.contains(it, ignoreCase = true) }) {
            return decision(
                ErrorKind.VERIFY, origin, ErrorAction.BLOCK_ITEM, safeCode, safeMessage,
                holdMs = blockBackoff(context.priorRiskCount, profile), reason = "verify",
            )
        }

        // 8. 硬阻断。
        if (HARD_BLOCK_KEYWORDS.any { safeMessage.contains(it) }) {
            return decision(
                ErrorKind.HARD_BLOCK, origin, ErrorAction.BLOCK_ITEM, safeCode, safeMessage,
                holdMs = blockBackoff(context.priorRiskCount, profile), reason = "hard_block",
            )
        }

        // 9. 第三方广告流量限制。
        if (safeCode == "217" && context.sspErrorCode == "61002") {
            return decision(
                ErrorKind.AD_TRAFFIC_RISK, ErrorOrigin.THIRD_PARTY, ErrorAction.PAUSE_ITEM,
                safeCode, safeMessage, holdMs = rateBackoff(context.priorRiskCount, profile), reason = "ad_traffic_risk",
            )
        }

        // 10. 频控。
        if (safeCode in RATE_LIMIT_CODES || RATE_LIMIT_KEYWORDS.any { safeMessage.contains(it) }) {
            return decision(
                ErrorKind.RATE_LIMIT, origin, ErrorAction.PAUSE_ITEM, safeCode, safeMessage,
                holdMs = rateBackoff(context.priorRiskCount, profile), reason = "rate_limit",
            )
        }

        // 11. 瞬时 RPC 失败。
        if (safeCode in TRANSIENT_CODES || TRANSIENT_KEYWORDS.any { safeMessage.contains(it) }) {
            return decision(
                ErrorKind.TRANSIENT, origin, ErrorAction.RETRY_LATER, safeCode, safeMessage,
                retryable = true, retryAfterMs = 1_000L, reason = "transient",
            )
        }

        // 12. 当日额度。
        if (safeCode in DAILY_LIMIT_CODES || DAILY_LIMIT_KEYWORDS.any { safeMessage.contains(it) }) {
            return decision(
                ErrorKind.DAILY_LIMIT, origin, ErrorAction.MARK_DONE_TODAY, safeCode, safeMessage,
                markDoneToday = true, reason = "daily_limit",
            )
        }

        // 13. 业务终态。
        if (safeCode in TERMINAL_DONE_CODES) {
            return decision(
                ErrorKind.TERMINAL_DONE, origin, ErrorAction.MARK_DONE_TODAY, safeCode, safeMessage,
                markDoneToday = true, reason = "terminal_done",
            )
        }

        // 14. 业务上限。
        if (safeCode in BUSINESS_LIMIT_CODES || safeCode.contains("LIMIT", ignoreCase = true)) {
            return decision(
                ErrorKind.BUSINESS_LIMIT, origin, ErrorAction.STOP_CHAIN, safeCode, safeMessage,
                reason = "business_limit",
            )
        }

        // 15. 不支持当前任务类型。
        if (safeCode in UNSUPPORTED_CODES) {
            return decision(
                ErrorKind.UNSUPPORTED, origin, ErrorAction.STOP_CHAIN, safeCode, safeMessage,
                reason = "unsupported",
            )
        }

        // 16. 参数/任务 ID 非法。
        if (safeCode in INVALID_CODES) {
            return decision(
                ErrorKind.INVALID_REQUEST, origin, ErrorAction.BLACKLIST, safeCode, safeMessage,
                blacklist = true, reason = "invalid_request",
            )
        }

        return decision(
            ErrorKind.UNKNOWN, origin, ErrorAction.NONE, safeCode, safeMessage,
            reason = "unknown",
        )
    }

    /** 本地包装的失败：I07 + 本地文案，且不是离线回声。 */
    fun isLocalFailure(
        code: String,
        message: String,
        context: ErrorContext = ErrorContext(),
    ): Boolean {
        val safeCode = code.trim().ifBlank { extractCodeFromText(message) }
        if (safeCode != "I07") return false
        if (context.offlineReason == DAILY_CIRCUIT_STOP_REASON) return false
        if (context.offlineSourceCode.orEmpty().isNotBlank() || context.offlineSourceMessage.orEmpty().isNotBlank()) return false
        if (OFFLINE_MARKERS.any { message.contains(it) }) return false
        if (RELOGIN_KEYWORDS.any { message.contains(it) }) return false
        return LOCAL_FAILURE_MARKERS.any { message.contains(it) } ||
            (context.origin == ErrorOrigin.LOCAL_WRAPPER && message.isNotBlank())
    }

    /** 文案是否包含“登录超时/请重新登录”。 */
    fun isReloginMessage(message: String): Boolean =
        message.isNotBlank() && RELOGIN_KEYWORDS.any { message.contains(it) }

    /** 会话失效信号，供离线证据窗口使用。 */
    fun isSessionLost(
        code: String,
        message: String,
        context: ErrorContext = ErrorContext(),
    ): Boolean = classify(code, message, context).kind == ErrorKind.SESSION_LOST

    /** 从描述串里回捞 `code=...`。 */
    fun extractCodeFromText(text: String): String =
        CODE_IN_TEXT_PATTERN.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    /** 解析“N 天/小时/分钟后”并夹在 1 分钟 ~ 30 天。 */
    fun parseDurationMs(message: String): Long {
        if (message.isBlank()) return 0L
        DAY_PATTERN.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { days ->
            return (days.toLong() * DAY_MS).coerceIn(MIN_BLOCK_MS, MAX_BLOCK_MS)
        }
        HOUR_PATTERN.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { hours ->
            return (hours.toLong() * HOUR_MS).coerceIn(MIN_BLOCK_MS, MAX_BLOCK_MS)
        }
        MINUTE_PATTERN.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { minutes ->
            return (minutes.toLong() * MINUTE_MS).coerceIn(MIN_BLOCK_MS, MAX_BLOCK_MS)
        }
        return 0L
    }

    /**
     * 无天数惩罚/验证/硬阻断的退避阶梯，按当前风险模式取值。
     *
     * 保守 10→20→40→60→120；均衡 5→10→20→40→60→120；激进 3→5→10→20→40→120。
     */
    fun blockBackoff(
        priorRiskCount: Int,
        profile: RiskProfile = RiskModeRuntime.profile(),
    ): Long = ladderMs(profile.backoffLadderMinutes, priorRiskCount)

    /**
     * 频控退避阶梯，按当前风险模式取值。
     *
     * 保守 10→30→60；均衡/激进 2→10/5→15。
     */
    fun rateBackoff(
        priorRiskCount: Int,
        profile: RiskProfile = RiskModeRuntime.profile(),
    ): Long = ladderMs(profile.frequencyPauseMinutes, priorRiskCount)

    private fun ladderMs(
        minutes: List<Int>,
        priorRiskCount: Int,
    ): Long {
        if (minutes.isEmpty()) return MINUTE_MS
        val index = priorRiskCount.coerceIn(0, minutes.lastIndex)
        return minutes[index].coerceAtLeast(1) * MINUTE_MS
    }

    private fun resolveOrigin(
        code: String,
        message: String,
        context: ErrorContext,
    ): ErrorOrigin {
        if (context.origin != ErrorOrigin.SERVER_BUSINESS) return context.origin
        if (code == "217" || context.sspErrorCode != null) return ErrorOrigin.THIRD_PARTY
        if (code == "I07") return ErrorOrigin.LOCAL_WRAPPER
        return ErrorOrigin.SERVER_BUSINESS
    }

    private fun decision(
        kind: ErrorKind,
        origin: ErrorOrigin,
        action: ErrorAction,
        code: String,
        message: String,
        retryable: Boolean = false,
        retryAfterMs: Long = 0L,
        holdMs: Long = 0L,
        holdDays: Int = 0,
        markDoneToday: Boolean = false,
        sessionEvidence: Boolean = false,
        globalOfflineEligible: Boolean = false,
        blacklist: Boolean = false,
        reason: String = "",
    ): ErrorDecision = ErrorDecision(
        kind = kind,
        origin = origin,
        action = action,
        code = code,
        message = message,
        retryable = retryable,
        retryAfterMs = retryAfterMs,
        holdMs = holdMs,
        holdDays = holdDays,
        markDoneToday = markDoneToday,
        sessionEvidence = sessionEvidence,
        globalOfflineEligible = globalOfflineEligible,
        blacklist = blacklist,
        reason = reason,
    )
}
