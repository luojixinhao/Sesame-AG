package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.config.RiskModeRuntime
import io.github.aoguai.sesameag.core.config.RiskProfiles
import io.github.aoguai.sesameag.core.state.ItemError
import io.github.aoguai.sesameag.core.state.ItemRunState
import io.github.aoguai.sesameag.core.state.ItemStateStore
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TimeUtil

/**
 * [LOCAL FEATURE] 风控治理。
 *
 * 与旧 `RiskItemSuspender` 的根本区别：
 * - **不修改配置**。旧实现命中后 `field.setConfigValue("false")`，会把运行时屏蔽写进用户配置；
 *   这里只写 `lxself-state.json`，设置页的开关永远等于用户自己的选择。
 * - **按文案定时长**。旧实现固定 24 小时，遇到“请 5 天后再试”第 2 天就会再撞一次。
 * - **范围最小**。只屏蔽触发的小项；服务端如果暗示整模块受限，仅记录提示给 dashboard。
 */
object RiskGovernor {
    private const val TAG = "风控治理"

    /** 离线入口，由现有 ApplicationHookConstants 提供；保持解耦便于测试替换。 */
    interface OfflineSink {
        fun isOffline(): Boolean

        fun enterOffline(
            cooldownMs: Long,
            reason: String,
            detail: String,
        )
    }

    /**
     * [LOCAL FEATURE] 判定「会话真的掉线」所需的证据。
     *
     * 真机 12-08 Note11 证据：`com.alipay.antfarm.orchardIndex` 单独返回
     * `code=2000 登录超时，请重新登录`，而同一轮里金豆夺宝刚刚正常完成——
     * 说明这是**单个接口**被拒，不是整机会话失效。旧实现把单个 2000 直接升级成全局离线，
     * 于是每轮只跑到农场就被 `stopAllTask` 打断，全天 `成功 0 / 失败 1 / 中断 2`。
     *
     * 现在只有「窗口内多个不同大项都报会话失效」才升级全局离线；
     * 单个大项的信号按小项退避处理，并主动重登，其余任务继续。
     *
     * 证据窗口与所需大项数由 [RiskProfiles] 提供，不再写死在这里。
     */
    private const val MINUTE_MS = 60_000L

    @Volatile
    private var offlineSink: OfflineSink? = null

    /** 通知回调（状态栏提醒），由外层注入。 */
    @Volatile
    private var alertSink: ((title: String, message: String) -> Unit)? = null

    /** 真正触发重新登录的回调；由外层注入，冷却期内也允许调用（内部自带限频）。 */
    @Volatile
    private var reloginSink: (() -> Unit)? = null

    private val sessionEvidence = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun install(
        offlineSink: OfflineSink?,
        alertSink: ((String, String) -> Unit)?,
        reloginSink: (() -> Unit)? = null,
    ) {
        this.offlineSink = offlineSink
        this.alertSink = alertSink
        this.reloginSink = reloginSink
    }

    /** 会话恢复后清空证据，避免上一次的命中把下一次也带进全局离线。 */
    @JvmStatic
    fun clearSessionEvidence() {
        sessionEvidence.clear()
    }

    /** 记录一个大项的会话失效，返回窗口内命中的不同大项数量。 */
    private fun noteSessionEvidence(
        model: String,
        now: Long,
        windowMs: Long,
    ): Int = synchronized(sessionEvidence) {
        sessionEvidence.entries.removeAll { now - it.value > windowMs }
        sessionEvidence[model.ifBlank { "unknown" }] = now
        sessionEvidence.size
    }

    /**
     * 处理一次响应。
     *
     * @param source 来源描述（RPC 方法名或调用栈摘要）
     * @param response 原始响应
     * @param fallbackModel 已知大项代码
     * @param attribution 请求发起时捕获的小项归因（共享接口定位的关键）
     * @return 判定结果，便于调用方决定是否终止当前流程
     */
    @JvmStatic
    @JvmOverloads
    fun onResponse(
        source: String,
        response: org.json.JSONObject,
        fallbackModel: String? = null,
        attribution: ItemKey? = null,
    ): RiskVerdict {
        val key = ItemContext.resolve(fallbackModel)
        val priorRiskCount = riskTargetOf(key, attribution)
            ?.let { ItemStateStore.recordOf(it)?.recentRiskCount()?.toInt() } ?: 0
        val verdict = RiskSignal.classify(response, priorRiskCount = priorRiskCount)
        if (!verdict.isRisk) return verdict
        return handle(source, key, verdict, attribution)
    }

