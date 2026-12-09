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

    /**
     * [LOCAL FEATURE] 本地包装出来的失败文案，不构成服务端风控。
     *
     * `RpcFallbackJsonFactory.build` 会把本地的网络/空响应/会话问题拼成
     * `「…，请稍后再试」` 且 `resultCode=I07`。旧逻辑把这类文案里的 `访问受限`
     * 当成硬阻断，于是**一次**共用查询接口被拒，就会把整个小项按小时冻结。
     */
    private val LOCAL_FAILURE_MARKERS = listOf("请稍后再试", "离线模式")

    /**
     * [LOCAL FEATURE] 本次响应是否是「本地包装的失败」，而非服务端真实信号。
     *
     * `RpcFallbackJsonFactory` 会把网络/空响应拼成 `resultCode=I07` + `…请稍后再试`。
     * 这类响应既不是风控，也不能算作会话失效的证据：真机上网络抖动一次就可能让
     * 多个大项都返回它，若计入证据会把「网络差」误升级成「会话掉线」。
     */
    fun isLocalFailure(
        code: String,
        message: String,
    ): Boolean {
        val safeCode = code.trim().ifBlank { extractCodeFromText(message) }
        if (safeCode != "I07") return false
        return LOCAL_FAILURE_MARKERS.any { message.contains(it) }
    }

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

    /**
     * [LOCAL FEATURE] “重新登录”类会话信号。
     *
     * 与普通离线的区别：会话已失效，光等离线冷却不会自愈，必须等一段时间后重载宿主会话。
     * 只按文案判定：I07/2000 也被离线包装复用，不能仅凭返回码认定会话失效。
     */
    private val RELOGIN_KEYWORDS = listOf("登录超时", "请重新登录", "重新登录")

    /** 是否为“重新登录”类会话信号。 */
    fun isReloginSignal(message: String): Boolean =
        message.isNotBlank() && RELOGIN_KEYWORDS.any { message.contains(it) }

    /** 文案暗示整模块受限。 */
    private val MODULE_WIDE_PATTERNS = listOf(
        Regex("暂时无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋|芝麻信用|蚂蚁森林合种)"),
        Regex("无法使用(蚂蚁森林|芭芭农场|蚂蚁庄园|蚂蚁新村|神奇海洋)"),
    )

    /**
     * [LOCAL FEATURE] 从描述串里回捞返回码。
     *
     * 离线包装会把原始响应拼成 `method=… code=… msg=… reason=…` 丢进描述串，
     * 结构化 code 字段此时是空的。不回捞的话，面板上的风控条目永远没有 code，
     * 用户拿到“来源”也无从判断到底是被限流、验证还是会话失效。
     */
    private val CODE_IN_TEXT_PATTERN = Regex("""(?:^|\s)code=([^\s|,;]+)""")

    fun extractCodeFromText(text: String): String =
        CODE_IN_TEXT_PATTERN.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    /** [LOCAL FEATURE] 从描述串里回捞 RPC 方法名，作为可归因的“来源”。 */
    private val METHOD_IN_TEXT_PATTERN = Regex("""(?:^|\s)(?:method|rpc)=([^\s|,;]+)""")

    fun extractMethodFromText(text: String): String =
        METHOD_IN_TEXT_PATTERN.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    private val DAY_PATTERN = Regex("""(\d+)\s*天(?:后|後)?(?:再试|可|才能|后)""")
    private val HOUR_PATTERN = Regex("""(\d+)\s*(?:小时|小時|h)(?:后|後)?(?:再试|可|才能|后)""")
    private val MINUTE_PATTERN = Regex("""(\d+)\s*(?:分钟|分鐘|min)(?:后|後)?(?:再试|可|才能|后)""")

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val HOUR_MS = 60L * 60 * 1000
    private const val MINUTE_MS = 60L * 1000

    /** 解析结果上下限，防脏数据。 */
    private const val MIN_BLOCK_MS = 1L * MINUTE_MS
    private const val MAX_BLOCK_MS = 30L * DAY_MS

    /**
     * 退避阶梯（用于无天数的惩罚）。
     *
     * [LOCAL FEATURE] 阶梯必须按「一轮任务的分钟级尺度」设计，不能按小时。
     * 真机 12-08 证据：`AntForest/collectEnergy` 一次 HARD_BLOCK 就被屏蔽 8 小时 48 分，
     * 当天森林 78 个小项完成数停在 0；`battleForFriends`、`enableGameCenter` 同样被按小时冻结。
     * 这些信号绝大多数是**共用查询接口**被限流（`queryCombineBiz`、`queryPropList`…），
     * 等几分钟就能恢复，按小时屏蔽直接把整天任务停掉——完成量必然比老版本少。
     * 现在改为 5→10→20→40→60 分钟，仍能对反复命中的小项逐级拉长，但不会停摆整日。
     */
    private val BACKOFF_LADDER_MS = longArrayOf(
        5 * MINUTE_MS,
        10 * MINUTE_MS,
        20 * MINUTE_MS,
        40 * MINUTE_MS,
        60 * MINUTE_MS,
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
        // [LOCAL FEATURE] 部分调用点只能拿到拼好的描述串（如离线包装里的
        // `method=xxx code=2000 msg=登录超时`），结构化 code 为空。
        // 这里从文案里回捞一次，否则风控命中的码会一直是空，面板无法给出精确归因。
        val safeCode = code.trim().ifBlank { extractCodeFromText(message) }
        val safeMessage = message.trim()
        // [LOCAL FEATURE] 本地包装的失败文案只表示“这次没发出去/没拿到”，
        // 不能升级成服务端惩罚或硬阻断：真机 12-08 有小项因此被冻结 8 小时 48 分。
        val localFailure = safeCode == "I07" && LOCAL_FAILURE_MARKERS.any { safeMessage.contains(it) }

        // 1. 惩罚：优先看返回码，再看文案。
        if (!localFailure && (safeCode in PUNISH_CODES || PUNISH_KEYWORDS.any { safeMessage.contains(it) })) {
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

        // 2. 会话离线必须排在验证/硬阻断之前。
        // [LOCAL FEATURE] 真机日志里出现过 `code=2000 msg=登录超时，请重新登录。 reason=访问受限`：
        // 会话已失效，等待和重试都不会自愈，唯一恢复路径是重载会话。
        // 若让硬阻断关键词先行命中，就会被判成 HARD_BLOCK，从而既不进入全局离线、
        // 又因为共用接口无法归因到单个小项而彻底不处理，请求持续被拒绝。
        if (safeCode in OFFLINE_CODES || OFFLINE_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.OFFLINE, safeCode, safeMessage)
        }

        // 3. 验证。
        if (safeCode in VERIFY_CODES || VERIFY_KEYWORDS.any { safeMessage.contains(it, ignoreCase = true) }) {
            return RiskVerdict(RiskLevel.VERIFY, safeCode, safeMessage, moduleWide = isModuleWide(safeMessage))
        }

        // 4. 硬阻断。
        if (!localFailure && HARD_BLOCK_KEYWORDS.any { safeMessage.contains(it) }) {
            return RiskVerdict(RiskLevel.HARD_BLOCK, safeCode, safeMessage, moduleWide = isModuleWide(safeMessage))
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
