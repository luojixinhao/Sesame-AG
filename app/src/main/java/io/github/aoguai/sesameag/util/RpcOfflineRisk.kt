package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.core.guard.ErrorContext
import io.github.aoguai.sesameag.core.guard.ErrorKind
import io.github.aoguai.sesameag.core.guard.ErrorOrigin
import io.github.aoguai.sesameag.core.guard.ErrorPolicy
import io.github.aoguai.sesameag.core.guard.RiskGovernor
import org.json.JSONObject

/**
 * [LOCAL FEATURE] RPC 风控入口。
 *
 * 码表已统一到 [ErrorPolicy]；本类只回答“是否值得交给 RiskGovernor”和
 * “是否本轮的硬阻断”，不再维护自己的码集合。
 */
object RpcOfflineRisk {
    private const val TAG = "风控"
    private const val XLIGHT_TRAFFIC_RESTRICTION_CODE = "217"
    private const val XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE = "61002"

    /** 需要交给 RiskGovernor 的语义。 */
    private val GATE_KINDS = setOf(
        ErrorKind.PUNISH,
        ErrorKind.VERIFY,
        ErrorKind.HARD_BLOCK,
        ErrorKind.RATE_LIMIT,
        ErrorKind.SESSION_LOST,
    )

    /**
     * 只用于本次真实响应；I07 的历史源错误不能归因到当前 RPC。
     * 1009/需要验证属于 VERIFY，不再按“今日硬阻塞”处理。
     */
    fun isHardBlocked(jsonObject: JSONObject): Boolean {
        if (jsonObject.optBoolean("success", false) || jsonObject.optBoolean("isSuccess", false)) return false
        val decision = ErrorPolicy.classify(
            extractCode(jsonObject),
            extractMessage(jsonObject),
            ErrorContext(
                origin = if (jsonObject.has("error") && !jsonObject.has("resultCode")) {
                    ErrorOrigin.HOST_RPC
                } else {
                    ErrorOrigin.SERVER_BUSINESS
                },
                sspErrorCode = jsonObject.optString("sspErrorCode").takeIf { it.isNotBlank() },
            ),
        )
        return decision.kind == ErrorKind.HARD_BLOCK
    }

    fun hasRiskKeyword(message: String): Boolean =
        message.isNotBlank() &&
            ErrorPolicy.classify("", message).kind in GATE_KINDS

    fun isOfflineRisk(
        code: String,
        message: String,
    ): Boolean {
        val normalizedCode = code.trim()
        val normalizedMessage = message.trim()
        if (normalizedCode == "I07" || normalizedMessage.contains("离线模式")) return false
        return ErrorPolicy.classify(normalizedCode, normalizedMessage).kind in GATE_KINDS
    }

    fun isOfflineRisk(jsonObject: JSONObject): Boolean {
        if (isOfflineRisk(extractCode(jsonObject), extractMessage(jsonObject))) return true
        // RPC 触发全局离线后，任务层收到的是 I07 包装响应；真实风控码保存在源错误字段中。
        val sourceCode = jsonObject.optString("offlineSourceCode")
        val sourceMessage = jsonObject.optString("offlineSourceMessage")
        if (sourceCode.isNotBlank() && isOfflineRisk(sourceCode, sourceMessage)) return true
        val stopObject = jsonObject.optJSONObject("_taskFlowStopObject")
        return stopObject != null && isOfflineRisk(stopObject)
    }

    fun isAdTrafficRisk(jsonObject: JSONObject): Boolean =
        sequenceOf(jsonObject, jsonObject.optJSONObject("resData"))
            .filterNotNull()
            .any { response ->
                response.optString("retCode") == XLIGHT_TRAFFIC_RESTRICTION_CODE &&
                    response.optString("sspErrorCode") == XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE
            }

    fun enterOfflineIfNeeded(
        source: String,
        code: String,
        message: String,
    ): Boolean {
        if (!isOfflineRisk(code, message)) return false
        // 是否升级为全局离线由 RiskGovernor 内部按证据判定并自行落状态。
        // [LOCAL FEATURE] 业务层调用点仍在自己的线程上，这里捕获的归因能精确定位到小项。
        runCatching {
            RiskGovernor.onSignal(
                source,
                code,
                message,
                attribution = io.github.aoguai.sesameag.core.guard.ItemContext.captureForRpc(),
            )
        }.onFailure { Log.printStackTrace(TAG, "风控治理失败", it) }
        return true
    }

    fun enterOfflineIfNeeded(
        source: String,
        jsonObject: JSONObject,
    ): Boolean {
        if (enterOfflineIfNeeded(source, extractCode(jsonObject), extractMessage(jsonObject))) {
            return true
        }
        val stopObject = jsonObject.optJSONObject("_taskFlowStopObject") ?: return false
        return enterOfflineIfNeeded(source, stopObject)
    }

    fun extractCode(jsonObject: JSONObject): String =
        sequenceOf(
            jsonObject.opt("resultCode")?.toString(),
            jsonObject.opt("errorCode")?.toString(),
            jsonObject.opt("error")?.toString(),
            jsonObject.opt("errorTip")?.toString(),
            jsonObject.opt("code")?.toString(),
            jsonObject.opt("retCode")?.toString(),
            jsonObject.opt("sspErrorCode")?.toString(),
            jsonObject.opt("errCode")?.toString(),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

    fun extractMessage(jsonObject: JSONObject): String =
        sequenceOf(
            jsonObject.optString("resultDesc"),
            jsonObject.optString("resultView"),
            jsonObject.optString("memo"),
            jsonObject.optString("desc"),
            jsonObject.optString("errorMessage"),
            jsonObject.optString("errorMsg"),
            jsonObject.optString("sspErrorMsg"),
            jsonObject.optString("message"),
        ).filter { it.isNotBlank() }
            .joinToString(" | ")
}
