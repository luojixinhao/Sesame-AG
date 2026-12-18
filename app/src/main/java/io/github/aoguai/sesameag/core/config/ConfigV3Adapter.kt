package io.github.aoguai.sesameag.core.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.github.aoguai.sesameag.model.ModelConfig
import io.github.aoguai.sesameag.model.ModelField
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.util.JsonUtil

/**
 * [LOCAL FEATURE] 配置 v2（modelFieldsMap）与 v3 之间的类型安全转换。
 *
 * P1-2 先提供内存转换；文件读写仍走现有 Config 逻辑。
 * 后续把 Config.load/save 接到本适配器时，只需要：
 * - 加载：v3 JSON -> [applyTo]；
 * - 保存：[toV3] -> v3 JSON。
 */
object ConfigV3Adapter {
    private const val BASE_MODEL = "BaseModel"
    private const val ANSWER_AI = "AnswerAI"
    private const val MANUAL_TASK = "ManualTaskModel"

    /** 从当前模型字段生成 v3 视图。 */
    fun toV3(
        models: Map<String, ModelConfig>,
        legalAcceptedAppVersion: String?,
    ): ConfigV3 {
        val base = models[BASE_MODEL]
        val schedule = ScheduleConfig(
            intervalMinutes = intervalMinutes(intValue(base, "checkInterval")),
            runAt = timePointList(stringValue(base, "execAtTimeList")),
            energyWindows = timeWindowList(stringValue(base, "energyTime")),
            sleepWindows = timeWindowList(stringValue(base, "modelSleepTime")),
            dailyDeadline = displayTime(stringValue(base, "dailyDeadline") ?: "0010"),
            riskMode = RiskMode.fromCode(intValue(base, "riskMode")),
        )

        val modules = linkedMapOf<String, ModuleConfig>()
        models.forEach { (code, config) ->
            if (code == BASE_MODEL || code == ANSWER_AI || code == MANUAL_TASK) return@forEach
            modules[code] = ModuleConfig(
                enabled = boolValue(config, "enable") ?: false,
                features = booleanFeatures(config),
                advanced = advancedValues(config),
            )
        }

        val ai = models[ANSWER_AI]?.let { config ->
            config.fields.values
                .filter { it.code == "enable" || it.getType() != "BOOLEAN" }
                .mapNotNull { field ->
                    val current = field.value ?: return@mapNotNull null
                    val value = JsonUtil.formatJson(current)
                    if (value.isBlank() || value == "null") null else field.code to value
                }
                .toMap()
        }.orEmpty()

        val manual = models[MANUAL_TASK]?.let { config ->
            booleanFeatures(config) + ("enable" to (boolValue(config, "enable") ?: false))
        }.orEmpty()

        val developer = DeveloperConfig(
            debugMode = boolValue(base, "debugMode") ?: false,
            recordLog = boolValue(base, "recordLog") ?: false,
            runtimeLog = boolValue(base, "runtimeLog") ?: false,
            logTotalSizeCapMb = intValue(base, "logTotalSizeCapMb") ?: 256,
            sendHookData = boolValue(base, "sendHookData") ?: false,
            sendHookDataUrl = stringValue(base, "sendHookDataUrl")
                ?: "http://127.0.0.1:9527/hook",
            customRpcScheduleEnable = boolValue(base, "customRpcScheduleEnable") ?: false,
            externalConfigWatchEnabled = boolValue(base, "externalConfigWatchEnabled") ?: true,
        )

        return ConfigV3(
            schemaVersion = 3,
            legalAcceptedAppVersion = legalAcceptedAppVersion.orEmpty(),
            schedule = schedule,
            advanced = advancedBaseValues(base),
            preferences = preferenceValues(base),
            modules = modules,
            optional = OptionalConfig(ai = ai, manual = manual),
            developer = developer,
        )
    }

