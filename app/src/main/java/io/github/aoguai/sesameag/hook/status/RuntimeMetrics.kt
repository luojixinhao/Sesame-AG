package io.github.aoguai.sesameag.hook.status

import io.github.aoguai.sesameag.hook.server.ServerCommon
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TimeUtil
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * [LOCAL FEATURE] 任务运行期采集的业务指标，供状态导出与 dashboard 展示。
 *
 * 指标持久化到独立配置文件：目标进程被回收重启后，当日已累计的指标不会归零；
 * 跨天时只清空当日计数，余额类指标继续保留。
 */
object RuntimeMetrics {
    private const val FILE_NAME = "runtime-metrics.json"

    private data class State(
        val day: String = "",
        val forestTodayObtained: Long? = null,
        val forestTodayRobbed: Long? = null,
        val forestCurrentEnergy: Long? = null,
        val orchardFertilizerBalance: Long? = null,
        val fertilizerGainedToday: Long = 0L,
        val familyTodayIntimate: Long? = null,
        val familyTotalIntimate: Long? = null,
        val memberPointBalance: Long? = null,
        val merchantPointBalance: Long? = null,
        val sesameGrainBalance: Long? = null,
        val goldenBeanBalance: Long? = null,
    )

    private val state = AtomicReference(State())
    private val loaded = AtomicBoolean(false)

    private fun metricsFile(): File = Files.child(Files.CONFIG_DIR, FILE_NAME)

    private fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return
        runCatching {
            val file = metricsFile()
            if (file.exists() && file.length() > 0L) {
                state.set(ServerCommon.jsonMapper.readValue(Files.readText(file), State::class.java))
            }
        }
    }

    private fun persist(current: State) {
        runCatching { Files.writeAtomically(ServerCommon.jsonMapper.writeValueAsString(current), metricsFile()) }
    }

    /** 跨天只清空当日计数，余额类指标跨天保留。 */
    private fun normalized(current: State): State {
        val today = TimeUtil.getDateStr()
        return if (current.day == today) {
            current
        } else {
            current.copy(
                day = today,
                forestTodayObtained = null,
                forestTodayRobbed = null,
                fertilizerGainedToday = 0L,
                familyTodayIntimate = null,
            )
        }
    }

    @Synchronized
    private fun update(block: (State) -> State) {
        ensureLoaded()
        val next = state.updateAndGet { current -> block(normalized(current)) }
        persist(next)
        mirrorToMetricStore(next)
    }

    /**
     * [LOCAL FEATURE] 同步到按账号隔离的 [io.github.aoguai.sesameag.core.state.MetricStore]。
     *
     * 旧实现落盘在全局 `runtime-metrics.json`，多账号会互相覆盖；新面板统一读
     * `lxself-metrics.json`，这里做一次镜像，保证两套读取口径一致。
     */
    private fun mirrorToMetricStore(current: State) {
        runCatching {
            val Keys = io.github.aoguai.sesameag.core.state.MetricStore.Keys
            val store = io.github.aoguai.sesameag.core.state.MetricStore
            store.put(Keys.FOREST_TODAY_OBTAINED, current.forestTodayObtained)
            store.put(Keys.FOREST_TODAY_ROBBED, current.forestTodayRobbed)
            store.put(Keys.FOREST_CURRENT_ENERGY, current.forestCurrentEnergy)
            store.put(Keys.FARM_FERTILIZER_BALANCE, current.orchardFertilizerBalance)
            store.put(Keys.FARM_FERTILIZER_GAINED_TODAY, current.fertilizerGainedToday)
            store.put(Keys.FARM_FAMILY_TODAY_INTIMATE, current.familyTodayIntimate)
            store.put(Keys.FARM_FAMILY_TOTAL_INTIMATE, current.familyTotalIntimate)
            store.put(Keys.MEMBER_POINT, current.memberPointBalance)
            store.put(Keys.MEMBER_MERCHANT_POINT, current.merchantPointBalance)
            store.put(Keys.SESAME_GRAIN, current.sesameGrainBalance)
            store.put(Keys.GOLDEN_BEAN, current.goldenBeanBalance)
        }.onFailure { Log.printStackTrace("RuntimeMetrics", "同步指标到 MetricStore 失败", it) }
    }

    fun updateForest(
        todayObtained: Long?,
        todayRobbed: Long?,
        currentEnergy: Long?,
    ) = update { current ->
        current.copy(
            forestTodayObtained = todayObtained ?: current.forestTodayObtained,
            forestTodayRobbed = todayRobbed ?: current.forestTodayRobbed,
            forestCurrentEnergy = currentEnergy ?: current.forestCurrentEnergy,
        )
    }

    fun addFertilizerGained(amount: Long) {
        if (amount <= 0L) return
        update { current -> current.copy(fertilizerGainedToday = current.fertilizerGainedToday + amount) }
    }

    fun updateOrchardBalance(balance: Long?) = update { current ->
        if (balance == null || balance < 0L) current else current.copy(orchardFertilizerBalance = balance)
    }

    fun updateFamilyIntimacy(
        todayIntimate: Long?,
        totalIntimate: Long?,
    ) = update { current ->
        current.copy(
            familyTodayIntimate = todayIntimate ?: current.familyTodayIntimate,
            familyTotalIntimate = totalIntimate ?: current.familyTotalIntimate,
        )
    }

    fun updateMemberPoint(balance: Long?) = update { current ->
        if (balance == null || balance < 0L) current else current.copy(memberPointBalance = balance)
    }

    fun updateMerchantPoint(balance: Long?) = update { current ->
        if (balance == null || balance < 0L) current else current.copy(merchantPointBalance = balance)
    }

    fun updateSesameGrain(balance: Long?) = update { current ->
        if (balance == null || balance < 0L) current else current.copy(sesameGrainBalance = balance)
    }

    fun updateGoldenBean(balance: Long?) = update { current ->
        if (balance == null || balance < 0L) current else current.copy(goldenBeanBalance = balance)
    }

    @Synchronized
    fun snapshot(): Map<String, Any?> {
        ensureLoaded()
        val current = state.updateAndGet { normalized(it) }
        return linkedMapOf(
            "forestTodayObtained" to current.forestTodayObtained,
            "forestTodayRobbed" to current.forestTodayRobbed,
            "forestCurrentEnergy" to current.forestCurrentEnergy,
            "orchardFertilizerBalance" to current.orchardFertilizerBalance,
            "fertilizerGainedToday" to current.fertilizerGainedToday,
            "familyTodayIntimate" to current.familyTodayIntimate,
            "familyTotalIntimate" to current.familyTotalIntimate,
            "memberPoint" to current.memberPointBalance,
            "merchantPoint" to current.merchantPointBalance,
            "sesameGrain" to current.sesameGrainBalance,
            "goldenBean" to current.goldenBeanBalance,
        )
    }
}
