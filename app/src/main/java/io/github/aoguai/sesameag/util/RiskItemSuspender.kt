package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.model.modelFieldExt.TextModelField
import io.github.aoguai.sesameag.util.maps.UserMap
import org.json.JSONObject

/**
 * [LOCAL FEATURE] 风控项自动屏蔽
 *
 * 风控命中时自动关闭命中的配置小项一段时间，并在到期后恢复原值。
 * 屏蔽状态按账号持久化，既修改配置文件（设置页可见关闭），也在运行时二次拦截。
 */
object RiskItemSuspender {
    private const val TAG = "风控屏蔽"
    private const val STORE_KEY = "riskItemSuspendRecords"
    private const val DEFAULT_SUSPEND_MS = 24L * 60 * 60 * 1000L
    private const val SYNC_INTERVAL_MS = 60_000L

    /** 少数命名不一致的来源显式登记，优先级高于自动推断。 */
    private val explicitTargets = listOf(
        "AntMember.goldTicket.consume" to "AntMember|enableGoldTicketConsume",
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

    @Volatile
    private var lastUnresolvedLogAtMs: Long = 0L
    private const val UNRESOLVED_LOG_INTERVAL_MS = 60_000L

    private data class Record(
        val modelCode: String,
        val fieldCode: String,
        val untilMs: Long,
        val originalValue: Boolean,
        val source: String,
        val detail: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("modelCode", modelCode)
            .put("fieldCode", fieldCode)
            .put("untilMs", untilMs)
            .put("originalValue", originalValue)
            .put("source", source)
            .put("detail", detail)

        companion object {
            fun fromJson(value: Any?): Record? {
                val json = value as? JSONObject ?: return null
                val modelCode = json.optString("modelCode")
                val fieldCode = json.optString("fieldCode")
                if (modelCode.isBlank() || fieldCode.isBlank()) return null
                return Record(
                    modelCode = modelCode,
                    fieldCode = fieldCode,
                    untilMs = json.optLong("untilMs", 0L),
                    originalValue = json.optBoolean("originalValue", true),
                    source = json.optString("source"),
                    detail = json.optString("detail"),
                )
            }
        }
    }

    @Volatile
    private var records: Map<String, Record> = emptyMap()

    @Volatile
    private var lastSyncAtMs: Long = 0L

    private fun currentUserId(): String? =
        AccountSessionCoordinator.currentUserId()?.takeIf { it.isNotBlank() }
            ?: UserMap.currentUid?.takeIf { it.isNotBlank() }

    private fun currentStore(): UserDataStore? = currentUserId()?.let(UserDataStoreManager::getInstance)

    private fun loadRecords(): Map<String, Record> {
        val raw = currentStore()?.get(STORE_KEY, String::class.java) ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            buildMap {
                root.keys().forEach { key ->
                    Record.fromJson(root.opt(key))?.let { put(key, it) }
                }
            }
        }.getOrElse { error ->
            Log.printStackTrace(TAG, "读取风控屏蔽记录失败", error)
            emptyMap()
        }
    }

    private fun saveRecords(value: Map<String, Record>) {
        val store = currentStore() ?: return
        val root = JSONObject()
        value.forEach { (key, record) -> root.put(key, record.toJson()) }
        runCatching { store.put(STORE_KEY, root.toString()) }
            .onFailure { Log.printStackTrace(TAG, "保存风控屏蔽记录失败", it) }
    }

    private fun findField(modelCode: String, fieldCode: String): BooleanModelField? =
        Model.getModelConfigMap()[modelCode]?.fields?.get(fieldCode) as? BooleanModelField

    private fun fieldLabel(record: Record): String =
        findField(record.modelCode, record.fieldCode)?.name?.takeIf { it.isNotBlank() }
            ?: "${record.modelCode}.${record.fieldCode}"

    /** 用于日志与“当前风控屏蔽项”只读配置项：小项名称 + 所属模块 + 恢复时间。 */
    private fun formatActive(now: Long = System.currentTimeMillis()): String {
        val source = if (lastSyncAtMs == 0L) loadRecords() else records
        val active = source.values
            .filter { it.untilMs > now }
            .sortedBy { it.untilMs }
        if (active.isEmpty()) return "无"
        return active.joinToString("\n") { record ->
            "${fieldLabel(record)} [${record.modelCode}.${record.fieldCode}] → ${TimeUtil.getCommonDate(record.untilMs)} 恢复（来源：${record.source}）"
        }
    }

    /** [LOCAL FEATURE] 当前生效的屏蔽项，供状态导出与 dashboard 使用。 */
    data class SuspendedItem(
        val modelCode: String,
        val fieldCode: String,
        val label: String,
        val untilMs: Long,
        val source: String,
        val detail: String,
    )

    fun activeItems(now: Long = System.currentTimeMillis()): List<SuspendedItem> {
        val source = if (lastSyncAtMs == 0L) loadRecords() else records
        return source.values
            .filter { it.untilMs > now }
            .sortedBy { it.untilMs }
            .map {
                SuspendedItem(
                    modelCode = it.modelCode,
                    fieldCode = it.fieldCode,
                    label = fieldLabel(it),
                    untilMs = it.untilMs,
                    source = it.source,
                    detail = it.detail,
                )
            }
    }