    /**
     * 把 v3 写回模型字段。
     *
     * @return 实际改变的字段数
     */
    fun applyTo(
        models: Map<String, ModelConfig>,
        config: ConfigV3,
    ): Int {
        var changed = 0

        // v3 是完整快照：先把所有字段恢复默认，避免旧值残留在 v3 未声明的字段上。
        models.values.forEach { model ->
            model.fields.values.forEach { field -> runCatching { field.reset() } }
        }

        fun setValue(modelCode: String, fieldCode: String, value: Any?) {
            val field = models[modelCode]?.fields?.get(fieldCode) ?: return
            val previous = field.value?.let { JsonUtil.formatJson(it) }.orEmpty()
            runCatching { field.setObjectValue(value) }
                .onFailure { return }
            val next = field.value?.let { JsonUtil.formatJson(it) }.orEmpty()
            if (previous != next) changed++
        }

        // 1. 简单模式字段
        val base = models[BASE_MODEL]
        setValue(BASE_MODEL, "checkInterval", intervalMs(config.schedule.intervalMinutes))
        setValue(BASE_MODEL, "execAtTimeList", joinTimePoints(config.schedule.runAt))
        setValue(BASE_MODEL, "energyTime", joinTimeWindows(config.schedule.energyWindows))
        setValue(BASE_MODEL, "modelSleepTime", joinTimeWindows(config.schedule.sleepWindows))
        setValue(BASE_MODEL, "dailyDeadline", compactTime(config.schedule.dailyDeadline))
        setValue(BASE_MODEL, "riskMode", config.schedule.riskMode.code)

        // 2. 删除字段的迁移默认值（旧配置只读一次，不再写回）
        ConfigFieldPolicy.REMOVED_BASE_FIELDS.forEach { (code, value) ->
            if (base?.fields?.containsKey(code) == true) setValue(BASE_MODEL, code, value)
        }

        // 3. BaseModel 高级字段
        config.advanced.forEach { (field, value) ->
            if (field !in ConfigFieldPolicy.ADVANCED_BASE_FIELDS) return@forEach
            base?.fields?.get(field)?.let { target ->
                if (applySerializedValue(target, value)) changed++
            }
        }

        // 3.1 v3 没有独立分组的偏好字段
        config.preferences.forEach { (field, value) ->
            if (field !in ConfigFieldPolicy.PREFERENCE_BASE_FIELDS) return@forEach
            base?.fields?.get(field)?.let { target ->
                if (applySerializedValue(target, value)) changed++
            }
        }

        // 4. 模块功能开关与高级项
        config.modules.forEach { (code, module) ->
            setValue(code, "enable", module.enabled)
            module.features.forEach { (field, value) -> setValue(code, field, value) }
            module.advanced.forEach { (field, value) ->
                val target = models[code]?.fields?.get(field) ?: return@forEach
                if (applySerializedValue(target, value)) changed++
            }
        }

        // 4. 可选 AI / 手动任务
        config.optional.ai.forEach { (field, value) ->
            val target = models[ANSWER_AI]?.fields?.get(field) ?: return@forEach
            if (applySerializedValue(target, value)) changed++
        }
        config.optional.manual.forEach { (field, value) -> setValue(MANUAL_TASK, field, value) }

        // 5. 开发者分区
        val dev = config.developer
        setValue(BASE_MODEL, "debugMode", dev.debugMode)
        setValue(BASE_MODEL, "recordLog", dev.recordLog)
        setValue(BASE_MODEL, "runtimeLog", dev.runtimeLog)
        setValue(BASE_MODEL, "logTotalSizeCapMb", dev.logTotalSizeCapMb)
        setValue(BASE_MODEL, "sendHookData", dev.sendHookData)
        setValue(BASE_MODEL, "sendHookDataUrl", dev.sendHookDataUrl)
        setValue(BASE_MODEL, "customRpcScheduleEnable", dev.customRpcScheduleEnable)
        setValue(BASE_MODEL, "externalConfigWatchEnabled", dev.externalConfigWatchEnabled)

        return changed
    }

    /** 文件是否是 v3 结构。 */
    fun isV3(json: String): Boolean =
        runCatching {
            val root = JsonUtil.copyMapper().readTree(json) ?: return@runCatching false
            root.path("schemaVersion").asInt(0) >= 3 || root.has("schedule")
        }.getOrDefault(false)

