package io.github.aoguai.sesameag.core.catalog

import io.github.aoguai.sesameag.model.ModelField
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.model.modelFieldExt.FriendSelectionCountModelField
import io.github.aoguai.sesameag.model.modelFieldExt.FriendSelectionModelField

/**
 * [LOCAL FEATURE] 小项类型。
 *
 * 只有 [SWITCH] 与 [BUSINESS] 参与执行统计、间隔判定与风控屏蔽；
 * [PARAM] 只是纯配置参数，[GROUP] 是大项总开关。
 */
enum class ItemKind {
    /** 布尔开关型功能，可被统计/屏蔽。 */
    SWITCH,

    /**
     * [LOCAL FEATURE] 非布尔但承载真实业务的小项。
     *
     * 例如「合种浇水列表」「摆摊好友列表」「商城兑换列表」——它们不是开关，
     * 但确实对应独立的 RPC 动作，应当参与统计与风控屏蔽。
     */
    BUSINESS,

    /** 纯参数（次数、阈值、时间窗、策略选择等），不参与统计。 */
    PARAM,

    /** 大项总开关。 */
    GROUP,
    ;

    /** 是否参与统计 / 屏蔽。 */
    val isSwitch: Boolean get() = this == SWITCH || this == BUSINESS
}

/**
 * [LOCAL FEATURE] 小项优先级，决定执行先后。
 */
enum class ItemTier {
    /** 每天最多产出一次结果：签到/求签/七日礼包/收能量等。完成后当天不再执行。 */
    ONCE_DAILY,

    /** 常规领奖、收取类。 */
    REWARD,

    /** 次数型消费：施肥、兑换、抽卡等有额度约束。 */
    CONSUME,

    /** 低收益或实验性：装饰、浏览、查询。 */
    LOW,
}

/**
 * [LOCAL FEATURE] 小项策略。
 *
 * 未显式登记的小项走 [DEFAULT]：开关按 [ItemTier.REWARD] 处理，参数不参与调度。
 * 显式表只登记需要特殊规则的小项，避免 156 项全部手写。
 */
data class ItemPolicy(
    val kind: ItemKind = ItemKind.SWITCH,
    val tier: ItemTier = ItemTier.REWARD,
    /** 同一时刻最多执行一次的间隔；0 表示由波次决定。 */
    val minIntervalMs: Long = 0L,
    /** 每日最大执行次数；null 表示不限制。 */
    val maxDailyRuns: Int? = null,
    /** 完成后是否写当日标记（配合 onceDaily）。 */
    val onceDaily: Boolean = false,
    /** BUSINESS 数值字段仅在值大于 0 时视为启用（如组队合种每日目标）。 */
    val enabledWhenPositive: Boolean = false,
    /** BUSINESS 集合字段仅在非空时视为启用（如古树城市列表）。 */
    val enabledWhenNonEmpty: Boolean = false,
    /**
     * [LOCAL FEATURE] 该小项依附的父开关字段（同大项）。
     *
     * 列表/策略型 BUSINESS 只有在父开关开启时才真正执行；父开关关闭时不应登记，
     * 否则会出现「父功能未启用、列表小项却被记为完成」的假完成。
     */
    val requiresEnabled: List<String> = emptyList(),
    /** 需要先完成的小项/大项，用于波次依赖。 */
    val dependsOn: List<String> = emptyList(),
    /** 小项自身的时间窗字段代码（如同模块的 `energyRainTime`）；null 表示不受时限。 */
    val timeWindow: String? = null,
    /** 与同组小项可并行执行；默认串行。 */
    val parallel: Boolean = false,
    /** 并发组名；同组且 parallel=true 的小项可同波执行。 */
    val group: String? = null,
    /** RPC 方法名/包名片段 → 该小项，用于风控归因。 */
    val rpcHints: List<String> = emptyList(),
    /** 建议手动关闭整模块的文案特征（如“暂时无法使用蚂蚁森林”）；只影响 dashboard 提示。 */
    val moduleWideRiskHint: String? = null,
) {
    companion object {
        val DEFAULT = ItemPolicy()

        /** 参数型小项：不参与执行统计。 */
        val PARAM = ItemPolicy(kind = ItemKind.PARAM, tier = ItemTier.LOW)

        /** 大项总开关。 */
        val GROUP = ItemPolicy(kind = ItemKind.GROUP, tier = ItemTier.REWARD)
    }
}

/** [LOCAL FEATURE] 父开关是否全部开启；配置缺失按未启用处理。 */
fun ItemPolicy.isGateOpen(fields: Map<String, ModelField<*>>): Boolean =
    requiresEnabled.all { code ->
        (fields[code] as? BooleanModelField)?.value == true
    }

/** BUSINESS 字段在运行期是否真正启用：阈值/列表为空时不计入执行与每日计划。 */
fun ItemPolicy.isEnabledBusinessField(field: ModelField<*>?): Boolean {
    if (field == null) return false
    if (enabledWhenPositive) {
        return when (val value = field.value) {
            is Number -> value.toLong() > 0L
            is String -> value.trim().toLongOrNull()?.let { it > 0L } == true
            else -> false
        }
    }
    if (enabledWhenNonEmpty) {
        if (field is FriendSelectionModelField) return !field.isEmpty()
        if (field is FriendSelectionCountModelField) return !field.isEmpty()
        return when (val value = field.value) {
            null -> false
            is Collection<*> -> value.isNotEmpty()
            is Map<*, *> -> value.isNotEmpty()
            is Array<*> -> value.isNotEmpty()
            is CharSequence -> value.isNotBlank()
            else -> true
        }
    }
    return true
}
