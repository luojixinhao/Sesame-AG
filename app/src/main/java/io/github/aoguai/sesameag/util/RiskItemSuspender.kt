package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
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
    private const val RELOAD_DEBOUNCE_MS = 1_000L
    private const val SYNC_INTERVAL_MS = 60_000L

    /** 少数命名不一致的来源显式登记，优先级高于自动推断。 */
    private val explicitTargets = listOf(
        "AntMember.goldTicket.consume" to "AntMember|enableGoldTicketConsume",
    ).sortedByDescending { it.first.length }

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

    /** 来源形如 `AntMember.goldTicket.consumeSubmit`，据此推断命中的配置小项。 */
    private fun resolveTarget(source: String): Pair<String, String>? {
        explicitTargets.firstOrNull { source.startsWith(it.first, ignoreCase = true) }
            ?.let { return it.second.split('|').let { parts -> parts[0] to parts[1] } }

        val separator = source.indexOf('.')
        val modelCode = if (separator > 0) source.substring(0, separator) else source
        matchFieldByText(modelCode, normalized(source))?.let { return it }
        if (source != modelCode) {
            Model.getModelConfigMap().values.firstOrNull { config ->
                config.name.isNotBlank() && source.contains(config.name)
            }?.let { config ->
                matchFieldByText(config.code, normalized(source))?.let { return it }
            }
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

    private fun requestReload() {
        ApplicationHookConstants.submitEntryDebounced("risk_item_suspend_reload", RELOAD_DEBOUNCE_MS) {
            val started = ApplicationHook.restartWorkflow("config_reload")
            Log.record(TAG, "风控屏蔽后请求重载配置: started=$started")
        }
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
        val (modelCode, fieldCode) = resolveTarget(source) ?: return false
        val field = findField(modelCode, fieldCode) ?: return false
        if (field.value != true) return false

        val now = System.currentTimeMillis()
        val key = "$modelCode|$fieldCode"
        if (records[key]?.let { it.untilMs > now } == true) return false

        val durationMs = (BaseModel.riskItemSuspendHours.value?.toLong() ?: DEFAULT_SUSPEND_MS)
            .takeIf { it > 0L } ?: DEFAULT_SUSPEND_MS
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
        requestReload()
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