    /** 直接按码/文案处理（无 JSON 时使用）。 */
    @JvmStatic
    @JvmOverloads
    fun onSignal(
        source: String,
        code: String,
        message: String,
        fallbackModel: String? = null,
        attribution: ItemKey? = null,
    ): RiskVerdict {
        val key = ItemContext.resolve(fallbackModel)
        val priorRiskCount = riskTargetOf(key, attribution)
            ?.let { ItemStateStore.recordOf(it)?.recentRiskCount()?.toInt() } ?: 0
        val verdict = RiskSignal.classify(code, message, priorRiskCount = priorRiskCount)
        if (!verdict.isRisk) return verdict
        return handle(source, key, verdict, attribution)
    }

    /** 能精确到小项时才用于查历史风控次数；大项级不算。 */
    private fun riskTargetOf(
        key: ItemKey?,
        attribution: ItemKey?,
    ): ItemKey? = attribution?.takeUnless { it.isModelLevel }
        ?: key?.takeUnless { it.isModelLevel }

    /** 处理一次已判级的信号，返回回填了「是否升级全局离线」的判定。 */
    private fun handle(
        source: String,
        key: ItemKey?,
        verdict: RiskVerdict,
        attribution: ItemKey? = null,
    ): RiskVerdict {
        val now = System.currentTimeMillis()
        // [LOCAL FEATURE] 只屏蔽确实定位到的小项。
        // 大项级 key 表示"只知道是哪个模块、不知道是哪个功能"，此时屏蔽会连带停掉同模块其它功能，
        // 与"命中项停掉、其余任务继续"冲突。
        // 优先用请求发起时捕获的归因：共享查询接口在响应阶段已无法从方法名/调用栈反查，
        // 只有请求线程上的归因才能把它对到真正发起该请求的小项。
        val target = attribution?.takeUnless { it.isModelLevel }
            ?: key?.takeUnless { it.isModelLevel }
            ?: io.github.aoguai.sesameag.util.RiskItemSuspender.resolveItemKey(source)

        // [LOCAL FEATURE] 会话级信号（登录超时 / 2000 / I07）不再一律全局离线。
        //
        // 真机 12-08 Note11：`orchardIndex` 单个接口返回 `2000 登录超时`，而同一轮里
        // 金豆夺宝刚刚正常完成——这不是整机会话失效。旧实现直接 `stopAllTask`，
        // 每轮只跑到农场就被打断，全天停在「成功 0 / 失败 1 / 中断 2」，一个业务小项都没做成。
        //
        // 现在的判定：
        // - 先在大项窗口内收集证据：同一大项的单次 2000 只按小项退避 + 主动重登，其余任务继续；
        // - 窗口内多个不同大项都报会话失效，才说明宿主会话真的掉了，升级为全局离线等重载。
        if (verdict.level == RiskLevel.OFFLINE) {
            // [LOCAL FEATURE] 已处于离线时，所有请求都会被本地包装成 `I07/离线模式`。
            // 那只是我们自己的离线态回声，不是新证据：既不能计入证据，也不能再去屏蔽小项，
            // 否则一次全局离线会把所有碰到的小项全部按“会话超时”屏蔽一遍。
            val alreadyOffline = runCatching { offlineSink?.isOffline() == true }.getOrDefault(false)
            if (alreadyOffline) return verdict
            // [LOCAL FEATURE] 本地包装的 I07（网络/空响应，文案带「请稍后再试」）不是服务端信号：
            // 网络抖动时多个大项会同时返回它，若计入证据会把「网不好」误升级成「会话掉线」。
            if (RiskSignal.isLocalFailure(verdict.code, verdict.message)) {
                Log.record(
                    TAG,
                    "本地失败（非会话失效），不进入离线、不屏蔽 | $source | ${verdict.message.take(120)}",
                )
                return verdict
            }
            // 会话证据按「请求发起时所在大项」累计，比按共享接口名反查更准确。
            val model = target?.model
                ?: attribution?.model?.takeIf { it.isNotBlank() }
                ?: key?.model?.takeIf { it.isNotBlank() }
                ?: io.github.aoguai.sesameag.core.catalog.ItemCatalog.matchByToken(source)?.model.orEmpty()
            val profile = RiskModeRuntime.profile()
            val evidence = noteSessionEvidence(
                model = model,
                now = now,
                windowMs = profile.sessionEvidenceWindowMinutes * MINUTE_MS,
            )
            // 先尝试真实重登：冷却期内干等不会自愈，旧版本正是靠这条广播把登录态拉回来。
            runCatching { reloginSink?.invoke() }
                .onFailure { Log.printStackTrace(TAG, "触发重新登录失败", it) }
            if (evidence >= profile.sessionEvidenceModels) {
                target?.let { ItemStateStore.addError(it, errorOf(now, source, verdict)) }
                enterGlobalOffline(source, verdict)
                return verdict.copy(offlineEscalated = true)
            }
            if (target == null) {
                Log.error(
                    TAG,
                    "会话失效信号（单个大项），未升级为全局离线 | $source code=${verdict.code} | " +
                        "msg=${verdict.message.take(120)}",
                )
                // [LOCAL FEATURE] 会话级信号不再写「未归因风控」：
                // 共享查询接口（queryHomePage/enterFarm 等）本来就无法精确到小项，
                // 单个 2000 只代表该接口被拒、不代表具体功能受限，且重登已在这里触发。
                // 记进面板只会让同一类登录超时刷出一整屏无法处理的告警。
                return verdict
            }
            // 落到具体的那个小项上退避，不拖停其它大项。
            val backoffMs = RiskSignal.backoffMs(
                ItemStateStore.recordOf(target)?.recentRiskCount()?.toInt() ?: 0,
            )
            ItemStateStore.block(
                key = target,
                untilMs = now + backoffMs,
                reason = verdict.code.ifBlank { "session_timeout" },
                source = source,
                error = errorOf(now, source, verdict),
            )
            val untilText = TimeUtil.getCommonDate(now + backoffMs)
            Log.record(
                TAG,
                "会话失效（仅命中「${displayName(target)}」）[$target]，已屏蔽至 $untilText，" +
                    "其余任务继续 | code=${verdict.code} | ${verdict.message.take(120)}",
            )
            if (!target.isModelLevel) {
                runCatching { ItemStateStore.setRotationStartModel(target.model) }
                    .onFailure { Log.printStackTrace(TAG, "写入循环游标失败", it) }
            }
            return verdict
        }

        if (target == null) {
            Log.error(
                TAG,
                "命中风控但无法归因到具体小项，本次不屏蔽 | ${verdict.level} code=${verdict.code} | $source",
            )
            // [LOCAL FEATURE] 不停任何东西，但必须让 dashboard 醒目提示，
            // 否则用户只会看到"一切正常"，实际同类请求一直被服务端拒绝。
            runCatching {
                ItemStateStore.noteUnattributedRisk(
                    level = verdict.level.name,
                    code = verdict.code,
                    message = verdict.message,
                    source = source,
                )
            }.onFailure { Log.printStackTrace(TAG, "记录未归因风控失败", it) }
            return verdict
        }
        val error = errorOf(now, source, verdict)

        when (verdict.level) {
            RiskLevel.PUNISH -> {
                ItemStateStore.block(
                    key = target,
                    untilMs = verdict.punishUntilMs,
                    reason = verdict.code.ifBlank { "punish_backoff" },
                    days = verdict.punishDays,
                    source = source,
                    error = error,
                )
                val untilText = TimeUtil.getCommonDate(verdict.punishUntilMs)
                val scopeText = if (verdict.punishDays > 0) "${verdict.punishDays}天" else "退避"
                Log.record(
                    TAG,
                    "服务端惩罚，已屏蔽「${displayName(target)}」[$target] $scopeText（至 $untilText）| " +
                        "code=${verdict.code} | ${verdict.message.take(120)}",
                )
                alertSink?.invoke("功能被服务端限制", "${displayName(target)} 已暂停 $scopeText（至 $untilText）")
            }

            RiskLevel.FREQUENCY -> {
                val backoff = RiskSignal.frequencyBackoffMs(
                    ItemStateStore.recordOf(target)?.recentRiskCount()?.toInt() ?: 0,
                )
                ItemStateStore.pause(
                    key = target,
                    untilMs = now + backoff,
                    reason = verdict.code.ifBlank { "frequency" },
                )
                ItemStateStore.addError(target, error)
                Log.record(
                    TAG,
                    "频率限制，暂停「${displayName(target)}」[$target] ${backoff / 60_000}分钟 | code=${verdict.code}",
                )
            }

            RiskLevel.DAILY_LIMIT -> {
                ItemStateStore.markDoneToday(target)
                ItemStateStore.addError(target, error)
                Log.record(TAG, "额度耗尽，今日停止「${displayName(target)}」[$target] | code=${verdict.code}")
            }

            RiskLevel.VERIFY,
            RiskLevel.HARD_BLOCK,
            -> {
                // [LOCAL FEATURE] 验证/硬阻断只屏蔽命中的小项，不再拖停整个工作流。
                // 用户要求：所有任务都要跑，命中风控的项停掉，其余继续。
                // 时长走“近期风控”决定的阶梯（均衡默认 5→10→20→40→60 分钟）。
                val backoffMs = RiskSignal.backoffMs(
                    ItemStateStore.recordOf(target)?.recentRiskCount()?.toInt() ?: 0,
                )
                ItemStateStore.block(
                    key = target,
                    untilMs = now + backoffMs,
                    reason = verdict.code.ifBlank { verdict.level.name },
                    source = source,
                    error = error,
                )
                val untilText = TimeUtil.getCommonDate(now + backoffMs)
                Log.record(
                    TAG,
                    "命中${verdict.level}，已屏蔽「${displayName(target)}」[$target]（至 $untilText），" +
                        "其余任务继续 | code=${verdict.code} | ${verdict.message.take(120)}",
                )
                alertSink?.invoke(
                    "功能被服务端限制",
                    "${displayName(target)} 已暂停至 $untilText，其它任务继续执行",
                )
            }

            RiskLevel.OFFLINE -> Unit

            RiskLevel.NORMAL -> Unit
        }

        // [LOCAL FEATURE] 循环继续：命中的小项已屏蔽，下一个执行轮次从下一大项起跑，
        // 不再把时间耗在确定被拒的模块上。
        if (!target.isModelLevel) {
            runCatching { ItemStateStore.setRotationStartModel(target.model) }
                .onFailure { Log.printStackTrace(TAG, "写入循环游标失败", it) }
        }

        // 服务端暗示整模块受限：只给 dashboard 提示，不改配置。
        if (verdict.moduleWide && !target.isModelLevel) {
            val hint = verdict.message.take(200)
            ItemStateStore.noteModuleRiskHint(target.model, hint)
            Log.record(
                TAG,
                "服务端提示整个「${ItemCatalog.major(target.model)?.name ?: target.model}」受限：" +
                    "$hint（仅提示，未修改配置）",
            )
        }
        return verdict
    }

