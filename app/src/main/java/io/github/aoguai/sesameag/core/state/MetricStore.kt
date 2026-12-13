package io.github.aoguai.sesameag.core.state

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.aoguai.sesameag.storage.StoreAccess
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.maps.UserMap
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * [LOCAL FEATURE] 业务指标存储。
 *
 * 落盘位置：`config/<账号>/lxself-metrics.json`，供 dashboard 展示余额类与当日类数据。
 *
 * 与旧 `config/runtime-metrics.json` 的区别：
 * - 按账号隔离（旧版是全局单文件，多账号会互相覆盖）；
 * - 余额类跨天保留，当日类按 `dayKey` 清零；
 * - 只写入，不触发任何配置变更。
 */
object MetricStore {
    private const val TAG = "MetricStore"
    const val FILE_NAME = "lxself-metrics.json"

    /** 指标键：`分组.名称`，如 `forest.currentEnergy`。 */
    object Keys {
        // 森林
        const val FOREST_TODAY_OBTAINED = "forest.todayObtained"
        const val FOREST_TODAY_ROBBED = "forest.todayRobbed"
        const val FOREST_CURRENT_ENERGY = "forest.currentEnergy"
        const val FOREST_TODAY_COLLECTED = "forest.todayCollected"
        const val FOREST_TODAY_HELPED = "forest.todayHelped"
        const val FOREST_TODAY_WATERED = "forest.todayWatered"
        /** 今日能量雨结算获得（g）。 */
        const val FOREST_ENERGY_RAIN_TODAY = "forest.energyRainToday"
        /** 今日打地鼠结算获得（g）。 */
        const val FOREST_WHACK_MOLE_TODAY = "forest.whackMoleToday"
        /** 今日其他来源获得 = 今日获得 - 能量雨 - 打地鼠；导出时派生，不落盘。 */
        const val FOREST_OTHER_OBTAINED_TODAY = "forest.otherObtainedToday"

        // 农场
        const val FARM_FERTILIZER_BALANCE = "farm.fertilizerBalance"
        const val FARM_FERTILIZER_GAINED_TODAY = "farm.fertilizerGainedToday"
        const val FARM_MANURE_SPREAD_TODAY = "farm.manureSpreadToday"

        // 庄园
        const val FARM_FAMILY_TODAY_INTIMATE = "farm.familyTodayIntimate"
        const val FARM_FAMILY_TOTAL_INTIMATE = "farm.familyTotalIntimate"

        // 会员
        const val MEMBER_POINT = "member.point"
        const val MEMBER_MERCHANT_POINT = "member.merchantPoint"
        /** 当日首次观测到的会员积分余额；今日新增按它与当前余额的差计算。 */
        const val MEMBER_POINT_DAY_START = "member.pointDayStart"
        const val MEMBER_POINT_TODAY = "member.pointToday"
        const val MEMBER_MERCHANT_POINT_DAY_START = "member.merchantPointDayStart"
        const val MEMBER_MERCHANT_POINT_TODAY = "member.merchantPointToday"

        // 芝麻信用
        const val SESAME_GRAIN = "sesame.grain"

        // 芝麻炼金
        const val SESAME_ALCHEMY_GOLD_TODAY = "sesame.alchemyGoldToday"
        const val SESAME_ALCHEMY_GOLD_BALANCE = "sesame.alchemyGoldBalance"
        const val SESAME_ALCHEMY_FINISH_COUNT = "sesame.alchemyFinishCount"
        const val SESAME_ALCHEMY_FREE_NUM = "sesame.alchemyFreeNum"
        const val SESAME_ALCHEMY_AVAILABLE_NUM = "sesame.alchemyAvailableNum"
        const val SESAME_ALCHEMY_COST = "sesame.alchemyCost"

        // 绿色经营
        const val GREEN_FINANCE_GREEN_LEAF_COUNT = "greenFinance.greenLeafCount"
        const val GREEN_FINANCE_COLLECTED_TODAY = "greenFinance.collectedToday"
        const val GREEN_FINANCE_STOLEN_TODAY = "greenFinance.stolenToday"

        // 金豆
        const val GOLDEN_BEAN = "goldenBean.balance"

        // 网商银行
        const val MYBANK_WELFARE_POINT = "mybank.welfarePoint"

