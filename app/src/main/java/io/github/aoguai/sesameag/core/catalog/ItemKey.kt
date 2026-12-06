package io.github.aoguai.sesameag.core.catalog

/**
 * [LOCAL FEATURE] 小项唯一标识：大项代码 + 小项字段代码。
 *
 * 大项代码即 ModelTask 子类的 simpleName（如 AntForest），小项代码即 ModelField.code
 * （如 forestMarket）。配置、状态、统计、风控屏蔽全部以该键对齐。
 */
data class ItemKey(
    val model: String,
    val field: String,
) {
    init {
        require(model.isNotBlank()) { "大项代码不能为空" }
        require(field.isNotBlank()) { "小项代码不能为空" }
    }

    /** 大项级占位（无法归因到具体小项时使用，只统计不屏蔽）。 */
    val isModelLevel: Boolean get() = this.field == MODEL_LEVEL_FIELD

    override fun toString(): String = "$model/$field"

    companion object {
        const val MODEL_LEVEL_FIELD = "*"

        fun model(model: String): ItemKey = ItemKey(model, MODEL_LEVEL_FIELD)

        /** 解析 `大项/小项` 字符串，格式非法时返回 null。 */
        fun parse(text: String): ItemKey? {
            val separator = text.indexOf('/')
            if (separator <= 0 || separator >= text.lastIndex) return null
            val model = text.substring(0, separator).trim()
            val field = text.substring(separator + 1).trim()
            if (model.isEmpty() || field.isEmpty()) return null
            return ItemKey(model, field)
        }
    }
}