    /**
     * v2 `modelFieldsMap` → v3 嵌套结构。
     *
     * 非布尔字段统一放进 `advanced`，值保存为 JSON 字符串，保证往返不丢用户选择。
     */
    fun v2ToV3Json(v2Json: String): String {
        val mapper = JsonUtil.copyMapper()
        val root = mapper.readTree(v2Json)
            ?: throw IllegalArgumentException("v2 config is not valid JSON")
        val fieldsMap = root.path("modelFieldsMap")
        val base = fieldsMap.path(BASE_MODEL)

        val out = mapper.createObjectNode()
        out.put("schemaVersion", 3)
        out.put("legalAcceptedAppVersion", root.path("legalAcceptedAppVersion").asText(""))

        val schedule = out.putObject("schedule")
        schedule.put(
            "intervalMinutes",
            intervalMinutes(intField(base, "checkInterval")),
        )
        schedule.putArray("runAt").also { array ->
            timePointList(textField(base, "execAtTimeList")).forEach(array::add)
        }
        schedule.putArray("energyWindows").also { array ->
            timeWindowList(textField(base, "energyTime")).forEach(array::add)
        }
        schedule.putArray("sleepWindows").also { array ->
            timeWindowList(textField(base, "modelSleepTime")).forEach(array::add)
        }
        schedule.put("dailyDeadline", displayTime(textField(base, "dailyDeadline") ?: "0010"))
        schedule.put("riskMode", RiskMode.fromCode(intField(base, "riskMode")).name)

        val advanced = out.putObject("advanced")
        ConfigFieldPolicy.ADVANCED_BASE_FIELDS.forEach { code ->
            fieldValue(base, code)?.let { advanced.put(code, it.toString()) }
        }

        val preferences = out.putObject("preferences")
        ConfigFieldPolicy.PREFERENCE_BASE_FIELDS.forEach { code ->
            fieldValue(base, code)?.let { preferences.put(code, it.toString()) }
        }

        val modules = out.putObject("modules")
        fieldsMap.fields().forEach { (modelCode, fields) ->
            if (modelCode in setOf(BASE_MODEL, ANSWER_AI, MANUAL_TASK)) return@forEach
            val module = modules.putObject(modelCode)
            module.put("enabled", boolField(fields, "enable") ?: false)
            val features = module.putObject("features")
            val moduleAdvanced = module.putObject("advanced")
            fields.fields().forEach { (code, wrapper) ->
                if (code == "enable") return@forEach
                val value = wrapper.path("value")
                when {
                    value.isMissingNode || value.isNull -> Unit
                    value.isBoolean -> features.put(code, value.asBoolean())
                    else -> moduleAdvanced.put(code, value.toString())
                }
            }
        }

        val optional = out.putObject("optional")
        val ai = optional.putObject("ai")
        fieldsMap.path(ANSWER_AI).fields().forEach { (code, wrapper) ->
            val value = wrapper.path("value")
            if (!value.isMissingNode && !value.isNull) {
                ai.put(code, value.toString())
            }
        }
        val manual = optional.putObject("manual")
        fieldsMap.path(MANUAL_TASK).fields().forEach { (code, wrapper) ->
            val value = wrapper.path("value")
            if (value.isBoolean) manual.put(code, value.asBoolean())
        }

        val developer = out.putObject("developer")
        developer.put("debugMode", boolField(base, "debugMode") ?: false)
        developer.put("recordLog", boolField(base, "recordLog") ?: false)
        developer.put("runtimeLog", boolField(base, "runtimeLog") ?: false)
        developer.put("logTotalSizeCapMb", intField(base, "logTotalSizeCapMb") ?: 256)
        developer.put("sendHookData", boolField(base, "sendHookData") ?: false)
        developer.put("sendHookDataUrl", textField(base, "sendHookDataUrl") ?: "http://127.0.0.1:9527/hook")
        developer.put("customRpcScheduleEnable", boolField(base, "customRpcScheduleEnable") ?: false)
        developer.put("externalConfigWatchEnabled", boolField(base, "externalConfigWatchEnabled") ?: true)

        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out)
    }

    /**
     * v2 → v3，并附带 `legacyModelFieldsMap` 镜像。
     *
     * 过渡期让旧版设置页/HTML 编辑器仍能读 `modelFieldsMap`；
     * P1-3 更新编辑器后可以去掉该镜像。
     */
    fun v2ToV3JsonWithLegacyMirror(v2Json: String): String {
        val mapper = JsonUtil.copyMapper()
        val v3Root = mapper.readTree(v2ToV3Json(v2Json)) as? ObjectNode
            ?: throw IllegalArgumentException("v3 conversion failed")
        val v2Root = mapper.readTree(v2Json)
        val legacy = v2Root?.path("modelFieldsMap")
        if (legacy != null && !legacy.isMissingNode) {
            v3Root.set<JsonNode>("legacyModelFieldsMap", legacy)
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(v3Root)
    }

    /**
     * v3 嵌套结构 → v2 `modelFieldsMap`，供现有 Config/Jackson 读取。
     */
    fun v3ToV2Json(v3Json: String): String {
        val mapper = JsonUtil.copyMapper()
        val root = mapper.readTree(v3Json)
            ?: throw IllegalArgumentException("v3 config is not valid JSON")

        // 过渡期：旧版设置页/HTML 编辑器只改 legacyModelFieldsMap。
        // 只要镜像存在，就以它为准，保证编辑器保存后应用能读到。
        val legacy = root.path("legacyModelFieldsMap")
        if (legacy.isObject) {
            val out = mapper.createObjectNode()
            out.put("legalAcceptedAppVersion", root.path("legalAcceptedAppVersion").asText(""))
            out.set<JsonNode>("modelFieldsMap", legacy)
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out)
        }

        val schedule = root.path("schedule")
        val out = mapper.createObjectNode()
        out.put("legalAcceptedAppVersion", root.path("legalAcceptedAppVersion").asText(""))
        val fieldsMap = out.putObject("modelFieldsMap")
        val base = fieldsMap.putObject(BASE_MODEL)

        fun putField(model: ObjectNode, code: String, value: Any?) {
            model.putObject(code).set<JsonNode>("value", mapper.valueToTree(value))
        }

        putField(base, "checkInterval", intervalMs(schedule.path("intervalMinutes").asInt(50)))
        putField(base, "execAtTimeList", joinTimePoints(nodeStrings(schedule.path("runAt"))).ifBlank { "-1" })
        putField(base, "energyTime", joinTimeWindows(nodeStrings(schedule.path("energyWindows"))).ifBlank { "-1" })
        putField(base, "modelSleepTime", joinTimeWindows(nodeStrings(schedule.path("sleepWindows"))).ifBlank { "-1" })
        putField(base, "dailyDeadline", compactTime(schedule.path("dailyDeadline").asText("0010")))
        putField(base, "riskMode", riskModeCode(schedule.path("riskMode")))

        ConfigFieldPolicy.REMOVED_BASE_FIELDS.forEach { (code, value) -> putField(base, code, value) }

        root.path("advanced").fields().forEach { (code, value) ->
            if (code !in ConfigFieldPolicy.ADVANCED_BASE_FIELDS) return@forEach
            putField(base, code, parseAdvancedValue(mapper, value))
        }

        root.path("preferences").fields().forEach { (code, value) ->
            if (code !in ConfigFieldPolicy.PREFERENCE_BASE_FIELDS) return@forEach
            putField(base, code, parseAdvancedValue(mapper, value))
        }

        root.path("modules").fields().forEach { (modelCode, module) ->
            if (modelCode in setOf(BASE_MODEL, ANSWER_AI, MANUAL_TASK)) return@forEach
            val model = fieldsMap.putObject(modelCode)
            putField(model, "enable", module.path("enabled").asBoolean(false))
            module.path("features").fields().forEach { (code, value) ->
                putField(model, code, value.asBoolean())
            }
            module.path("advanced").fields().forEach { (code, value) ->
                putField(model, code, parseAdvancedValue(mapper, value))
            }
        }

        val optional = root.path("optional")
        val ai = fieldsMap.putObject(ANSWER_AI)
        optional.path("ai").fields().forEach { (code, value) ->
            putField(ai, code, parseAdvancedValue(mapper, value))
        }
        val manual = fieldsMap.putObject(MANUAL_TASK)
        optional.path("manual").fields().forEach { (code, value) ->
            putField(manual, code, value.asBoolean())
        }

        val developer = root.path("developer")
        putField(base, "debugMode", developer.path("debugMode").asBoolean(false))
        putField(base, "recordLog", developer.path("recordLog").asBoolean(false))
        putField(base, "runtimeLog", developer.path("runtimeLog").asBoolean(false))
        putField(base, "logTotalSizeCapMb", developer.path("logTotalSizeCapMb").asInt(256))
        putField(base, "sendHookData", developer.path("sendHookData").asBoolean(false))
        putField(base, "sendHookDataUrl", developer.path("sendHookDataUrl").asText("http://127.0.0.1:9527/hook"))
        putField(base, "customRpcScheduleEnable", developer.path("customRpcScheduleEnable").asBoolean(false))
        putField(base, "externalConfigWatchEnabled", developer.path("externalConfigWatchEnabled").asBoolean(true))

        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out)
    }

    /**
     * v3 的 advanced/preferences/ai 值通常是 JSON 字符串（如 `"sk-test"` / `1024` / `true`）。
     * 直接交给 setConfigValue 会把外层引号一起写进字符串字段，这里先解码再写入模型字段。
     */
    private fun applySerializedValue(target: ModelField<*>, raw: String): Boolean {
        val decoded = decodeV3Value(raw) ?: return false
        val before = target.value?.let { JsonUtil.formatJson(it) }.orEmpty()
        if (runCatching { target.setObjectValue(decoded) }.isFailure) return false
        val after = target.value?.let { JsonUtil.formatJson(it) }.orEmpty()
        return before != after
    }

    private fun decodeV3Value(raw: String): Any? {
        val node = runCatching { JsonUtil.copyMapper().readTree(raw) }.getOrNull() ?: return raw
        return when {
            node.isNull || node.isMissingNode -> null
            node.isTextual -> node.asText()
            node.isBoolean -> node.asBoolean()
            node.isNumber -> if (node.isIntegralNumber) node.asInt() else node.asDouble()
            else -> raw
        }
    }

    private fun fieldValue(model: JsonNode?, code: String): JsonNode? {
        if (model == null || model.isMissingNode) return null
        val value = model.path(code).path("value")
        return value.takeUnless { it.isMissingNode || it.isNull }
    }

    private fun intField(model: JsonNode?, code: String): Int? =
        fieldValue(model, code)?.takeIf { it.isNumber }?.asInt()

    private fun textField(model: JsonNode?, code: String): String? =
        fieldValue(model, code)?.takeIf { it.isTextual }?.asText()

    private fun boolField(model: JsonNode?, code: String): Boolean? =
        fieldValue(model, code)?.takeIf { it.isBoolean }?.asBoolean()

    private fun nodeStrings(node: JsonNode): List<String> =
        if (node.isArray) node.map { it.asText() } else emptyList()

    private fun riskModeCode(node: JsonNode): Int {
        if (node.isNumber) return node.asInt()
        val name = node.asText("").trim().uppercase()
        return RiskMode.entries.firstOrNull { it.name == name }?.code ?: RiskMode.BALANCED.code
    }

    private fun parseAdvancedValue(mapper: com.fasterxml.jackson.databind.ObjectMapper, value: JsonNode): JsonNode {
        if (!value.isTextual) return value
        val text = value.asText()
        return runCatching { mapper.readTree(text) }.getOrNull() ?: value
    }

    private fun booleanFeatures(config: ModelConfig): Map<String, Boolean> =
        config.fields.values
            .filterIsInstance<BooleanModelField>()
            .filter { it.code != "enable" }
            .mapNotNull { field -> field.value?.let { field.code to it } }
            .toMap()

    private fun advancedBaseValues(config: ModelConfig?): Map<String, String> =
        ConfigFieldPolicy.ADVANCED_BASE_FIELDS.mapNotNull { code ->
            val field = config?.fields?.get(code) ?: return@mapNotNull null
            val current = field.value ?: return@mapNotNull null
            if (current == field.defaultValue) return@mapNotNull null
            val value = JsonUtil.formatJson(current)
            if (value.isBlank() || value == "null") null else code to value
        }.toMap()

    private fun preferenceValues(config: ModelConfig?): Map<String, String> =
        ConfigFieldPolicy.PREFERENCE_BASE_FIELDS.mapNotNull { code ->
            val field = config?.fields?.get(code) ?: return@mapNotNull null
            val current = field.value ?: return@mapNotNull null
            val value = JsonUtil.formatJson(current)
            if (value.isBlank() || value == "null") null else code to value
        }.toMap()

    private fun advancedValues(config: ModelConfig): Map<String, String> =
        config.fields.values
            .filter { it.getType() != "BOOLEAN" && it.code != "enable" }
            .mapNotNull { field ->
                val current = field.value ?: return@mapNotNull null
                if (current == field.defaultValue) return@mapNotNull null
                val value = JsonUtil.formatJson(current)
                if (value.isBlank() || value == "null") null else field.code to value
            }
            .toMap()

    private fun boolValue(config: ModelConfig?, code: String): Boolean? =
        (config?.fields?.get(code) as? BooleanModelField)?.value

    private fun intValue(config: ModelConfig?, code: String): Int? =
        (config?.fields?.get(code)?.value as? Number)?.toInt()

    /**
     * v2 的 checkInterval 以毫秒存储；v3 的 intervalMinutes 是分钟。
     * 兼容早期测试/配置把分钟直接写进 v2 字段的情况（值 < 60_000 视为分钟）。
     */
    private fun intervalMinutes(raw: Int?): Int {
        val value = raw ?: return 50
        return if (value >= 60_000) (value / 60_000).coerceAtLeast(1) else value.coerceAtLeast(1)
    }

    private fun intervalMs(minutes: Int): Int =
        if (minutes >= 60_000) minutes else (minutes * 60_000).coerceAtLeast(60_000)

    private fun stringValue(config: ModelConfig?, code: String): String? =
        config?.fields?.get(code)?.value?.toString()

    /** "0700,1230" / "07:00,12:30" -> ["07:00", "12:30"]。 */
    private fun timePointList(raw: String?): List<String> =
        tokenize(raw)
            .map(::displayTime)
            .filter { it.isNotBlank() }

    /** "0700-0900,1700-1900" -> ["07:00-09:00", ...]。 */
    private fun timeWindowList(raw: String?): List<String> =
        tokenize(raw)
            .mapNotNull { token ->
                val parts = token.split('-', limit = 2)
                if (parts.size != 2) return@mapNotNull null
                val start = displayTime(parts[0])
                val end = displayTime(parts[1])
                if (start.isBlank() || end.isBlank()) null else "$start-$end"
            }
            .ifEmpty { emptyList() }

    private fun tokenize(raw: String?): List<String> =
        raw.orEmpty()
            .split(',', ';', '|', ' ')
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "-1" }

    /** "2300" -> "23:00"；已是 "23:00" 则原样返回。 */
    private fun displayTime(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        if (':' in value) return value
        val digits = value.filter(Char::isDigit)
        if (digits.length == 3) return "0${digits[0]}:${digits.substring(1)}"
        if (digits.length == 4) return "${digits.substring(0, 2)}:${digits.substring(2)}"
        return value
    }

    /** "23:00" -> "2300"；已是 "2300" 则原样返回。 */
    private fun compactTime(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        if (':' !in value) return value
        return value.replace(":", "").padStart(4, '0')
    }

    private fun joinTimePoints(values: List<String>): String =
        values.joinToString(",") { compactTime(it) }

    private fun joinTimeWindows(values: List<String>): String =
        values.joinToString(",") { window ->
            val parts = window.split('-', limit = 2)
            if (parts.size == 2) "${compactTime(parts[0])}-${compactTime(parts[1])}" else window
        }
}