        // 运动
        const val SPORTS_TODAY_STEPS = "sports.todaySteps"
        const val SPORTS_DONATED_STEPS = "sports.donatedSteps"

        // 新村
        const val STALL_COIN = "stall.coin"
        const val STALL_MANURE = "stall.manure"

        // 海洋
        const val OCEAN_CLEAN_TODAY = "ocean.cleanToday"
        const val OCEAN_CERT_TOTAL = "ocean.certTotal"
    }

    /** 当日类指标：跨天清零。其余视为余额类，跨天保留。 */
    private val DAILY_KEYS = setOf(
        Keys.FOREST_TODAY_OBTAINED,
        Keys.FOREST_TODAY_ROBBED,
        Keys.FOREST_TODAY_COLLECTED,
        Keys.FOREST_TODAY_HELPED,
        Keys.FOREST_TODAY_WATERED,
        Keys.FARM_FERTILIZER_GAINED_TODAY,
        Keys.FARM_MANURE_SPREAD_TODAY,
        Keys.FARM_FAMILY_TODAY_INTIMATE,
        Keys.SPORTS_TODAY_STEPS,
        Keys.SPORTS_DONATED_STEPS,
        Keys.OCEAN_CLEAN_TODAY,
        Keys.FOREST_ENERGY_RAIN_TODAY,
        Keys.FOREST_WHACK_MOLE_TODAY,
        Keys.FOREST_OTHER_OBTAINED_TODAY,
        Keys.MEMBER_POINT_DAY_START,
        Keys.MEMBER_POINT_TODAY,
        Keys.MEMBER_MERCHANT_POINT_DAY_START,
        Keys.MEMBER_MERCHANT_POINT_TODAY,
        Keys.SESAME_ALCHEMY_GOLD_TODAY,
        Keys.SESAME_ALCHEMY_FREE_NUM,
        Keys.SESAME_ALCHEMY_AVAILABLE_NUM,
        Keys.GREEN_FINANCE_COLLECTED_TODAY,
        Keys.GREEN_FINANCE_STOLEN_TODAY,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Snapshot(
        val dayKey: String = "",
        val updatedAtMs: Long = 0L,
        val values: MutableMap<String, Long> = LinkedHashMap(),
        /** 每个指标的采集时间，便于 dashboard 展示“数据新鲜度”。 */
        val updatedAt: MutableMap<String, Long> = LinkedHashMap(),
    )

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val cache = ConcurrentHashMap<String, Snapshot>()

    private fun ownerKey(userId: String? = null): String =
        (userId ?: UserMap.currentUid)?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    private fun metricsFile(owner: String): File =
        if (owner == "default") {
            Files.child(Files.CONFIG_DIR, FILE_NAME)
        } else {
            Files.child(Files.child(Files.CONFIG_DIR, owner), FILE_NAME)
        }

    @Synchronized
    private fun load(owner: String): Snapshot {
        cache[owner]?.let { return it }
        val snapshot = runCatching {
            val file = metricsFile(owner)
            if (!file.exists() || file.length() <= 0L) {
                Snapshot(dayKey = ItemStateStore.dayKey())
            } else {
                mapper.readValue(Files.readText(file), Snapshot::class.java)
            }
        }.getOrElse { error ->
            Log.printStackTrace(TAG, "读取指标文件失败", error)
            Snapshot(dayKey = ItemStateStore.dayKey())
        }
        cache[owner] = snapshot
        return snapshot
    }

    private fun persist(
        owner: String,
        snapshot: Snapshot,
    ) {
        runCatching {
            Files.writeAtomically(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot), metricsFile(owner))
        }.onFailure { Log.printStackTrace(TAG, "保存指标文件失败", it) }
    }

    /** 跨天滚动：只清当日类指标。 */
    private fun normalized(current: Snapshot): Snapshot {
        val today = ItemStateStore.dayKey()
        if (current.dayKey == today) return current
        val kept = current.values.filterKeys { it !in DAILY_KEYS }
        val keptAt = current.updatedAt.filterKeys { it !in DAILY_KEYS }
        return current.copy(dayKey = today, values = LinkedHashMap(kept), updatedAt = LinkedHashMap(keptAt))
    }

