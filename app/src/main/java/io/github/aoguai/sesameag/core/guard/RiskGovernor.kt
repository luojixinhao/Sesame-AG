package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKey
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

    @Volatile
    private var offlineSink: OfflineSink? = null

    /** 通知回调（状态栏提醒），由外层注入。 */
    @Volatile
    private var alertSink: ((title: String, message: String) -> Unit)? = null

    fun install(
        offlineSink: OfflineSink?,
        alertSink: ((String, String) -> Unit)?,
    ) {
        this.offlineSink = offlineSink
        this.alertSink = alertSink
    }

    /**
     * 处理一次响应。
     *
     * @param source 来源描述（RPC 方法名或调用栈摘要）
     * @param response 原始响应
     * @param fallbackModel 已知大项代码
     * @return 判定结果，便于调用方决定是否终止当前流程
     */
    @JvmStatic
    fun onResponse(
        source: String,
        response: org.json.JSONObject,
        fallbackModel: String? = null,
    ): RiskVerdict {
        val key = ItemContext.resolve(fallbackModel)
        val priorRiskCount = key?.let { ItemStateStore.recordOf(it)?.riskCount?.toInt() } ?: 0
        val verdict = RiskSignal.classify(response, priorRiskCount = priorRiskCount)
        if (!verdict.isRisk) return verdict
        handle(source, key, verdict)
        return verdict
    }

    /** 直接按码/文案处理（无 JSON 时使用）。 */
    @JvmStatic
    fun onSignal(
        source: String,
        code: String,
        message: String,
        fallbackModel: String? = null,
    ): RiskVerdict {
        val key = ItemContext.resolve(fallbackModel)
        val priorRiskCount = key?.let { ItemStateStore.recordOf(it)?.riskCount?.toInt() } ?: 0
        val verdict = RiskSignal.classify(code, message, priorRiskCount = priorRiskCount)
        if (!verdict.isRisk) return verdict
        handle(source, key, verdict)
        return verdict
    }

    private fun handle(
        source: String,
        key: ItemKey?,
        verdict: RiskVerdict,
    ) {
        val now = System.currentTimeMillis()
        val target = key ?: run {
            // 无归属：只记日志，不屏蔽任何东西。
            Log.error(TAG, "命中风控但无法归因 | ${verdict.level} code=${verdict.code} | $source")
            return
        }

        val error = ItemError(
            atMs = now,
            level = verdict.level.name,
            code = verdict.code,
            message = verdict.message.take(300),
            rpc = source.take(200),
            source = source.take(200),
        )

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
                    ItemStateStore.recordOf(target)?.riskCount?.toInt() ?: 0,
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
            RiskLevel.OFFLINE,
            -> {
                ItemStateStore.block(
                    key = target,
                    untilMs = 0L,
                    reason = verdict.code.ifBlank { verdict.level.name },
                    source = source,
                    error = error,
                )
                enterGlobalOffline(source, verdict)
            }

            RiskLevel.NORMAL -> Unit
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
    }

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
        Log.error(TAG, "命中风控/验证，进入离线 | $detail")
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