    private fun errorOf(
        now: Long,
        source: String,
        verdict: RiskVerdict,
    ): ItemError = ItemError(
        atMs = now,
        level = verdict.level.name,
        code = verdict.code,
        message = verdict.message.take(300),
        rpc = source.take(200),
        source = source.take(200),
    )

    private fun enterGlobalOffline(
        source: String,
        verdict: RiskVerdict,
    ) {
        val sink = offlineSink ?: return
        if (sink.isOffline()) return
        val detail = buildString {
            append(source)
            if (verdict.code.isNotBlank()) append(" code=").append(verdict.code)
            if (verdict.message.isNotBlank()) append(" msg=").append(verdict.message.take(200))
        }
        // detail 里带“登录超时/请重新登录”时，enterOffline 会自动切到 relogin 冷却，
        // 到期后重载配置恢复，而不是一直等用户手动回到目标应用。
        Log.error(TAG, "会话失效，进入离线等待重新登录 | $detail")
        sink.enterOffline(0L, "auth_like", detail)
    }

    /** 当前是否被屏蔽/暂停（供 ModelTask 判断是否跳过）。 */
    @JvmStatic
    fun isHolding(
        key: ItemKey,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val state = ItemStateStore.recordOf(key) ?: return false
        if (state.isHolding(nowMs)) return true
        // 大项级屏蔽：大项级键命中时，整个大项都跳过。
        if (!key.isModelLevel) {
            val modelState = ItemStateStore.recordOf(ItemKey.model(key.model)) ?: return false
            if (modelState.isHolding(nowMs)) return true
        }
        return false
    }

    /** 当前屏蔽原因，供日志与 dashboard 展示。 */
    @JvmStatic
    fun holdingReason(
        key: ItemKey,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        ItemStateStore.recordOf(key)?.let { state ->
            if (state.blockedUntilMs > nowMs) {
                return "屏蔽至 ${TimeUtil.getCommonDate(state.blockedUntilMs)}（${state.blockReason}）"
            }
            if (state.pausedUntilMs > nowMs) {
                return "暂停至 ${TimeUtil.getCommonDate(state.pausedUntilMs)}（${state.pauseReason}）"
            }
        }
        return null
    }

    /** 到期清理，建议在每轮任务开始时调用。 */
    @JvmStatic
    fun purgeExpired() {
        ItemStateStore.purgeExpired()
    }

    private fun displayName(key: ItemKey): String =
        ItemCatalog.item(key)?.name ?: key.toString()
}