    /** 把当前屏蔽清单写入只读配置项，供设置页与日志查询。 */
    fun refreshSuspendedItemsField(log: Boolean = false): String {
        val text = formatActive()
        val field = BaseModel.riskSuspendedItems
        if (field?.value != text) {
            field?.value = text
            persistConfig()
        }
        if (log) Log.record(TAG, "当前风控屏蔽项[$text]")
        return text
    }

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
            // 无法定位具体小项时，回退屏蔽模块总开关，确保下次运行不再触发同一模块的风控。
            if (findField(modelCode, "enable") != null) return modelCode to "enable"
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

    private fun persistConfig() {
        val userId = currentUserId() ?: return
        if (!Config.isLoadedFor(userId)) return
        runCatching { Config.save(userId, true) }
            .onFailure { Log.printStackTrace(TAG, "保存配置失败", it) }
    }

    /**
     * 风控命中时调用。返回 true 表示本次命中已归因到某个配置小项并执行屏蔽。
     */
    fun onRiskDetected(
        source: String,
        code: String,
        message: String,
    ): Boolean {
        if (BaseModel.riskItemSuspendEnabled.value != true) return false
        // 首次命中前先加载已有记录，避免 saveRecords 只写新记录而覆盖其它屏蔽项。
        if (lastSyncAtMs == 0L) {
            records = loadRecords()
            lastSyncAtMs = System.currentTimeMillis()
        }
        val target = resolveTarget(source)
        if (target == null) {
            val now = System.currentTimeMillis()
            if (now - lastUnresolvedLogAtMs >= UNRESOLVED_LOG_INTERVAL_MS) {
                lastUnresolvedLogAtMs = now
                Log.record(TAG, "命中风控但未能归因到配置小项，本次不屏蔽 | source=$source code=$code")
            }
            return false
        }
        val (modelCode, fieldCode) = target
        val field = findField(modelCode, fieldCode) ?: return false
        if (field.value != true) return false

        val now = System.currentTimeMillis()
        val key = "$modelCode|$fieldCode"
        if (records[key]?.let { it.untilMs > now } == true) return false

        val hours = BaseModel.riskItemSuspendHours.value?.toLong()?.takeIf { it > 0L } ?: 24L
        val durationMs = (hours * 3_600_000L).takeIf { it > 0L } ?: DEFAULT_SUSPEND_MS
        val record = Record(
            modelCode = modelCode,
            fieldCode = fieldCode,
            untilMs = now + durationMs,
            originalValue = true,
            source = source,
            detail = "$code ${message.take(120)}".trim(),
        )
        val updated = records.toMutableMap().apply { put(key, record) }
        saveRecords(updated)
        records = updated
        field.setConfigValue("false")
        persistConfig()

        Log.record(
            TAG,
            "命中风控，已屏蔽「${field.name}」[$modelCode.$fieldCode] 至 ${TimeUtil.getCommonDate(record.untilMs)} | $source | ${record.detail}",
        )
        runCatching {
            Notify.sendAlert(
                "风控项已自动屏蔽",
                "${field.name} 已关闭，${durationMs / 3_600_000L} 小时后自动恢复",
            )
        }
        refreshSuspendedItemsField()
        // 不在此处重载配置：重载会清除离线状态。统一等待离线冷却到期后由看门狗重载。
        return true
    }

    /**
     * 运行时二次拦截：即使配置文件被外部改写，屏蔽期内也强制关闭命中的字段。
     */
    fun enforceForModel(modelCode: String) {
        if (lastSyncAtMs == 0L) restoreExpiredIfNeeded()
        val now = System.currentTimeMillis()
        records.values
            .filter { it.modelCode == modelCode && it.untilMs > now }
            .forEach { record ->
                val field = findField(record.modelCode, record.fieldCode) ?: return@forEach
                if (field.value == true) field.setConfigValue("false")
            }
    }

    /** 到期恢复原始开关值，并清理过期记录。 */
    fun restoreExpiredIfNeeded() {
        val now = System.currentTimeMillis()
        if (lastSyncAtMs != 0L && now - lastSyncAtMs < SYNC_INTERVAL_MS) return
        lastSyncAtMs = now

        val stored = loadRecords()
        val active = mutableMapOf<String, Record>()
        val expired = mutableListOf<Record>()
        stored.forEach { (key, record) ->
            if (record.untilMs > now) active[key] = record else expired.add(record)
        }

        var restored = false
        expired.forEach { record ->
            val field = findField(record.modelCode, record.fieldCode) ?: return@forEach
            // 用户在设置页手动重新开启过，视为已自行处理，不再改写用户配置。
            if (field.value == false && record.originalValue) {
                field.setConfigValue("true")
                restored = true
                Log.record(TAG, "风控屏蔽到期，已恢复 [${record.modelCode}.${record.fieldCode}]")
            }
        }
        if (restored || expired.isNotEmpty()) {
            saveRecords(active)
            records = active
            if (restored) persistConfig()
        } else {
            records = active
        }
        refreshSuspendedItemsField(log = restored || expired.isNotEmpty())
    }
}
