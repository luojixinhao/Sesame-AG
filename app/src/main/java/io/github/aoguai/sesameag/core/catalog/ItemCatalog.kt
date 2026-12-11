package io.github.aoguai.sesameag.core.catalog

import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.ModelField
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.task.ModelTask
import java.util.concurrent.ConcurrentHashMap

/**
 * [LOCAL FEATURE] 大项/小项目录。
 *
 * 数据来源是运行时模型注册表 [Model.getModelConfigMap]，所以目录永远与实际配置字段一致，
 * 不需要维护一份独立清单。策略来自 [ItemPolicies]，未登记的小项走默认策略。
 *
 * 目录提供三件事：
 * 1. 大项/小项枚举（供执行计划、统计、dashboard 使用）；
 * 2. 小项元信息（名称、类型、策略）；
 * 3. 归因反查（调用栈 / RPC 方法名 → 小项），供风控使用。
 */
object ItemCatalog {

    /** 一个大项及其小项。 */
    data class Major(
        val code: String,
        val name: String,
        val policy: MajorPolicy,
        val items: List<Item>,
    ) {
        val switchItems: List<Item> get() = items.filter { it.policy.kind.isSwitch }
    }

    /** 一个小项及其元信息。 */
    data class Item(
        val key: ItemKey,
        val name: String,
        val policy: ItemPolicy,
        val defaultValue: Any?,
    ) {
        val isSwitch: Boolean get() = policy.kind.isSwitch
    }

    private val snapshot = java.util.concurrent.atomic.AtomicReference<List<Major>>(emptyList())

    /** 归一化 token → 小项，用于调用栈/方法名反查。 */
    private val tokenIndex = ConcurrentHashMap<String, ItemKey>()

    private val modelAliases: Map<String, String> = mapOf(
        "antforestpatrol" to "AntForestPatrol",
        "antforest" to "AntForest",
        "antfarm" to "AntFarm",
        "antorchard" to "AntOrchard",
        "antocean" to "AntOcean",
        "antdodo" to "AntDodo",
        "antmember" to "AntMember",
        "alipaymember" to "AntMember",
        "antstall" to "AntStall",
        "antsports" to "AntSports",
        "sportshealth" to "AntSports",
        "sportshome" to "AntSports",
        "antcooperate" to "AntCooperate",
        "antsesamecredit" to "AntSesameCredit",
        "sesamecredit" to "AntSesameCredit",
        "zhima" to "AntSesameCredit",
        "goldenbeantreasure" to "GoldenBeanTreasure",
        "goldenbean" to "GoldenBeanTreasure",
        "greenfinance" to "GreenFinance",
        "mcaplatformunit" to "GreenFinance",
        "mybankwelfare" to "MyBankWelfare",
        "mybank" to "MyBankWelfare",
        "youthprivilege" to "YouthPrivilege",
        "ecoprotection" to "EcoProtection",
        "reserve" to "Reserve",
        "manualtaskmodel" to "ManualTaskModel",
        "answerai" to "AnswerAI",
    )

    /**
     * 重建目录。必须在模型初始化之后调用（Model.initAllModel 完成）。
     * 重复调用是安全的。
     */
    @JvmStatic
    fun rebuild(): List<Major> {
        val configs = Model.getModelConfigMap()
        val majors = mutableListOf<Major>()
        val tokens = HashMap<String, ItemKey>()

        for (majorPolicy in ItemPolicies.majors) {
            val config = configs[majorPolicy.code] ?: continue
            val items = buildList {
                for (field in config.fields.values) {
                    val key = ItemKey(majorPolicy.code, field.code)
                    val policy = resolvePolicy(key, field)
                    add(Item(key, displayName(field, majorPolicy.name), policy, field.defaultValue))
                    collectTokens(tokens, key, field, policy)
                }
            }
            majors.add(Major(majorPolicy.code, majorPolicy.name, majorPolicy, items))
        }

        // 兜底：模型存在但未在策略表登记的大项，仍纳入目录。
        for ((code, config) in configs) {
            if (majors.any { it.code == code }) continue
            val modelInstance = Model.getModelConfigMap()[code] ?: continue
            if (!isTaskModel(code)) continue
            val policy = MajorPolicy(
                code = code,
                name = modelInstance.name.ifBlank { code },
                tier = ItemTier.LOW,
                wave = 9,
                group = "tail",
            )
            val items = config.fields.values.map { field ->
                val key = ItemKey(code, field.code)
                Item(key, displayName(field, policy.name), resolvePolicy(key, field), field.defaultValue)
            }
            majors.add(Major(code, policy.name, policy, items))
        }

        val ordered = majors.sortedWith(compareBy({ it.policy.wave }, { it.policy.code }))
        snapshot.set(ordered)
        tokenIndex.clear()
        tokenIndex.putAll(tokens)
        return ordered
    }

