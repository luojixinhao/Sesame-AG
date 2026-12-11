package io.github.aoguai.sesameag.core.config

import io.github.aoguai.sesameag.model.BaseModel

/**
 * [LOCAL FEATURE] 运行时读取当前风险模式。
 *
 * 配置尚未加载、单元测试或模型初始化失败时回退 [RiskMode.BALANCED]，
 * 保证退避、并发和会话证据都有确定值。
 */
object RiskModeRuntime {
    fun current(): RiskMode =
        runCatching { RiskMode.fromCode(BaseModel.riskMode.value) }
            .getOrDefault(RiskMode.BALANCED)

    fun profile(): RiskProfile = RiskProfiles.of(current())
}
