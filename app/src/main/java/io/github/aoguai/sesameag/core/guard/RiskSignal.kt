package io.github.aoguai.sesameag.core.guard

import org.json.JSONObject

/**
 * [LOCAL FEATURE] 风控判定适配层。
 *
 * 真正的码表在 [ErrorPolicy]：本类只负责把统一决策映射成 [RiskVerdict]，
 * 供 [RiskGovernor] 和 dashboard 使用。不要再在这里新增码集合。
 */
object RiskSignal {

    /** 文案暗示整模块受限。 */
    private val MODULE_WIDE_PATTERNS = listOf(
        Regex("暂时无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋|芝麻信用|蚂蚁森林合种)"),
        Regex("无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋)"),
    )

    /** 是否为本地包装失败，不构成服务端风控。 */
    fun isLocalFailure(
        code: String,
        message: String,
    ): Boolean = ErrorPolicy.isLocalFailure(code, message)

    /** 是否为“重新登录”类会话信号。 */
    fun isReloginSignal(message: String): Boolean = ErrorPolicy.isReloginMessage(message)

    /**
     * 判定一次响应。
     *
     * @param code 服务端/宿主返回码
     * @param message 服务端/宿主文案
     * @param nowMs 当前时间
     * @param priorRiskCount 同小项历史风控次数，用于退避档位
     */
    fun classify(
        code: String,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
        priorRiskCount: Int = 0,
    ): RiskVerdict {
        val decision = ErrorPolicy.classify(
            code,
            message,
            ErrorContext(
                priorRiskCount = priorRiskCount,
                nowMs = nowMs,
            ),
        )
        return decision.toRiskVerdict(nowMs)
    }

    /** 从 JSON 响应判定；离线包装会继承 offlineSourceCode/Message。 */
    fun classify(
        response: JSONObject,
        nowMs: Long = System.currentTimeMillis(),
        priorRiskCount: Int = 0,
    ): RiskVerdict {
        val code = extractCode(response)
        val message = extractMessage(response)
        val decision = ErrorPolicy.classify(
            code,
            message,
            ErrorContext(
                origin = if (response.has("error") && !response.has("resultCode")) {
                    ErrorOrigin.HOST_RPC
                } else {
                    ErrorOrigin.SERVER_BUSINESS
                },
                offlineSourceCode = response.optString("offlineSourceCode"),
                offlineSourceMessage = response.optString("offlineSourceMessage"),
                priorRiskCount = priorRiskCount,
                nowMs = nowMs,
            ),
        )
        if (decision.kind != ErrorKind.UNKNOWN &&
            decision.kind != ErrorKind.LOCAL_IO &&
            decision.kind != ErrorKind.OFFLINE_ECHO
        ) {
            return decision.toRiskVerdict(nowMs)
        }
        val stopObject = response.optJSONObject("_taskFlowStopObject")
        if (stopObject != null) return classify(stopObject, nowMs, priorRiskCount)
        return decision.toRiskVerdict(nowMs)
    }

    private fun ErrorDecision.toRiskVerdict(nowMs: Long): RiskVerdict = when (kind) {
        ErrorKind.PUNISH -> RiskVerdict(
            level = RiskLevel.PUNISH,
            code = code,
            message = message,
            punishUntilMs = nowMs + holdMs,
            punishDays = holdDays,
            moduleWide = isModuleWide(message),
        )

        ErrorKind.VERIFY -> RiskVerdict(
            level = RiskLevel.VERIFY,
            code = code,
            message = message,
            moduleWide = isModuleWide(message),
        )

        ErrorKind.HARD_BLOCK -> RiskVerdict(
            level = RiskLevel.HARD_BLOCK,
            code = code,
            message = message,
            moduleWide = isModuleWide(message),
        )

        ErrorKind.RATE_LIMIT -> RiskVerdict(
            level = RiskLevel.FREQUENCY,
            code = code,
            message = message,
        )

        ErrorKind.DAILY_LIMIT,
        ErrorKind.TERMINAL_DONE,
        -> RiskVerdict(
            level = RiskLevel.DAILY_LIMIT,
            code = code,
            message = message,
        )

        ErrorKind.SESSION_LOST -> RiskVerdict(
            level = RiskLevel.OFFLINE,
            code = code,
            message = message,
        )

        else -> RiskVerdict(
            level = RiskLevel.NORMAL,
            code = code,
            message = message,
        )
    }

    /**
     * 解析“请 N 天后再试”类文案。
     *
     * @return 需要屏蔽的毫秒数；无法解析时返回 0。
     */
    fun parsePunishDuration(
        message: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = ErrorPolicy.parseDurationMs(message)

    /** 无天数时的退避时长，阶梯由当前风险模式决定（均衡默认 5→10→20→40→60→120 分钟）。 */
    fun backoffMs(
        priorRiskCount: Int,
        profile: io.github.aoguai.sesameag.core.config.RiskProfile =
            io.github.aoguai.sesameag.core.config.RiskModeRuntime.profile(),
    ): Long = ErrorPolicy.blockBackoff(priorRiskCount, profile)

    /** 频控退避，阶梯由当前风险模式决定（均衡默认 2→10→30 分钟）。 */
    fun frequencyBackoffMs(
        priorRiskCount: Int,
        profile: io.github.aoguai.sesameag.core.config.RiskProfile =
            io.github.aoguai.sesameag.core.config.RiskModeRuntime.profile(),
    ): Long = ErrorPolicy.rateBackoff(priorRiskCount, profile)

    /** 文案是否暗示整模块受限。 */
    fun isModuleWide(message: String): Boolean =
        message.isNotBlank() && MODULE_WIDE_PATTERNS.any { it.containsMatchIn(message) }

    fun extractCode(response: JSONObject): String =
        sequenceOf(
            response.opt("resultCode")?.toString(),
            response.opt("errorCode")?.toString(),
            response.opt("error")?.toString(),
            response.opt("errorTip")?.toString(),
            response.opt("code")?.toString(),
            response.opt("retCode")?.toString(),
            response.opt("sspErrorCode")?.toString(),
            response.opt("errCode")?.toString(),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

    fun extractMessage(response: JSONObject): String =
        sequenceOf(
            response.optString("resultDesc"),
            response.optString("resultView"),
            response.optString("memo"),
            response.optString("desc"),
            response.optString("errorMessage"),
            response.optString("errorMsg"),
            response.optString("sspErrorMsg"),
            response.optString("message"),
        ).filter { it.isNotBlank() }
            .joinToString(" | ")

    /**
     * 判定响应是否代表成功。与 ResChecker 的成功口径保持一致。
     */
    fun isSuccess(response: JSONObject): Boolean {
        if (response.optBoolean("success") || response.optBoolean("isSuccess")) return true
        when (val resCode = response.opt("resultCode")) {
            is Number -> if (resCode.toInt() == 100 || resCode.toInt() == 200) return true
            is String -> if (resCode.matches(Regex("(?i)SUCCESS|100|200"))) return true
        }
        return response.optString("memo").equals("SUCCESS", ignoreCase = true)
    }
}