    /** 当前目录；未初始化时先按现有模型构建一次。 */
    @JvmStatic
    fun majors(): List<Major> {
        val current = snapshot.get()
        if (current.isNotEmpty()) return current
        return runCatching { rebuild() }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun major(code: String): Major? = majors().firstOrNull { it.code == code }

    @JvmStatic
    fun item(key: ItemKey): Item? = major(key.model)?.items?.firstOrNull { it.key == key }

    @JvmStatic
    fun allItems(): List<Item> = majors().flatMap { it.items }

    @JvmStatic
    fun switchItems(): List<Item> = allItems().filter { it.isSwitch }

    private fun resolvePolicy(
        key: ItemKey,
        field: ModelField<*>,
    ): ItemPolicy {
        ItemPolicies.items[key.toString()]?.let { return it }
        return if (field is BooleanModelField) ItemPolicy.DEFAULT else ItemPolicy.PARAM
    }

    private fun displayName(
        field: ModelField<*>,
        majorName: String,
    ): String = field.name.trim().ifBlank { "${majorName}.${field.code}" }

    private fun isTaskModel(code: String): Boolean {
        val instance = Model.modelArray.firstOrNull { it?.javaClass?.simpleName == code }
        return instance is ModelTask
    }

    /**
     * 为归因建立 token 索引。
     *
     * 索引键统一走 [normalize]：小写 + 去掉非字母数字汉字。
     */
    private fun collectTokens(
        tokens: MutableMap<String, ItemKey>,
        key: ItemKey,
        field: ModelField<*>,
        policy: ItemPolicy,
    ) {
        if (!policy.kind.isSwitch) return
        val fieldToken = normalize(field.code.removePrefix("enable"))
        // 太短的 token 容易误命中（如 "walk" 会撞到 walkCustomPath），只保留 >= 4 的长度。
        if (fieldToken.length >= 4) tokens.putIfAbsent(fieldToken, key)
        policy.rpcHints.forEach { hint ->
            val normalized = normalize(hint)
            if (normalized.isNotEmpty()) tokens.putIfAbsent(normalized, key)
        }
    }

    /**
     * 从调用栈或 RPC 方法名反查小项。
     *
     * @param text 形如 `task.antCooperate.AntCooperate$Companion.cooperateWater:26` 或 RPC 方法名。
     * @return 命中的小项；无法确定时返回 null（调用方回退到大项级）。
     */
    @JvmStatic
    fun matchByToken(text: String): ItemKey? {
        if (text.isBlank()) return null
        val haystack = normalize(text)
        if (haystack.isEmpty()) return null

        var best: ItemKey? = null
        var bestLength = 0
        // 先看显式登记的 rpcHints（更精确）。
        for ((token, key) in tokenIndex) {
            if (token.length <= bestLength) continue
            if (!haystack.contains(token)) continue
            best = key
            bestLength = token.length
        }
        if (best != null) return best

        // 再用大项名反查大项级。
        for ((alias, code) in modelAliases) {
            if (haystack.contains(alias)) return ItemKey.model(code)
        }
        return null
    }

    /**
     * 由调用栈整体反查：优先返回离调用点最近的小项级匹配。
     *
     * [LOCAL FEATURE] 不能取「首次命中」就返回：业务 RPC 类（如 `AntForestRpcCall`）
     * 会先命中大项别名，若直接返回就永远到不了后面的业务方法帧（如 `collectEnergy`），
     * 共享接口在请求发起处仍然只能定位到大项。这里先记住大项级兜底，继续往下找小项。
     */
    @JvmStatic
    fun matchByStack(stackTrace: Array<StackTraceElement>): ItemKey? {
        var modelFallback: ItemKey? = null
        for (frame in stackTrace) {
            val className = frame.className
            if (!className.startsWith(PACKAGE_PREFIX)) continue
            if (className.contains("ItemCatalog") || className.contains("RiskGovernor")) continue
            val matched = matchByToken("$className.${frame.methodName}") ?: continue
            if (!matched.isModelLevel) return matched
            if (modelFallback == null) modelFallback = matched
        }
        return modelFallback
    }

    /** 由大项类名 + 字段代码构造键；字段未知时返回大项级。 */
    @JvmStatic
    fun keyOf(
        modelCode: String,
        fieldCode: String?,
    ): ItemKey = if (fieldCode.isNullOrBlank()) ItemKey.model(modelCode) else ItemKey(modelCode, fieldCode)

    private fun normalize(text: String): String =
        text.lowercase().replace(NON_TOKEN_CHARS, "")

    private val NON_TOKEN_CHARS = Regex("[^a-z0-9\\u4e00-\\u9fa5]")

    private const val PACKAGE_PREFIX = "io.github.aoguai.sesameag"
}
