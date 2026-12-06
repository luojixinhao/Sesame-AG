package io.github.aoguai.sesameag.core.guard

import org.json.JSONObject

/**
 * [LOCAL FEATURE] 单次风控判定 + 惩罚天数解析。
 *
 * 纯函数式实现，不依赖存储与网络，便于单独验证。调用方（[RiskGovernor]）负责落状态。
 */
object RiskSignal {

    /** 惩罚类返回码。 */
    private val PUNISH_CODES = setOf(
        "USER_HAS_BEEN_PUNISHED",
        "USER_PUNISHED",
        "ACCOUNT_PUNISHED",
        "USER_BEEN_PUNISHED",
        "USER_FROZEN",
        "ACCOUNT_RESTRICTED",
    )

    /** 惩罚类文案特征（不含“天数”，天数另行解析）。 */
    private val PUNISH_KEYWORDS = listOf(
        "暂时无法使用",
        "遵遵守",
        "遵守《",
        "限制使用",
        "无法参与",
        "禁止参与",
        "功能已被限制",
        "已被封禁",
        "账号被封禁",
        "暂时受限",
        "已被限制",
    )

    /** 需人工验证。 */
    private val VERIFY_CODES = setOf("1009")
    private val VERIFY_KEYWORDS = listOf(
        "需要验证", "需要驗證", "进行验证", "進行驗證", "滑动验证", "滑塊", "滑块",
        "验证码", "驗證碼", "captcha", "保障你的正常访问", "保障你的正常存取",
    )

    /** 硬阻断。 */
    private val HARD_BLOCK_KEYWORDS = listOf(
        "访问受限", "訪問受限", "访问被拒绝", "訪問被拒絕", "访问异常", "訪問異常",
    )

    /** 频控。 */
    private val FREQUENCY_CODES = setOf(
        "PLUGIN_FREQUENCY_INTERCEPT",
        "OP_REPEAT_CHECK",
        "SYSTEM_BUSY",
        "REMOTE_INVOKE_EXCEPTION",
    )
    private val FREQUENCY_KEYWORDS = listOf(
        "手速太快", "操作过于频繁", "操作频繁", "请求过于频繁", "系统繁忙", "请稍后再试",
        "访问频繁", "频率过高", "太频繁",
    )

    /** 当日额度耗尽。 */
    private val DAILY_LIMIT_CODES = setOf("CAP_REACHED", "LIMIT_REACHED")
    private val DAILY_LIMIT_KEYWORDS = listOf(
        "次数已达上限", "今日已达上限", "达到上限", "次数超过限制", "资格不足",
        "已兑完", "兑完", "奖品已发完", "今日已处理", "重复领取", "已领取", "已兑换",
    )

    /** 会话离线。 */
    private val OFFLINE_CODES = setOf("I07", "2000")
    private val OFFLINE_KEYWORDS = listOf("离线模式", "登录超时", "请重新登录")

    /** 文案暗示整模块受限。 */
    private val MODULE_WIDE_PATTERNS = listOf(
        Regex("暂时无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋|芝麻信用|蚂蚁森林合种)"),
        Regex("无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋)"),
    )

    private val DAY_PATTERN = Regex("""(\d+)\s*天(?:后|後)?(?:再试|可|才能|后)""")
    private val HOUR_PATTERN = Regex("""(\d+)\s*(?:小时|小時|h)(?:后|後)?(?:再试|可|才能|后)""")
    private val MINUTE_PATTERN = Regex("""(\d+)\s*(?:分钟|分鐘|min)(?:后|後)?(?:再试|可|才能|后)""")

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val HOUR_MS = 60L * 60 * 1000
    private const val MINUTE_MS = 60L * 1000

    /** 解析结果上下限，防脏数据。 */
    private const val MIN_BLOCK_MS = 1L * MINUTE_MS
    private const val MAX_BLOCK_MS = 30L * DAY_MS

    /** 退避阶梯（用于无天数的惩罚）。 */
    private val BACKOFF_LADDER_MS = longArrayOf(
        1 * HOUR_MS,
        2 * HOUR_MS,
        4 * HOUR_MS,
        8 * HOUR_MS,
        24 * HOUR_MS,
    )