    @Synchronized
    private fun mutate(
        owner: String,
        block: (Snapshot) -> Unit,
    ): Snapshot {
        val current = normalized(load(owner))
        block(current)
        val next = current.copy(updatedAtMs = System.currentTimeMillis())
        cache[owner] = next
        persist(owner, next)
        return next
    }

    /** 写入指标；[value] 为 null 时忽略。 */
    @JvmStatic
    fun put(
        key: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            snapshot.values[key] = value
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 仅当新值大于当前值时写入，用于“今日最大值”这类单调指标。 */
    @JvmStatic
    fun putMax(
        key: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            val current = snapshot.values[key]
            if (current != null && value <= current) return@mutate
            snapshot.values[key] = value
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 累加当日类指标（如今日获得肥料）。 */
    @JvmStatic
    fun add(
        key: String,
        delta: Long,
        userId: String? = null,
    ) {
        if (delta == 0L || key.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            snapshot.values[key] = (snapshot.values[key] ?: 0L) + delta
            snapshot.updatedAt[key] = System.currentTimeMillis()
        }
    }

    /** 批量写入指标，避免一次查询触发多次落盘。null 值忽略。 */
    @JvmStatic
    fun putAll(
        values: Map<String, Long?>,
        userId: String? = null,
    ) {
        if (values.isEmpty()) return
        mutate(ownerKey(userId)) { snapshot ->
            val now = System.currentTimeMillis()
            values.forEach { (key, value) ->
                if (key.isBlank() || value == null) return@forEach
                snapshot.values[key] = value
                snapshot.updatedAt[key] = now
            }
        }
    }

    /**
     * 记录余额类指标，并维护“日初基线 → 今日增量”。
     *
     * 当日第一次观测时把 [value] 记为 [baselineKey]；之后 [deltaKey] = 当前余额 - 日初基线，
     * 余额被消耗导致下降时按 0 处理。跨天由 [DAILY_KEYS] 清空后重新建基线。
     */
    @JvmStatic
    fun observeDailyDelta(
        balanceKey: String,
        baselineKey: String,
        deltaKey: String,
        value: Long?,
        userId: String? = null,
    ) {
        if (value == null || value < 0L) return
        if (balanceKey.isBlank() || baselineKey.isBlank() || deltaKey.isBlank()) return
        mutate(ownerKey(userId)) { snapshot ->
            val now = System.currentTimeMillis()
            if (snapshot.values[baselineKey] == null) {
                snapshot.values[baselineKey] = value
                snapshot.updatedAt[baselineKey] = now
            }
            val start = snapshot.values[baselineKey] ?: value
            snapshot.values[balanceKey] = value
            snapshot.updatedAt[balanceKey] = now
            snapshot.values[deltaKey] = (value - start).coerceAtLeast(0L)
            snapshot.updatedAt[deltaKey] = now
        }
    }

    @JvmStatic
    fun get(
        key: String,
        userId: String? = null,
    ): Long? = normalized(snapshot(userId)).values[key]

    @JvmStatic
    fun snapshot(userId: String? = null): Snapshot = load(ownerKey(userId))

    /** 供状态导出使用：扁平键 → 值。 */
    @JvmStatic
    fun exportValues(userId: String? = null): Map<String, Long> =
        LinkedHashMap(normalized(snapshot(userId)).values)

    /** 供状态导出使用：按分组聚合，便于面板直接渲染。 */
    @JvmStatic
    fun exportGroups(userId: String? = null): Map<String, Map<String, Long>> {
        val result = LinkedHashMap<String, MutableMap<String, Long>>()
        normalized(snapshot(userId)).values.forEach { (key, value) ->
            val separator = key.indexOf('.')
            val group = if (separator > 0) key.substring(0, separator) else "other"
            val name = if (separator > 0) key.substring(separator + 1) else key
            result.getOrPut(group) { LinkedHashMap() }[name] = value
        }
        return result
    }

    @JvmStatic
    fun resetUser(userId: String? = null) {
        val owner = ownerKey(userId)
        val fresh = Snapshot(dayKey = ItemStateStore.dayKey(), updatedAtMs = System.currentTimeMillis())
        cache[owner] = fresh
        persist(owner, fresh)
    }
}
