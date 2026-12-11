package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField

/**
 * [LOCAL FEATURE] 风控来源归因。
 *
 * 这里只保留「RPC 方法名 / 调用栈 → 具体小项」的解析能力，供 [io.github.aoguai.sesameag.core.guard.RiskGovernor]
 * 精确屏蔽命中项。
 *
 * 旧实现的屏蔽记录（`riskItemSuspendRecords`，默认 24 小时，且会写配置）已整体移除：
 * 时长统一由 [io.github.aoguai.sesameag.core.guard.RiskSignal] 的分钟级阶梯决定，
 * 屏蔽状态统一落在 `lxself-state.json`。真机 12-08 Note11 证据：旧路径把一次 1009
 * 记成 17 小时，RiskGovernor 算出的 5→60 分钟退避被覆盖，命中一次就停一整天。
 */
object RiskItemSuspender {
    private const val TAG = "风控屏蔽"

    /**
     * 少数命名不一致的来源显式登记，优先级高于自动推断。
     *
     * [LOCAL FEATURE] 只登记「来源 → 唯一小项」的确定映射：
     * 共享查询接口（queryHomePage/enterFarm/queryPropList 等）会被多个功能复用，
     * 不能在这里猜一个小项，否则风控会屏蔽错误的功能。
     */
    private val explicitTargets = listOf(
        "AntMember.goldTicket.consume" to "AntMember|enableGoldTicketConsume",
        "com.alipay.neverland.biz.rpc.queryItemList" to "AntSports|sportsEnergyExchange",
        "com.alipay.mcaplatformunit.common.mobile.service.GreenFinanceUserInteractionQueryService.queryRankingList" to
            "GreenFinance|greenFinancePointFriend",
        "com.alipay.antfarm.queryExpiredAchievementsInfoV2" to "AntFarm|useDollTool",
        "alipay.antforest.forest.h5.queryAnimalAndPiece" to "AntForestPatrol|combineAnimalPiece",
        "alipay.antforest.forest.h5.fillUserRobFlag" to "AntForest|batchRobEnergy",
    ).sortedByDescending { it.first.length }

    /** RPC 方法名/包名片段 → 模型，用于风控归因；命中后优先匹配具体小项。 */
    private val rpcModelHints = listOf(
        "sportshealth" to "AntSports",
        "sportshome" to "AntSports",
        "antfarm" to "AntFarm",
        "antforest" to "AntForest",
        "antorchard" to "AntOrchard",
        "antocean" to "AntOcean",
        "antdodo" to "AntDodo",
        "alipaymember" to "AntMember",
        "mcaplatformunit" to "GreenFinance",
        "greenfinance" to "GreenFinance",
        "antstall" to "AntStall",
        "mybank" to "MyBankWelfare",
        "youth" to "YouthPrivilege",
        "sesamecredit" to "AntSesameCredit",
        "zhima" to "AntSesameCredit",
    ).sortedByDescending { it.first.length }

    private fun normalized(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9\u4e00-\u9fa5]"), "")

    private fun fieldToken(fieldCode: String): String =
        normalized(fieldCode.removePrefix("enable"))

    private fun matchFieldByText(
        modelCode: String,
        haystack: String,
    ): Pair<String, String>? {
        val config = Model.getModelConfigMap()[modelCode] ?: return null
        var best: Pair<String, String>? = null
        for ((fieldCode, field) in config.fields) {
            if (fieldCode == "enable" || field !is BooleanModelField) continue
            val token = fieldToken(fieldCode)
            if (token.length < 4 || !haystack.contains(token)) continue
            val bestToken = best?.second?.let(::fieldToken).orEmpty()
            if (token.length > bestToken.length) best = modelCode to fieldCode
        }
        return best
    }

    /** 由 RPC 方法名/包名或模块名推断模型；用于把风控锁定到具体模块。 */
    private fun resolveModel(source: String): String? {
        val configs = Model.getModelConfigMap()
        val haystack = normalized(source)
        rpcModelHints.firstOrNull { haystack.contains(it.first) }?.second
            ?.takeIf { configs.containsKey(it) }
            ?.let { return it }
        configs.values.firstOrNull { config ->
            val name = config.name.trim()
            name.isNotEmpty() && (source.contains(name) || name.contains(source))
        }?.let { return it.code }
        return null
    }

    /** 来源形如 `AntMember.goldTicket.consumeSubmit` 或 RPC 方法名，据此推断命中的配置小项。 */
    private fun resolveTarget(source: String): Pair<String, String>? {
        explicitTargets.firstOrNull { source.startsWith(it.first, ignoreCase = true) }
            ?.let { return it.second.split('|').let { parts -> parts[0] to parts[1] } }

        resolveModel(source)?.let { modelCode ->
            matchFieldByText(modelCode, normalized(source))?.let { return it }
            Thread.currentThread().stackTrace.forEach { frame ->
                matchFieldByText(modelCode, normalized(frame.methodName))?.let { return it }
            }
            // [LOCAL FEATURE] 无法定位到具体小项时不再回退屏蔽模块总开关：
            // 那会让一个功能的失败拖停整个模块，用户要求只停命中项、其余任务继续。
        }

        // 来源只有模块 TAG 时，用调用栈中的方法名定位具体小项，避免误伤整个模块。
        val modelCodes = Model.getModelConfigMap().keys
        Thread.currentThread().stackTrace.forEach { frame ->
            val haystack = normalized(frame.methodName)
            if (haystack.isBlank()) return@forEach
            val matched = modelCodes.firstNotNullOfOrNull { code -> matchFieldByText(code, haystack) }
            if (matched != null) return matched
        }
        return null
    }

    /**
     * [LOCAL FEATURE] 把来源精确解析成小项键，供风控治理统一屏蔽。
     *
     * 返回 null 表示无法定位到具体小项（调用方应放弃屏蔽，避免连坐整个模块）。
     */
    fun resolveItemKey(source: String): io.github.aoguai.sesameag.core.catalog.ItemKey? {
        // [LOCAL FEATURE] 先用目录里显式登记的 rpcHints 精确匹配：
        // 共用查询接口（如 `alipay.antforest.forest.h5.queryCombineBiz`）在方法名里
        // 看不出具体小项，只有 rpcHints 才能把它对上号。
        io.github.aoguai.sesameag.core.catalog.ItemCatalog
            .matchByToken(source)
            ?.takeUnless { it.isModelLevel }
            ?.let { return it }

        val (modelCode, fieldCode) = resolveTarget(source) ?: return null
        // 大项总开关不是"具体小项"，屏蔽它等于停整个模块。
        if (fieldCode == "enable") return null
        return io.github.aoguai.sesameag.core.catalog.ItemKey(modelCode, fieldCode)
    }
}
