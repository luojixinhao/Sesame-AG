package io.github.aoguai.sesameag.core.state

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.storage.StoreAccess
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TimeUtil
import io.github.aoguai.sesameag.util.maps.UserMap
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * [LOCAL FEATURE] 小项状态存储。
 *
 * 落盘位置：`config/<账号>/lxself-state.json`（与配置分离，永不外发）。
 * - 与旧版 `status.json` / `runtime.json` / `task-execution-stats.json` 完全隔离；
 * - 配置只读：本类只写状态，不触碰任何配置字段；
 * - 跨天只清 `today`，累计计数与屏蔽记录保留。
 */
object ItemStateStore {
    private const val TAG = "ItemStateStore"
    const val FILE_NAME = "lxself-state.json"
    const val BACKUP_FILE_NAME = "lxself-state.backup.json"

    /** 状态写盘最短间隔（毫秒）；节流期间的最新快照由 [flushPending] 补齐。 */
    private const val PERSIST_MIN_INTERVAL_MS = 3_000L

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    /** 落盘结构：小项键 → 状态。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Snapshot(
        val schemaVersion: Int = 1,
        val dayKey: String = "",
        val updatedAtMs: Long = 0L,
        val items: MutableMap<String, ItemStateRecord> = LinkedHashMap(),
        /** 模块级风控提示：`大项 → 服务端整模块受限文案`，仅用于 dashboard 建议。 */
        val moduleRiskHints: MutableMap<String, String> = LinkedHashMap(),
        /**
         * [LOCAL FEATURE] 无法归因到具体小项的风控命中。
         *
         * 为了不连坐同模块的其它功能，这类命中不会写屏蔽；但必须让用户看到，
         * 否则会出现"面板一片正常、实际一直被服务端拒绝"的假象。只保留最近若干条。
         */
        val unattributedRisks: MutableList<UnattributedRisk> = mutableListOf(),
        /**
         * [LOCAL FEATURE] 循环继续游标：下一轮从该大项开始。
         *
         * 大项被风控屏蔽后，本轮不再碰它；下一轮直接从它后面的大项起跑，
         * 避免每轮都把时间耗在确定被拒的模块上。全部大项轮完一圈后自然绕回。
         */
        var rotationStartModel: String = "",
    )

    /** 一条无法归因的风控命中。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class UnattributedRisk(
        val atMs: Long = 0L,
        val level: String = "",
        val code: String = "",
        val message: String = "",
        val source: String = "",
        val count: Int = 1,
    ) {
        companion object {
            const val MAX_UNATTRIBUTED = 10
        }
    }

    /** 序列化载体：ItemKey 展开成纯字符串，ItemError 直接内联。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ItemStateRecord(
        val key: String = "",
        val name: String = "",
        val state: String = "PENDING",
        val blockedUntilMs: Long = 0L,
        val blockReason: String = "",
        val blockDays: Int = 0,
        val blockedSource: String = "",
        val pausedUntilMs: Long = 0L,
        val pauseReason: String = "",
        val runCount: Long = 0L,
        val failCount: Long = 0L,
        val riskCount: Long = 0L,
        val lastRunAtMs: Long = 0L,
        val lastDoneAtMs: Long = 0L,
        val lastDurationMs: Long = 0L,
        val intervalMs: Long = 0L,
        val dependsOn: List<String> = emptyList(),
        val today: ItemTodayCounters = ItemTodayCounters(),
        val errors: List<ItemError> = emptyList(),
        /**
         * [LOCAL FEATURE] 最近一次登记执行时使用的大项执行令牌。
         *
         * `ItemRecorder.begin()` 一轮会登记该大项下所有已启用小项，
         * 若每个小项各自累加，面板上的「次数」就变成「轮数 × 小项数」。
         * 这里记住令牌，同一次大项执行内的重复登记直接跳过。
         */
        val runToken: String = "",
    )

    private val cache = ConcurrentHashMap<String, Snapshot>()
    private val loaded = ConcurrentHashMap<String, Boolean>()

    /** 写盘节流：最短落盘间隔与挂起待写的快照。 */
    private val lastPersistAt = ConcurrentHashMap<String, Long>()
    private val pendingPersist = ConcurrentHashMap<String, Snapshot>()

    /**
     * [LOCAL FEATURE] 状态写入专用锁。
     *
     * 真机验证发现：`@Synchronized` 配合 `MutableMap` 写入时，并行执行的最后一批模块
     * （农场/信用/金豆/新村/绿色/网商/合种/保护地）统计会整体丢失。
     * 这里用一把显式锁覆盖「读缓存 → 修改 → 写缓存 → 落盘」全过程，保证串行。
     */
    private val stateLock = Any()

    @Volatile
    private var currentOwner: String? = null

    private fun ownerKey(userId: String? = null): String =
        (userId ?: UserMap.currentUid)?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    private fun stateFile(owner: String): File =
        if (owner == "default") {
            Files.child(Files.CONFIG_DIR, FILE_NAME)
        } else {
            Files.child(Files.child(Files.CONFIG_DIR, owner), FILE_NAME)
        }

    fun dayKey(nowMs: Long = System.currentTimeMillis()): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(nowMs))

    /** 载入缓存；与 [mutate] 共用同一把锁，避免锁顺序不一致。 */
    private fun load(owner: String): Snapshot = synchronized(stateLock) {
        if (loaded[owner] == true) {
            return@synchronized cache[owner] ?: Snapshot()
        }
        val snapshot = runCatching {
            val file = stateFile(owner)
            if (!file.exists() || file.length() <= 0L) {
                Snapshot(dayKey = dayKey())
            } else {
                mapper.readValue(Files.readText(file), Snapshot::class.java)
            }
        }.getOrElse { error ->
            Log.printStackTrace(TAG, "读取状态文件失败，使用空状态", error)
            Snapshot(dayKey = dayKey())
        }
        loaded[owner] = true
        cache[owner] = snapshot
        currentOwner = owner
        snapshot
    }

    private fun persist(
        owner: String,
        snapshot: Snapshot,
    ) {
        // [LOCAL FEATURE] 写盘节流：状态文件可达数十 KB，一轮任务内会有上百次小项更新，
        // 每次都原子写会明显拖慢执行并放大 IO。这里限制最短间隔，最后一次由
        // flushPending() 在任务结束时补齐，保证不丢数据。
        val now = System.currentTimeMillis()
        val last = lastPersistAt[owner] ?: 0L
        if (now - last < PERSIST_MIN_INTERVAL_MS) {
            pendingPersist[owner] = snapshot
            return
        }
        lastPersistAt[owner] = now
        pendingPersist.remove(owner)
        runCatching {
            val file = stateFile(owner)
            val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot)
            Files.writeAtomically(json, file)
        }.onFailure { Log.printStackTrace(TAG, "保存状态文件失败", it) }
    }

    /** 把节流期间挂起的快照立即落盘（任务结束/读取前调用）。 */
    @JvmStatic
    fun flushPending(userId: String? = null) {
        val owner = ownerKey(userId)
        synchronized(stateLock) {
            val pending = pendingPersist.remove(owner) ?: return
            lastPersistAt[owner] = System.currentTimeMillis()
            runCatching {
                val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(pending)
                Files.writeAtomically(json, stateFile(owner))
            }.onFailure { Log.printStackTrace(TAG, "刷新状态文件失败", it) }
        }
    }

    /**
     * 跨天滚动：只清当日计数，保留累计计数、间隔基线、屏蔽/暂停窗口与异常。
     *
     * 不能直接清空 `items`：那样会让每天第一次写入之后所有小项都变回 PENDING，
     * 面板上显示成「全部任务未完成」，累计次数也全部归零（真机 10.31.30.8 每天复现）。
     *
     * [LOCAL FEATURE] 未归因风控必须一起清空：它们代表「那一刻请求被服务端拒绝」，
     * 隔天再显示只会让用户以为今天仍在持续被拒（真机 12-07 的条目一直挂到 12-08）。
     */
    private fun rollToDay(
        items: Map<String, ItemStateRecord>,
        today: String,
    ): LinkedHashMap<String, ItemStateRecord> {
        val rolled = LinkedHashMap<String, ItemStateRecord>(items.size)
        items.forEach { (key, record) ->
            rolled[key] =
                if (record.today.dayKey == today) {
                    record
                } else {
                    record.copy(today = ItemTodayCounters(dayKey = today))
                }
        }
        return rolled
    }

    /** 跨天快照：滚动当日计数，并清掉只属于上一天的风控痕迹。 */
    private fun rollSnapshot(
        loaded: Snapshot,
        today: String,
    ): Snapshot =
        loaded.copy(
            dayKey = today,
            items = rollToDay(loaded.items, today),
            moduleRiskHints = LinkedHashMap(loaded.moduleRiskHints),
            unattributedRisks = ArrayList(),
        )

    /**
     * [LOCAL FEATURE] 剔除不属于当天的未归因风控。
     *
     * 只在跨天滚动时清空是不够的：如果当天早些时候已经被旧逻辑滚动过 `dayKey`，
     * 之后再也不会触发跨天分支，前一天残留的条目就会一直挂在面板上
     * （真机 12-08 升级后 `.8`、`.80` 仍显示 12-07 的命中即为此）。
     * 这里改为按 `atMs` 逐条比对日期，每次读写都执行，与滚动时机解耦。
     */
    private fun pruneStaleUnattributed(
        snapshot: Snapshot,
        today: String,
    ) {
        snapshot.unattributedRisks.removeAll { risk ->
            risk.atMs <= 0L || dayKey(risk.atMs) != today
        }
    }

    /** 读-改-写，跨天自动滚动。 */
    private fun mutate(
        owner: String,
        block: (Snapshot) -> Unit,
    ): Snapshot = synchronized(stateLock) {
        val loadedSnapshot = load(owner)
        val today = dayKey()
        // [LOCAL FEATURE] items 必须是独立副本：跨天 copy() 后若直接改原 map，
        // 缓存里的旧对象会被同步污染；这里统一深拷贝一层，改完再整体替换。
        val snapshot = if (loadedSnapshot.dayKey == today) {
            loadedSnapshot.copy(items = LinkedHashMap(loadedSnapshot.items),
                moduleRiskHints = LinkedHashMap(loadedSnapshot.moduleRiskHints),
                unattributedRisks = ArrayList(loadedSnapshot.unattributedRisks))
        } else {
            rollSnapshot(loadedSnapshot, today)
        }
        pruneStaleUnattributed(snapshot, today)
        block(snapshot)
        val next = snapshot.copy(updatedAtMs = System.currentTimeMillis())
        cache[owner] = next
        loaded[owner] = true
        persist(owner, next)
        next
    }

    /**
     * [LOCAL FEATURE] 读取循环继续游标（下一轮起始大项）。
     *
     * 返回空串表示按正常波次从头开始。
     */
    @JvmStatic
    fun rotationStartModel(userId: String? = null): String =
        synchronized(stateLock) { load(ownerKey(userId)).rotationStartModel }

    /**
     * [LOCAL FEATURE] 记录循环继续游标。
     *
     * 大项被风控屏蔽时由执行层调用，下一轮从它之后的大项开始，
     * 不再每轮重复撞同一个被拒模块。
     */
    @JvmStatic
    fun setRotationStartModel(
        modelCode: String,
        userId: String? = null,
    ) {
        val owner = ownerKey(userId)
        mutate(owner) { snapshot -> snapshot.rotationStartModel = modelCode }
    }

    /** 清空循环继续游标（一轮完整跑完后回到默认顺序）。 */
    @JvmStatic
    fun clearRotationStartModel(userId: String? = null) {
        val owner = ownerKey(userId)
        mutate(owner) { snapshot -> snapshot.rotationStartModel = "" }
    }

    /**
     * 当前账号的完整快照（只读）。 */
    @JvmStatic
    fun snapshot(userId: String? = null): Snapshot {
        val owner = ownerKey(userId)
        return synchronized(stateLock) {
            // 读之前先把节流挂起的最新快照落盘，保证导出与磁盘一致。
            pendingPersist[owner]?.let { pending ->
                lastPersistAt[owner] = System.currentTimeMillis()
                pendingPersist.remove(owner)
                runCatching {
                    val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(pending)
                    Files.writeAtomically(json, stateFile(owner))
                }.onFailure { Log.printStackTrace(TAG, "读取前刷新状态失败", it) }
            }
            load(owner).let { current ->
                val today = dayKey()
                // 导出前同样滚动当天计数，否则面板会显示昨天的“今日次数”；
                // 同时清掉昨天的未归因风控，避免把旧命中当成今天的持续拒绝。
                val rolled = if (current.dayKey == today) {
                    current
                } else {
                    rollSnapshot(current, today)
                }
                // 已在当天滚动过 dayKey 的旧状态文件不会再走上面的分支，
                // 这里按 atMs 再兜底剔除一次，保证升级后第一天就能干净。
                pruneStaleUnattributed(rolled, today)
                rolled
            }
        }
    }

    /**
     * 读取单个小项状态。
     *
     * 走缓存而不触发落盘：该方法是高频调用（每个小项判定都会用），
     * 让它 flush 会引入不必要的 IO。需要与磁盘一致的场景请用 [snapshot]。
     */
    @JvmStatic
    fun recordOf(
        key: ItemKey,
        userId: String? = null,
    ): ItemState? {
        val owner = ownerKey(userId)
        return synchronized(stateLock) {
            load(owner).items[key.toString()]?.toStateOrNull()
        }
    }

    private fun ItemStateRecord.toStateOrNull(): ItemState? {
        val parsed = ItemKey.parse(key) ?: return null
        return ItemState(
            key = parsed,
            name = name,
            state = runCatching { ItemRunState.valueOf(state) }.getOrDefault(ItemRunState.PENDING),
            blockedUntilMs = blockedUntilMs,
            blockReason = blockReason,
            blockDays = blockDays,
            blockedSource = blockedSource,
            pausedUntilMs = pausedUntilMs,
            pauseReason = pauseReason,
            runCount = runCount,
            failCount = failCount,
            riskCount = riskCount,
            lastRunAtMs = lastRunAtMs,
            lastDoneAtMs = lastDoneAtMs,
            lastDurationMs = lastDurationMs,
            intervalMs = intervalMs,
            dependsOn = dependsOn,
            today = today,
            errors = errors,
            runToken = runToken,
        )
    }

    private fun ItemState.toRecord(nowMs: Long): ItemStateRecord {
        val todayCounters = if (today.dayKey == dayKey(nowMs)) {
            today
        } else {
            ItemTodayCounters(dayKey = dayKey(nowMs))
        }
        return ItemStateRecord(
            key = key.toString(),
            name = name,
            state = effectiveState(nowMs, dayKey(nowMs), onceDaily = state == ItemRunState.DONE).name,
            blockedUntilMs = blockedUntilMs,
            blockReason = blockReason,
            blockDays = blockDays,
            blockedSource = blockedSource,
            pausedUntilMs = pausedUntilMs,
            pauseReason = pauseReason,
            runCount = runCount,
            failCount = failCount,
            riskCount = riskCount,
            lastRunAtMs = lastRunAtMs,
            lastDoneAtMs = lastDoneAtMs,
            lastDurationMs = lastDurationMs,
            intervalMs = intervalMs,
            dependsOn = dependsOn,
            today = todayCounters,
            errors = errors.take(ItemState.MAX_ERRORS),
            runToken = runToken,
        )
    }

    /**
     * 更新单个小项：在现有状态上应用 [block]，返回新状态。
     *
     * [LOCAL FEATURE] 必须在同一把锁内完成「读-改-写」。
     * 真机验证发现：并发执行多个大项时，若在锁外先读 `snapshot()` 再写回，
     * 后写会覆盖先写，导致大部分模块的统计丢失（17 个模块只留下 3 个）。
     */
    @JvmStatic
    fun update(
        key: ItemKey,
        userId: String? = null,
        block: (ItemState) -> ItemState,
    ): ItemState {
        val owner = ownerKey(userId)
        val now = System.currentTimeMillis()
        var result: ItemState? = null
        mutate(owner) { snapshot ->
            val current = snapshot.items[key.toString()]?.toStateOrNull()
                ?: ItemState(key = key, name = key.toString())
            val next = block(current)
            snapshot.items[key.toString()] = next.toRecord(now)
            result = next
        }
        return result ?: ItemState(key = key, name = key.toString())
    }

    /**
     * 记录一次执行开始。
     *
     * [LOCAL FEATURE] `runToken` 用于把「同一次大项执行」内的多次登记折叠成 1 次：
     * `ItemRecorder.begin()` 会为该大项下每个已启用小项各调用一次，
     * 若每次都累加，面板「次数」会变成「轮数 × 小项数」（真机出现过单日 8668 次）。
     */
    @JvmStatic
    fun onRunStart(
        key: ItemKey,
        userId: String? = null,
        runToken: String = "",
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            // 同一次大项执行内重复登记：只刷新时间，不再累加次数。
            if (runToken.isNotBlank() && state.runToken == runToken) {
                return@update state.copy(lastRunAtMs = now, state = ItemRunState.PENDING)
            }
            val today = if (state.today.dayKey == dayKey(now)) state.today else ItemTodayCounters(dayKey = dayKey(now))
            state.copy(
                state = ItemRunState.PENDING,
                lastRunAtMs = now,
                runCount = state.runCount + 1,
                today = today.copy(runCount = today.runCount + 1),
                runToken = runToken.ifBlank { state.runToken },
            )
        }
    }

    /** 记录一次执行结束。 */
    @JvmStatic
    fun onRunEnd(
        key: ItemKey,
        success: Boolean,
        durationMs: Long,
        userId: String? = null,
        runToken: String = "",
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            val today = if (state.today.dayKey == dayKey(now)) state.today else ItemTodayCounters(dayKey = dayKey(now))
            // 同一次大项执行只结算一次失败，避免重复收尾把失败次数放大。
            val alreadySettled = runToken.isNotBlank() && state.runToken == runToken && state.state == ItemRunState.FAILED
            if (success) {
                state.copy(
                    state = ItemRunState.DONE,
                    lastDoneAtMs = now,
                    lastDurationMs = durationMs,
                    today = today,
                )
            } else if (alreadySettled) {
                state.copy(lastDurationMs = durationMs, today = today)
            } else {
                state.copy(
                    state = ItemRunState.FAILED,
                    failCount = state.failCount + 1,
                    lastDurationMs = durationMs,
                    today = today.copy(failCount = today.failCount + 1),
                    runToken = runToken.ifBlank { state.runToken },
                )
            }
        }
    }

    /**
     * [LOCAL FEATURE] 结算一次「没能真正跑完」的执行（会话失效/离线/停滞超时导致整轮取消）。
     *
     * 取消不是小项失败：`ItemRecorder.begin()` 在模块启动前就为该大项下所有已启用小项登记了
     * PENDING，若照失败结算，一次「登录超时」会被放大成上百个小项「失败」，
     * 连当日已完成的项也会被一起冲掉（真机 12-09：小米 8 森林 07:22 完成，07:27 一轮取消后 53 项变失败）。
     *
     * 因此这里只回滚本轮登记，不记失败：
     * - 本轮尚无结论（PENDING）→ 撤销这次登记的次数，状态保持 PENDING（面板显示「未执行」）；
     * - 本轮已给出结论（DONE/FAILED/BLOCKED/PAUSED）→ 原样保留，只更新耗时。
     */
    @JvmStatic
    fun onRunAborted(
        key: ItemKey,
        durationMs: Long,
        userId: String? = null,
        runToken: String = "",
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            val today = if (state.today.dayKey == dayKey(now)) state.today else ItemTodayCounters(dayKey = dayKey(now))
            // 已有结论的项不接受取消结算，避免把成功/失败/屏蔽覆盖成「未执行」。
            if (state.state != ItemRunState.PENDING) {
                return@update state.copy(lastDurationMs = durationMs, today = today)
            }
            // 令牌对不上说明登记已经被别的轮次收尾，不能回滚别人的计数。
            if (runToken.isBlank() || state.runToken != runToken) {
                return@update state.copy(lastDurationMs = durationMs, today = today)
            }
            state.copy(
                runCount = (state.runCount - 1).coerceAtLeast(0L),
                today = today.copy(runCount = (today.runCount - 1).coerceAtLeast(0L)),
                lastDurationMs = durationMs,
            )
        }
    }

    /** 写当日完成标记（每日一次性动作）。 */
    @JvmStatic
    fun markDoneToday(
        key: ItemKey,
        userId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            state.copy(
                state = ItemRunState.DONE,
                lastDoneAtMs = now,
                today = ItemTodayCounters(dayKey = dayKey(now), runCount = state.today.runCount, failCount = state.today.failCount, riskCount = state.today.riskCount)
                    .let { if (state.today.dayKey == dayKey(now)) state.today else it },
            )
        }
    }

    /** 当日是否已完成。 */
    @JvmStatic
    fun isDoneToday(
        key: ItemKey,
        userId: String? = null,
    ): Boolean = recordOf(key, userId)?.let { state ->
        state.today.dayKey == dayKey() && state.state == ItemRunState.DONE
    } ?: false

    /**
     * 写入风控屏蔽。只改状态，不动配置。
     *
     * @param untilMs 到期时间
     * @param reason 原因（resultCode 或 `backoff`）
     * @param days 服务端声明的天数（0 表示未声明）
     * @param source 触发来源（RPC 或调用栈）
     */
    @JvmStatic
    fun block(
        key: ItemKey,
        untilMs: Long,
        reason: String,
        days: Int = 0,
        source: String = "",
        error: ItemError? = null,
        userId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            val today = if (state.today.dayKey == dayKey(now)) state.today else ItemTodayCounters(dayKey = dayKey(now))
            val next = state.copy(
                state = ItemRunState.BLOCKED,
                blockedUntilMs = maxOf(state.blockedUntilMs, untilMs),
                blockReason = reason,
                blockDays = if (days > 0) days else state.blockDays,
                blockedSource = source.ifBlank { state.blockedSource },
                riskCount = state.riskCount + 1,
                today = today.copy(riskCount = today.riskCount + 1),
            )
            if (error != null) next.withError(error) else next
        }
    }

    /** 记录小项异常（不改变屏蔽状态）。 */
    @JvmStatic
    fun addError(
        key: ItemKey,
        error: ItemError,
        userId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        update(key, userId) { state ->
            val today = if (state.today.dayKey == dayKey(now)) state.today else ItemTodayCounters(dayKey = dayKey(now))
            state.withError(error).copy(
                failCount = state.failCount + 1,
                today = today.copy(failCount = today.failCount + 1),
            )
        }
    }

    /** 暂停（额度耗尽、连续失败）。 */
    @JvmStatic
    fun pause(
        key: ItemKey,
        untilMs: Long,
        reason: String,
        userId: String? = null,
    ) {
        update(key, userId) { state ->
            state.copy(
                state = ItemRunState.PAUSED,
                pausedUntilMs = maxOf(state.pausedUntilMs, untilMs),
                pauseReason = reason,
            )
        }
    }

    /** 解除屏蔽/暂停（到期清理）。 */
    @JvmStatic
    fun clearHold(
        key: ItemKey,
        userId: String? = null,
    ) {
        update(key, userId) { state ->
            state.copy(
                state = ItemRunState.PENDING,
                blockedUntilMs = 0L,
                blockReason = "",
                blockDays = 0,
                blockedSource = "",
                pausedUntilMs = 0L,
                pauseReason = "",
            )
        }
    }

    /** 清理所有已到期的屏蔽/暂停，返回被清理的小项。 */
    @JvmStatic
    fun purgeExpired(userId: String? = null): List<ItemKey> {
        val now = System.currentTimeMillis()
        val owner = ownerKey(userId)
        val expired = mutableListOf<ItemKey>()
        mutate(owner) { snapshot ->
            snapshot.items.forEach { (rawKey, record) ->
                val blocked = record.blockedUntilMs > 0L && record.blockedUntilMs <= now
                val paused = record.pausedUntilMs > 0L && record.pausedUntilMs <= now
                if (!blocked && !paused) return@forEach
                expired += ItemKey.parse(rawKey) ?: return@forEach
                snapshot.items[rawKey] = record.copy(
                    state = ItemRunState.PENDING.name,
                    blockedUntilMs = if (blocked) 0L else record.blockedUntilMs,
                    blockReason = if (blocked) "" else record.blockReason,
                    blockDays = if (blocked) 0 else record.blockDays,
                    blockedSource = if (blocked) "" else record.blockedSource,
                    pausedUntilMs = if (paused) 0L else record.pausedUntilMs,
                    pauseReason = if (paused) "" else record.pauseReason,
                )
            }
        }
        if (expired.isNotEmpty()) {
            Log.record(TAG, "风控/暂停到期恢复: ${expired.joinToString { it.toString() }}")
        }
        return expired
    }

    /**
     * [LOCAL FEATURE] 记录一次「无法归因到小项」的风控命中。
     *
     * 这类命中不会屏蔽任何东西（避免连坐同模块其它功能），因此必须单独落盘，
     * 让 dashboard 能在醒目位置提示用户处理，而不是悄悄被忽略。
     * 相同 level+code+source 的重复命中只累加次数，不刷屏。
     */
    @JvmStatic
    fun noteUnattributedRisk(
        level: String,
        code: String,
        message: String,
        source: String,
        userId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        mutate(ownerKey(userId)) { snapshot ->
            val same = snapshot.unattributedRisks.indexOfFirst {
                it.level == level && it.code == code && it.source == source
            }
            if (same >= 0) {
                val previous = snapshot.unattributedRisks[same]
                snapshot.unattributedRisks[same] = previous.copy(
                    atMs = now,
                    message = message.ifBlank { previous.message },
                    count = previous.count + 1,
                )
            } else {
                snapshot.unattributedRisks.add(
                    0,
                    UnattributedRisk(
                        atMs = now,
                        level = level,
                        code = code,
                        message = message.take(300),
                        source = source.take(200),
                    ),
                )
            }
            while (snapshot.unattributedRisks.size > UnattributedRisk.MAX_UNATTRIBUTED) {
                snapshot.unattributedRisks.removeAt(snapshot.unattributedRisks.lastIndex)
            }
        }
    }

    /** 读当前「无法归因的风控」列表（只读）。 */
    @JvmStatic
    fun unattributedRisks(userId: String? = null): List<UnattributedRisk> =
        snapshot(userId).unattributedRisks.toList()

    /** 记录模块级风控提示（服务端整模块受限），供 dashboard 建议使用。 */
    @JvmStatic
    fun noteModuleRiskHint(
        modelCode: String,
        hint: String,
        userId: String? = null,
    ) {
        if (modelCode.isBlank() || hint.isBlank()) return
        mutate(ownerKey(userId)) { snapshot -> snapshot.moduleRiskHints[modelCode] = hint }
    }

    /** 清空指定账号状态（设置页“重置今日状态”用）。 */
    @JvmStatic
    fun resetUser(userId: String? = null) {
        val owner = ownerKey(userId)
        val fresh = Snapshot(dayKey = dayKey(), updatedAtMs = System.currentTimeMillis())
        cache[owner] = fresh
        loaded[owner] = true
        persist(owner, fresh)
    }

    /**
     * 供风控批量查询：某大项下当前处于屏蔽/暂停的小项。
     */
    @JvmStatic
    fun holdingItems(
        modelCode: String,
        userId: String? = null,
    ): List<ItemState> {
        val now = System.currentTimeMillis()
        return snapshot(userId).items.values
            .mapNotNull { it.toStateOrNull() }
            .filter { it.key.model == modelCode && it.isHolding(now) }
    }

    /** 备份为 `lxself-state.backup.json`（迁移前留档）。 */
    @JvmStatic
    fun backup(userId: String? = null): Boolean {
        val owner = ownerKey(userId)
        return runCatching {
            val source = stateFile(owner)
            if (!source.exists()) return false
            val target = if (owner == "default") {
                Files.child(Files.CONFIG_DIR, BACKUP_FILE_NAME)
            } else {
                Files.child(Files.child(Files.CONFIG_DIR, owner), BACKUP_FILE_NAME)
            }
            Files.writeAtomically(Files.readText(source), target)
        }.getOrDefault(false)
    }

    /** 供测试与导出使用：把状态整理为可序列化列表。 */
    @JvmStatic
    fun exportItems(userId: String? = null): List<ItemStateRecord> =
        snapshot(userId).items.values.toList()
}