    /**
     * 判定一次响应。
     *
     * @param code 服务端返回码（resultCode / code / errCode 等）
     * @param message 服务端文案（resultDesc / memo / desc 等）
     * @param nowMs 当前时间
     * @param priorRiskCount 同小项历史风控次数，用于退避档位
     */
    fun classify(
        code: String,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
        priorRiskCount: Int = 0,
    ): RiskVerdict {
        val safeCode = code.trim()
        val safeMessage = message.trim()

        // 1. 惩罚：优先看返回码，再看文案。
        if (safeCode in PUNISH_CODES || PUNISH_KEYWORDS.any { safeMessage.contains(it) }) {
            val parsed = parsePunishDuration(safeMessage, nowMs)
            val days = if (parsed > 0) {
                ((parsed + DAY_MS - 1) / DAY_MS).toInt()
            } else {
                0
            }
            val until = if (parsed > 0) {
                nowMs + parsed
            } else {
                nowMs + backoffMs(priorRiskCount)
            }
            return RiskVerdict(
                level = RiskLevel.PUNISH,
                code = safeCode,
                message = safeMessage,
                punishUntilMs = until,
                punishDays = if (parsed > 0) days else 0,
                moduleWide = isModuleWide(safeMessage),
            )
        }

        // 2. 验证。
        if (safeCode in VERIFY_CODES || VERIFY_KEYWORDS.any { safeMessage.contains(it, ignoreCase = true) }) {
            return RiskVerdict(RiskLevel.VERIFY, safeCode, safeMessage, moduleWide = isModuleWide(safeMessage))
        }

        // 3. 硬阻断。
        if (HARD_BLOCK_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.HARD_BLOCK, safeCode, safeMessage, moduleWide = isModuleWide(safeMessage))
        }

        // 4. 会话离线。
        if (safeCode in OFFLINE_CODES || OFFLINE_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.OFFLINE, safeCode, safeMessage)
        }

        // 5. 频控。
        if (safeCode in FREQUENCY_CODES || FREQUENCY_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.FREQUENCY, safeCode, safeMessage)
        }

        // 6. 当日额度。
        if (safeCode in DAILY_LIMIT_CODES || DAILY_LIMIT_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.DAILY_LIMIT, safeCode, safeMessage)
        }

        return RiskVerdict(RiskLevel.NORMAL, safeCode, safeMessage)
    }

    /** 从 JSON 响应判定，字段提取与现有 RpcOfflineRisk 保持一致并做兜底。 */
    fun classify(
        response: JSONObject,
        nowMs: Long = System.currentTimeMillis(),
        priorRiskCount: Int = 0,
    ): RiskVerdict {
        val code = extractCode(response)
        val message = extractMessage(response)
        val direct = classify(code, message, nowMs, priorRiskCount)
        if (direct.isRisk) return direct

        // 全局离线包装响应里真实码在源错误字段中。
        val sourceCode = response.optString("offlineSourceCode")
        val sourceMessage = response.optString("offlineSourceMessage")
        if (sourceCode.isNotBlank() || sourceMessage.isNotBlank()) {
            val nested = classify(sourceCode, sourceMessage, nowMs, priorRiskCount)
            if (nested.isRisk) return nested
        }
        val stopObject = response.optJSONObject("_taskFlowStopObject")
        if (stopObject != null) return classify(stopObject, nowMs, priorRiskCount)
        return direct
    }

    /**
     * 解析“请 N 天后再试”类文案。
     *
     * @return 需要屏蔽的毫秒数；无法解析时返回 0（调用方走退避阶梯）。
     */
    fun parsePunishDuration(
        message: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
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

    /** 无天数时的退避时长：1h → 2h → 4h → 8h → 24h。 */
    fun backoffMs(priorRiskCount: Int): Long =
        BACKOFF_LADDER_MS[priorRiskCount.coerceIn(0, BACKOFF_LADDER_MS.size - 1)]

    /** 频控退避：2 → 10 → 30 分钟（沿用原 ForestUtil 的阶梯）。 */
    fun frequencyBackoffMs(priorRiskCount: Int): Long = when (priorRiskCount) {
        0 -> 2 * MINUTE_MS
        1 -> 10 * MINUTE_MS
        else -> 30 * MINUTE_MS
    }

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
     * 判定响应是否代表成功。与现有 ResChecker 的成功口径保持一致，
     * 供本层在接入 ResChecker 前做快速判断。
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
