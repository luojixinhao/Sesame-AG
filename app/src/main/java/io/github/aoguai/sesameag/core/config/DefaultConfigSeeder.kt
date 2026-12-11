package io.github.aoguai.sesameag.core.config

import io.github.aoguai.sesameag.core.catalog.ItemCatalog
import io.github.aoguai.sesameag.core.catalog.ItemKind
import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.util.Log

/**
 * [LOCAL FEATURE] 默认开启策略。
 *
 * 需求：配置文件里「每项功能默认都是开启的」，间隔类参数取最优值。
 *
 * 实现原则：
 * - 只在**新配置**（首次生成）时应用，不覆盖用户已保存的选择；
 * - 只改功能开关（`BooleanModelField` 且非 `enable`），诊断/调试类保持关闭；
 * - 间隔类按 [OPTIMAL_PARAMS] 写入“最优”基线；
 * - 通过 [Config.save] 白名单写入（本类需在白名单内，见 [ConfigDefaultWriter]）。
 */
object DefaultConfigSeeder {
    private const val TAG = "DefaultConfig"

    /** 默认保持关闭的诊断/调试开关：开启会显著增加开销或抓包噪音。 */
    private val KEEP_OFF_SWITCHES = setOf(
        "BaseModel/debugMode",
        "BaseModel/sendHookData",
        "BaseModel/runtimeLog",
        "BaseModel/showToast",
        "BaseModel/batteryPerm",
        "BaseModel/allowPersistentForegroundLaunch",
        "BaseModel/manualTriggerAutoSchedule",
        "BaseModel/timeoutRestart",
        "BaseModel/errNotify",
        "BaseModel/customRpcScheduleEnable",
        "BaseModel/languageSimplifiedChinese",
        "BaseModel/enableOnGoing",
        "AnswerAI/enable",
        "ManualTaskModel/enable",
    )

    /**
     * 最优间隔基线（小项键 → 值）。
     *
     * 只包含“间隔/次数/阈值”类参数；时间窗、好友列表等保持字段自身默认。
     */
    private val OPTIMAL_PARAMS: Map<String, Int> = mapOf(
        // 主轮询与超时
        "BaseModel/checkInterval" to 50,
        "BaseModel/riskMode" to 1,
        "BaseModel/offlineCooldown" to 0,
        "BaseModel/taskExecutionRounds" to 1,
        "BaseModel/taskMaxConcurrency" to 1,
        "BaseModel/taskTimeout" to 10,
        "BaseModel/exceptionPauseThreshold" to 3,
        "BaseModel/waitWhenException" to 60,
        "BaseModel/setMaxErrorCount" to 8,
        // 单模块操作间隔：统一 1000ms 起。全局 RPC 节流已移除，间隔完全由各模块自己控制。
        "AntOrchard/executeInterval" to 1000,
        "GoldenBeanTreasure/executeInterval" to 1000,
        // 森林：并发保持保守，重试与间隔抬到最优
        "AntForest/friendProcessConcurrency" to 1,
        "AntForest/tryCount" to 1,
        "AntForest/retryInterval" to 1500,
        // 运动：不自定义步数（避免额外请求），同步时间保持默认
        "AntSports/syncStepCount" to 0,
    )

    /**
     * 应用默认值。
     *
     * @param userId 账号；null 表示默认账号
     * @param force 为 true 时连已保存的配置一起覆盖（仅首次生成时调用）
     * @return 实际修改的字段数
     */
    @JvmStatic
    fun apply(
        userId: String?,
        force: Boolean = false,
    ): Int {
        var changed = 0
        val configs = Model.getModelConfigMap()
        if (configs.isEmpty()) {
            Log.record(TAG, "模型尚未初始化，跳过默认值写入")
            return 0
        }

        // 1. 功能开关：默认全开
        ItemCatalog.switchItems().forEach { item ->
            if (item.policy.kind != ItemKind.SWITCH) return@forEach
            if (item.key.toString() in KEEP_OFF_SWITCHES) return@forEach
            val field = configs[item.key.model]?.fields?.get(item.key.field) as? BooleanModelField
                ?: return@forEach
            if (!force && field.value == true) return@forEach
            if (field.value == true) return@forEach
            field.value = true
            changed++
        }

        // 2. 参数：最优基线
        OPTIMAL_PARAMS.forEach { (itemKey, value) ->
            val key = io.github.aoguai.sesameag.core.catalog.ItemKey.parse(itemKey) ?: return@forEach
            val field = configs[key.model]?.fields?.get(key.field) ?: return@forEach
            val current = field.value
            if (!force && current != null && current != field.defaultValue) return@forEach
            runCatching { field.setObjectValue(value) }
                .onSuccess { changed++ }
                .onFailure { Log.printStackTrace(TAG, "设置默认参数失败: $itemKey", it) }
        }

        if (changed > 0) {
            Log.record(TAG, "已应用默认配置：功能小项全开、间隔取最优（$changed 项）")
        }
        return changed
    }

    /**
     * 首次使用：若配置文件中功能开关全为默认 false，则视为“新配置”，整体套用默认值。
     *
     * 判断依据是“没有任何功能小项被开启”，避免覆盖已有用户的选择。
     */
    @JvmStatic
    fun applyIfFresh(userId: String?): Boolean {
        val configs = Model.getModelConfigMap()
        if (configs.isEmpty()) return false
        val anyEnabled = ItemCatalog.switchItems().any { item ->
            (configs[item.key.model]?.fields?.get(item.key.field) as? BooleanModelField)?.value == true
        }
        if (anyEnabled) return false
        apply(userId, force = true)
        return true
    }
}
