package io.github.aoguai.sesameag.hook.status

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.fasterxml.jackson.databind.JsonNode
import io.github.aoguai.sesameag.BuildConfig
import io.github.aoguai.sesameag.core.state.CompletionKind
import io.github.aoguai.sesameag.core.state.DailyCloseStore
import io.github.aoguai.sesameag.core.state.DailyPlanStore
import io.github.aoguai.sesameag.core.state.PlanItemState
import io.github.aoguai.sesameag.data.DailyActionCatalog
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.hook.ActiveAccountSession
import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.AccountSlotRegistry
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.hook.keepalive.PersistentScheduleRegistry
import io.github.aoguai.sesameag.hook.server.ServerCommon
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.task.ModelTask
import io.github.aoguai.sesameag.task.TaskExecutionOutcome
import io.github.aoguai.sesameag.util.CommandUtil
import io.github.aoguai.sesameag.util.DataStore
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.GlobalThreadPools
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RiskItemSuspender
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.max

/**
 * 将本机运行状态覆盖写入 Download/sesame-AG/status/status-<activeUserId>.json（未登录时退回实例号）。
 *
 * 文件由 Syncthing 同步到电脑端，因此这里只做"序列化 + 覆盖写"：
 * - 每台设备的当前账号一个固定文件名，避免多设备互相覆盖产生 sync-conflict；
 * - 切换账号后清理该设备上一个账号的旧文件，避免电脑端出现重复/离线幽灵卡片；
 * - 运行中 15s 刷新、任务状态变化立即写、空闲时 5 分钟心跳；
 * - 优先经模块命令服务的 Root 通道直接写入主用户目录；Root 不可用时回退到当前用户的
 *   MediaStore 导出（目标应用进程没有模块的全部文件访问授权）。
 */
object StatusExport {
    private const val TAG = "StatusExport"
    // [LOCAL FEATURE] schemaVersion 2：新增 lxself 段（大项/小项全量状态 + 指标）。
    // 旧字段（taskStats/riskSuspended/dailyActions/metrics）保留一个版本以兼容旧面板。
    private const val SCHEMA_VERSION = 2
    private const val WRITE_INTERVAL_MS = 15_000L
    // [LOCAL FEATURE] 运行期刷新间隔 60 秒。
    //
    // 注意：这里**不是** Syncthing 冲突的原因。真机实测证明根因是写入方式——
    // 「写 .tmp + mv 覆盖」在 Android 16+/FUSE 上会换掉 inode，Syncthing 扫描时
    // 路径 stat 与句柄 stat 拿到不同元数据，报 `hashing: file changed during hashing`，
    // 文件永远传不上去；改成原地 `cp -f` 覆盖（保持 inode）后，10 秒/60 秒间隔都 0 失败。
    // 见 CommandService.copyInPlace。
    private const val RUN_TICK_MS = 60_000L
    private const val HEARTBEAT_INTERVAL_MS = 5 * 60_000L
    // [LOCAL FEATURE] 状态导出文件名前缀与老版本隔离。
    private const val EXPORT_FILE_PREFIX = "lxself-status-"
    private const val LEGACY_EXPORT_FILE_PREFIX = "status-"
    /** 清理历史文件时匹配两种前缀，避免旧文件残留成重复卡片。 */
    private const val EXPORT_FILE_LIKE = "lxself-status-%.json"
    private const val LEGACY_EXPORT_FILE_LIKE = "status-%.json"
    private const val EXPORT_DIR = "sesame-AG/status"
    // [LOCAL FEATURE] 状态文件写到主用户（user 0）下载目录，由电脑端 Syncthing 同步；
    // 目标应用进程只能访问所在用户存储，写入经模块命令服务的 Root 通道完成。
    // 必须经 /mnt/user/0/emulated/0（user 0 的 FUSE 视图）写入：直写 /data/media/0 会绕过 FUSE
    // 缓存，已存在的文件在 /storage/emulated/0 上仍读到旧内容，Syncthing 会一直同步冻结的快照。
    private const val PRIMARY_EXPORT_DIR = "/mnt/user/0/emulated/0/Download/$EXPORT_DIR"
    private const val KEY_INSTANCE_ID = "statusExportInstanceId"
    private const val KEY_DEVICE_NAME = "statusExportDeviceName"
    private const val MAX_ACCOUNTS = 8
    private const val MAX_SCHEDULES = 40
    private const val MAX_FLAGS = 400
    private const val MAX_LAST_RUN_TASKS = 120
    private const val MAX_ERROR_LENGTH = 300
    // [LOCAL FEATURE] 风控屏蔽列表与 record.log 尾部
    private const val MAX_SUSPENDED_ITEMS = 40
    private const val RECORD_LOG_LINES = 100
    // 单行截断：个别行带完整 RPC 响应，单行可达数 KB；截断只影响展示，不丢关键信息。
    private const val RECORD_LOG_LINE_MAX = 400
    private const val RECORD_LOG_CACHE_MS = 60_000L
    // 任务轮摘要取 summary.log：每轮固定 4 行统计，不含业务日志噪音。
    // 10 轮 × 4 行 + 分隔行，留足余量。
    private const val RUN_SUMMARY_LINES = 120
    private const val RUN_SUMMARIES_KEEP = 10
    // [LOCAL FEATURE] 存储服务断连后的重连间隔，避免心跳期间反复绑定。
    private const val STORAGE_RECONNECT_INTERVAL_MS = 5 * 60_000L

    /** 上一次成功写入的实质内容指纹，用于跳过重复写入（`updatedAt` 每轮都变，不能直接比 JSON）。 */
    @Volatile
    private var lastWrittenFingerprint: String? = null

    /** 上一次实际落盘的时间，用于内容不变时的强制心跳刷新。 */
    @Volatile
    private var lastWrittenAt = 0L

    private val UNSAFE_FILE_NAME_CHARS = Regex("[^A-Za-z0-9._-]+")

    private val writeLock = Any()
    private val writeQueued = AtomicBoolean(false)
    private val lastWriteAt = AtomicLong(0L)
    private val failureLogged = AtomicBoolean(false)
    private val exportLogged = AtomicBoolean(false)
    private val primaryWriteFailureLogged = AtomicBoolean(false)
    private val legacyExportCleaned = AtomicBoolean(false)

    @Volatile
    private var cachedInstanceId: String? = null

    @Volatile
    private var cachedDeviceName: String? = null

    @Volatile
    private var ticker: Job? = null

    @Volatile
    private var heartbeat: Job? = null

    @Volatile
    private var lastExportedName: String? = null

    @Volatile
    private var staleInstanceExportRemoved = false

    @Volatile
    private var recordLogTailCache: List<String> = emptyList()

    private val recordLogTailAt = AtomicLong(0L)

    // 任务轮摘要（summary.log）与 record.log 共用同一套缓存节流。
    @Volatile
    private var runSummaryCache: List<String> = emptyList()

    private val runSummaryAt = AtomicLong(0L)

    // [LOCAL FEATURE] 存储服务断连后的重连节流状态。
    private val storageReconnectQueued = AtomicBoolean(false)

    @Volatile
    private var lastStorageReconnectAt = 0L

    private data class TaskResult(
        val outcome: String,
        val durationMs: Long,
        val atMs: Long,
        /** 大项代码（ModelTask 的 simpleName），供面板准确对应大项；显示名可能与目录名不同（如「海洋」vs「神奇海洋」）。 */
        val modelCode: String = "",
    )

    private data class RunState(
        val startedAtMs: Long = 0L,
        val finishedAtMs: Long = 0L,
        val tasks: Map<String, TaskResult> = emptyMap(),
        /**
         * 本轮各结果的累计次数。按「执行次数」累加而不是按任务名去重：
         * 多轮模式下同一任务跑多次，summary.log 的统计行也记多次，两边口径必须一致。
         */
        val counters: Map<String, Int> = emptyCounters(),
    )

    private fun emptyCounters(): LinkedHashMap<String, Int> =
        linkedMapOf("success" to 0, "failed" to 0, "skipped" to 0, "cancelled" to 0, "deferred" to 0)

    private val runState = AtomicReference(RunState())

    fun beginRun() {
        runState.set(RunState(startedAtMs = System.currentTimeMillis()))
        ticker?.cancel()
        ticker =
            GlobalThreadPools.execute(Dispatchers.IO) {
                while (isActive) {
                    delay(RUN_TICK_MS)
                    writeNow("run_tick")
                }
            }
        requestWrite("run_begin", immediate = true)
    }

    fun recordOutcome(
        taskId: String,
        outcome: TaskExecutionOutcome,
        durationMs: Long,
        modelCode: String = "",
    ) {
        val name = taskId.substringBefore("-R").ifBlank { taskId }
        val now = System.currentTimeMillis()
        val userId = runCatching { AccountSessionCoordinator.currentSession()?.userId }.getOrNull()
        TaskExecutionStats.record(userId, name, outcome)
        runState.updateAndGet { current ->
            val tasks = LinkedHashMap(current.tasks)
            tasks[name] = TaskResult(outcome.name, durationMs, now, modelCode)
            current.copy(tasks = tasks, counters = current.counters.bump(outcome))
        }
        // [LOCAL FEATURE] 失败/中断/待续接即时落盘，便于 dashboard 及时反映问题；
        // 成功沿用 15 秒节流。写入方式已改为原地覆盖（保持 inode），频率不影响同步。
        requestWrite("task_${outcome.name}", immediate = outcome != TaskExecutionOutcome.SUCCESS)
    }

    /**
     * [LOCAL FEATURE] 只记次数、不落任务结果的本轮事件。
     *
     * 用于「还没启动就被跳过」「启动前被取消/异常打断」这类没有执行结果的任务：
     * 它们不进 `lastRun.tasks`（面板仍显示「本轮排队中」），但必须计入本轮统计，
     * 否则 `summary.log` 的统计行会和面板进度卡对不上。
     */
    fun recordCount(
        outcome: TaskExecutionOutcome,
        count: Int = 1,
    ) {
        if (count <= 0) return
        runState.updateAndGet { current ->
            val key = outcome.counterKey()
            current.copy(counters = current.counters + (key to current.counters.getValue(key) + count))
        }
    }

    private fun Map<String, Int>.bump(outcome: TaskExecutionOutcome): Map<String, Int> {
        val key = outcome.counterKey()
        return this + (key to getValue(key) + 1)
    }

    private fun TaskExecutionOutcome.counterKey(): String =
        when (this) {
            TaskExecutionOutcome.SUCCESS -> "success"
            TaskExecutionOutcome.FAILED -> "failed"
            TaskExecutionOutcome.SKIPPED -> "skipped"
            TaskExecutionOutcome.CANCELLED -> "cancelled"
            TaskExecutionOutcome.DEFERRED -> "deferred"
        }

    fun endRun() {
        val previous = runState.getAndUpdate { current ->
            if (current.startedAtMs == 0L) current else current.copy(finishedAtMs = System.currentTimeMillis())
        }
        if (previous.startedAtMs == 0L) return
        ticker?.cancel()
        ticker = null
        GlobalThreadPools.execute(Dispatchers.IO) { writeNow("run_end") }
    }

    fun requestWrite(
        reason: String,
        immediate: Boolean = false,
    ) {
        ensureHeartbeat()
        val now = System.currentTimeMillis()
        if (!immediate && now - lastWriteAt.get() < WRITE_INTERVAL_MS) return
        if (!writeQueued.compareAndSet(false, true)) return
        GlobalThreadPools.execute(Dispatchers.IO) {
            try {
                writeNow(reason)
            } finally {
                writeQueued.set(false)
            }
        }
    }

    /** 空闲时也保持 updatedAt 新鲜，电脑端据此区分"待命中"与"进程已退出"。 */
    private fun ensureHeartbeat() {
        if (heartbeat?.isActive == true) return
        synchronized(writeLock) {
            if (heartbeat?.isActive == true) return
            heartbeat =
                GlobalThreadPools.execute(Dispatchers.IO) {
                    while (isActive) {
                        delay(HEARTBEAT_INTERVAL_MS)
                        writeNow("heartbeat")
                    }
                }
        }
    }

    /**
     * [LOCAL FEATURE] 生成“实质内容”指纹：剔除每轮都会变化的字段。
     *
     * `updatedAt`/`updatedAtText`/`reason` 只表示“这次快照的时机”，不代表状态变化；
     * 保留它们写入文件可让电脑端区分待命与退出，但不能用于判断是否需要重写。
     */
    private fun snapshotFingerprint(snapshot: Map<String, Any?>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        snapshot.forEach { (key, value) ->
            if (key == "updatedAt" || key == "updatedAtText" || key == "reason") return@forEach
            digest.update(key.toByteArray(Charsets.UTF_8))
            digest.update(ServerCommon.jsonMapper.writeValueAsBytes(value))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeNow(reason: String) {
        synchronized(writeLock) {
            val context = ApplicationHook.appContext ?: return
            lastWriteAt.set(System.currentTimeMillis())
            try {
                val session = runCatching { AccountSessionCoordinator.currentSession() }.getOrNull()
                val activeUserId = session?.userId
                val snapshot = buildSnapshot(reason, session)
                val json = ServerCommon.jsonMapper.writeValueAsString(snapshot)
                // 指纹剔除每次都变的字段，只反映真正的状态变化。
                val fingerprint = snapshotFingerprint(snapshot)
                val fileName = exportFileName(activeUserId)
                // [LOCAL FEATURE] 内容没变就不重写文件。
                // 只比较实质内容：`updatedAt`/`reason` 每次都会变，不能作为“是否值得重写”的依据；
                // 但保留它们，让“进程还活着”的心跳仍然按时刷新文件时间。
                // 内容无实质变化时不重写，减少无意义的落盘与同步流量；
                // 但超过心跳间隔仍强制刷新一次，让电脑端能区分“待命中”与“进程已退出”。
                val now = System.currentTimeMillis()
                if (fingerprint == lastWrittenFingerprint && now - lastWrittenAt < HEARTBEAT_INTERVAL_MS) {
                    lastWriteAt.set(now)
                    return
                }
                if (writeToPrimaryUser(fileName, json)) {
                    lastWrittenFingerprint = fingerprint
                    lastWrittenAt = now
                    removeLegacyExports(context)
                    // 主用户写入恢复后，清掉之前回退期间产生的 " (N)" 冲突副本。
                    removeConflictCopies(context, fileName)
                    if (activeUserId != null) removeOwnStaleInstanceExport(fileName)
                } else {
                    // [LOCAL FEATURE] 模块覆盖安装/进程重建后 binder 会断开且不会自动重连，
                    // 之后每次心跳都只能走 MediaStore 回退并产生重复文件；这里后台发起重连，
                    // 成功后的下一次心跳回到主用户写入。
                    scheduleStorageReconnect(context)
                    val writtenName = writeToDownloads(context, fileName, json)
                    lastWrittenFingerprint = fingerprint
                    lastWrittenAt = now
                    removeConflictCopies(context, fileName, keepName = writtenName)
                    if (activeUserId != null) removeStaleExports(context, writtenName)
                }
                if (exportLogged.compareAndSet(false, true)) {
                    Log.record(TAG, "运行状态已导出: $PRIMARY_EXPORT_DIR/$fileName")
                }
            } catch (e: Exception) {
                if (failureLogged.compareAndSet(false, true)) {
                    Log.printStackTrace(TAG, "导出运行状态失败", e)
                }
            }
        }
    }

    /**
     * [LOCAL FEATURE] 存储服务断连后在后台重新绑定，最多每 5 分钟一次。
     *
     * 绑定本身会阻塞等待，不能在状态写入线程里同步等待；这里只发起重连，成功后的下一次心跳自然走主用户写入。
     */
    private fun scheduleStorageReconnect(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastStorageReconnectAt < STORAGE_RECONNECT_INTERVAL_MS) return
        if (!storageReconnectQueued.compareAndSet(false, true)) return
        lastStorageReconnectAt = now
        GlobalThreadPools.execute(Dispatchers.IO) {
            try {
                val connected = runCatching { CommandUtil.connectStorage(context) }
                    .onFailure { Log.printStackTrace(TAG, "重连模块存储服务失败", it) }
                    .getOrDefault(false)
                if (connected) {
                    primaryWriteFailureLogged.set(false)
                    Log.record(TAG, "模块存储服务已重连，恢复主用户状态写入")
                }
            } finally {
                storageReconnectQueued.set(false)
            }
        }
    }

    private fun buildSnapshot(
        reason: String,
        session: ActiveAccountSession?,
    ): Map<String, Any?> {
        val now = System.currentTimeMillis()
        val activeUserId = session?.userId
        val run = runState.get()
        val offline = ApplicationHookConstants.offline
        val offlineUntilMs = ApplicationHookConstants.offlineUntilMs
        val offlineRemainMs =
            when {
                !offline -> 0L
                offlineUntilMs <= 0L -> -1L
                else -> max(0L, offlineUntilMs - now)
            }

        return linkedMapOf(
            "schemaVersion" to SCHEMA_VERSION,
            "instanceId" to instanceId(),
            "deviceName" to deviceName(),
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "androidSdk" to Build.VERSION.SDK_INT,
            "appVersion" to BuildConfig.VERSION_NAME,
            "buildTag" to BuildConfig.BUILD_TAG,
            "process" to ApplicationHook.finalProcessName,
            "updatedAt" to now,
            "updatedAtText" to formatTime(now),
            "updatedBy" to "hook",
            "reason" to reason,
            "account" to
                linkedMapOf(
                    "id" to activeUserId?.let(::hashId),
                    "maskName" to session?.activeUserSnapshot?.maskName,
                    "sessionEpoch" to session?.sessionEpoch,
                    "legalAccepted" to session?.legalAccepted,
                    "workflowAllowed" to session?.workflowAllowed,
                    "switchedAtMs" to session?.switchedAtMs,
                ),
            "configuredAccounts" to configuredAccountSummaries(activeUserId),
            "mainTask" to
                linkedMapOf(
                    "running" to (ApplicationHook.mainTask?.isRunning == true),
                    "lastExecAtMs" to ApplicationHook.lastExecTime,
                    "nextExecutionAtMs" to ApplicationHook.nextExecutionTime,
                ),
            "offline" to
                linkedMapOf(
                    "enabled" to offline,
                    "reason" to ApplicationHookConstants.offlineReason,
                    "detail" to ApplicationHookConstants.offlineReasonDetail,
                    "untilMs" to offlineUntilMs,
                    "remainMs" to offlineRemainMs,
                    "enterCount" to ApplicationHookConstants.offlineEnterCount.get(),
                    "exitCount" to ApplicationHookConstants.offlineExitCount.get(),
                ),
            "runningTasks" to runningTaskNames(),
            "pausedTasks" to pausedTasks(),
            // [LOCAL FEATURE] v2：大项/小项全量状态 + 业务指标（供新版 dashboard 直接渲染）
            "lxself" to runCatching {
                io.github.aoguai.sesameag.core.state.StatusSnapshot.build(now, activeUserId)
            }.getOrElse { error ->
                Log.printStackTrace(TAG, "构建大项/小项快照失败", error)
                emptyMap<String, Any?>()
            },
            // [LOCAL FEATURE] 当日计划完成度、剩余项与日结报告
            "dailyPlan" to buildDailyPlan(activeUserId, session, now),
            // [LOCAL FEATURE] 风控屏蔽列表、record.log 尾部与业务指标（兼容旧面板）
            "riskSuspended" to suspendedItems(),
            "recordLogTail" to recordLogTail(),
            // [LOCAL FEATURE] 最近 10 轮任务执行统计（summary.log），供 dashboard 合并展示
            "runSummaryLines" to runSummaryLines(),
            "metrics" to buildMetrics(activeUserId),
            // [LOCAL FEATURE] 每个功能的累计执行次数（含失败）
            "taskStats" to TaskExecutionStats.snapshot(activeUserId),
            // [LOCAL FEATURE] 今日已完成的一次性任务（签到/打卡/礼包等）
            "dailyActions" to buildDailyActions(activeUserId),
            "lastRun" to buildLastRun(run),
            "schedules" to buildSchedules(),
        )
    }

    /**
     * [LOCAL FEATURE] 当日计划摘要：完成度、剩余项、下一次可执行时间与日结报告。
     *
     * 只读计划文件；缺失或跨天时生成一次，不在这里频繁写盘。
     */
    private fun buildDailyPlan(
        activeUserId: String?,
        session: ActiveAccountSession?,
        now: Long,
    ): Map<String, Any?> {
        if (activeUserId.isNullOrBlank()) return emptyMap()
        val today = io.github.aoguai.sesameag.core.state.ItemStateStore.dayKey(now)
        val existing = runCatching { DailyPlanStore.load(activeUserId) }.getOrNull()
        val plan = when {
            existing != null && existing.dayKey == today ->
                runCatching { DailyPlanStore.refresh(existing, now) }.getOrDefault(existing)
            else -> runCatching {
                DailyPlanStore.ensureForToday(activeUserId, session?.sessionEpoch ?: 0L, now)
            }.getOrNull()
        } ?: return emptyMap()

        val counts = plan.countsByKind()
        val remaining = plan.remainingItems().sortedWith(compareBy({ it.priority }, { it.key }))
        val mustRemaining = plan.mustDoneIncomplete()
        val completed = plan.items.values.count { it.state == PlanItemState.DONE }
        val blocked = plan.items.values.count { it.state == PlanItemState.BLOCKED }
        val failed = plan.items.values.count { it.state == PlanItemState.FAILED }

        val items = remaining.take(80).map { item ->
            linkedMapOf(
                "key" to item.key,
                "model" to item.model,
                "kind" to item.completionKind.name,
                "state" to item.state.name,
                "priority" to item.priority,
                "attemptCount" to item.attemptCount,
                "nextEligibleAtMs" to item.nextEligibleAtMs,
                "lastErrorCode" to item.lastErrorCode,
                "timeWindow" to item.timeWindow,
                "deadlineAtMs" to item.deadlineAtMs,
            )
        }

        // 日结独立落盘：跨天结算后计划会被重建，报告必须从 lxself-close.json 读。
        val closeHistory = runCatching { DailyCloseStore.load(activeUserId) }.getOrDefault(emptyList())
        val report = closeHistory.firstOrNull()?.let { close ->
            linkedMapOf(
                "generatedAtMs" to close.settledAtMs,
                "dayKey" to close.dayKey,
                "mustDoneTotal" to close.mustDoneTotal,
                "mustDoneDone" to close.mustDoneDone,
                "completed" to close.completed,
                "remaining" to close.remaining,
                "mustDoneRemaining" to close.mustDoneOpen.size,
                "blocked" to close.blocked,
                "failed" to close.failed,
                "items" to close.mustDoneOpen.take(40).map { item ->
                    linkedMapOf(
                        "key" to item.key,
                        "model" to item.model,
                        "state" to item.state,
                        "attemptCount" to item.attemptCount,
                        "lastErrorCode" to item.lastErrorCode,
                    )
                },
            )
        }

        return linkedMapOf(
            "schemaVersion" to plan.schemaVersion,
            "dayKey" to plan.dayKey,
            "sessionEpoch" to plan.sessionEpoch,
            "generatedAtMs" to plan.generatedAtMs,
            "fullRunAtMs" to plan.fullRunAtMs,
            "deadlineAtMs" to plan.deadlineAtMs,
            "counts" to
                linkedMapOf(
                    "mustDoneTotal" to (counts[CompletionKind.MUST_DONE] ?: 0),
                    "shouldDoTotal" to (counts[CompletionKind.SHOULD_DO] ?: 0),
                    "bestEffortTotal" to (counts[CompletionKind.BEST_EFFORT] ?: 0),
                    "windowedTotal" to (counts[CompletionKind.WINDOWED] ?: 0),
                ),
            "completed" to completed,
            "remaining" to remaining.size,
            "mustDoneRemaining" to mustRemaining.size,
            "blocked" to blocked,
            "failed" to failed,
            "items" to items,
            "report" to report,
            "history" to closeHistory.take(7).map { close ->
                linkedMapOf(
                    "dayKey" to close.dayKey,
                    "settledAtMs" to close.settledAtMs,
                    "mustDoneTotal" to close.mustDoneTotal,
                    "mustDoneDone" to close.mustDoneDone,
                    "completed" to close.completed,
                    "remaining" to close.remaining,
                )
            },
        )
    }

    /**
     * [LOCAL FEATURE] 今日已完成的一次性任务（签到、打卡、礼包、求签等）。
     *
     * 直接读当日标记，用 [DailyActionCatalog] 映射成可读名称；dashboard 据此展示
     * “今天还有哪些一次性动作没做完”，不需要再解析原始标记。
     */
    private fun buildDailyActions(activeUserId: String?): List<Map<String, Any?>> {
        if (activeUserId.isNullOrBlank()) return emptyList()
        val flags = runCatching {
            val file = Files.child(Files.child(Files.CONFIG_DIR, activeUserId), "status.json")
            if (!file.exists()) return@runCatching emptyMap<String, Map<String, Int>>()
            val node = ServerCommon.jsonMapper.readTree(Files.readText(file))
            readFlagMap(node.path("moduleFlags"))
        }.getOrDefault(emptyMap())
        return DailyActionCatalog.completed(flags).map { item ->
            linkedMapOf<String, Any?>(
                "module" to item.module,
                "action" to item.action,
                "detail" to item.detail.takeIf { it.isNotBlank() },
            )
        }
    }

    /** [LOCAL FEATURE] 汇总任务运行期指标、今日统计与当日次数标记。 */
    private fun buildMetrics(activeUserId: String?): Map<String, Any?> {
        val runtime = RuntimeMetrics.snapshot()
        val statistics = activeUserId?.let(::readStatisticsToday)
        val flags = activeUserId?.let(::readTodaySummary)?.get("flags") as? Map<*, *>

        fun flag(code: String): Int? =
            flags?.values
                ?.asSequence()
                ?.filterIsInstance<Map<*, *>>()
                ?.firstNotNullOfOrNull { it[code] as? Int }

        return linkedMapOf(
            "forest" to
                linkedMapOf(
                    "todayCollected" to statistics?.get("collected"),
                    "todayHelped" to statistics?.get("helped"),
                    "todayWatered" to statistics?.get("watered"),
                    "todayObtained" to runtime["forestTodayObtained"],
                    "todayRobbed" to runtime["forestTodayRobbed"],
                    "currentEnergy" to runtime["forestCurrentEnergy"],
                ),
            "orchard" to
                linkedMapOf(
                    "spreadToday" to flag(StatusFlags.FLAG_ANTORCHARD_SPREAD_MANURE_COUNT),
                    "spreadTodayYeb" to flag(StatusFlags.FLAG_ANTORCHARD_SPREAD_MANURE_COUNT_YEB),
                    "fertilizerBalance" to runtime["orchardFertilizerBalance"],
                    "fertilizerGainedToday" to runtime["fertilizerGainedToday"],
                ),
            "family" to
                linkedMapOf(
                    "todayIntimate" to runtime["familyTodayIntimate"],
                    "totalIntimate" to runtime["familyTotalIntimate"],
                ),
            "memberPoint" to runtime["memberPoint"],
            "merchantPoint" to runtime["merchantPoint"],
            "sesameGrain" to runtime["sesameGrain"],
            "goldenBean" to runtime["goldenBean"],
        )
    }

    private fun readStatisticsToday(userId: String): Map<String, Any?>? =
        runCatching {
            val file = Files.child(Files.child(Files.CONFIG_DIR, userId), "statistics.json")
            if (!file.exists()) return@runCatching null
            val node = ServerCommon.jsonMapper.readTree(Files.readText(file))
            linkedMapOf(
                "collected" to node.path("day").path("collected").asInt(0),
                "helped" to node.path("day").path("helped").asInt(0),
                "watered" to node.path("day").path("watered").asInt(0),
            )
        }.getOrNull()

    private fun suspendedItems(): List<Map<String, Any?>> =
        runCatching {
            // [LOCAL FEATURE] 屏蔽清单只有一个来源：`lxself-state.json`。
            // 旧 RiskItemSuspender 的 24 小时记录已移除，避免面板同时出现两套时长的条目。
            io.github.aoguai.sesameag.core.state.ItemStateStore.snapshot()
                .items.values
                .mapNotNull { record ->
                    val key = io.github.aoguai.sesameag.core.catalog.ItemKey.parse(record.key) ?: return@mapNotNull null
                    if (record.blockedUntilMs <= System.currentTimeMillis()) return@mapNotNull null
                    linkedMapOf<String, Any?>(
                        "model" to key.model,
                        "field" to key.field,
                        "label" to (io.github.aoguai.sesameag.core.catalog.ItemCatalog.item(key)?.name ?: key.toString()),
                        "untilMs" to record.blockedUntilMs,
                        "source" to record.blockedSource.take(MAX_ERROR_LENGTH),
                        "detail" to record.blockReason.take(MAX_ERROR_LENGTH),
                    )
                }
                .take(MAX_SUSPENDED_ITEMS)
        }.getOrDefault(emptyList())

    /** 通过模块存储服务读取 record.log 尾部，避免每分钟重复跨进程读取。 */
    private fun recordLogTail(): List<String> {
        val now = System.currentTimeMillis()
        if (now - recordLogTailAt.get() < RECORD_LOG_CACHE_MS) return recordLogTailCache
        val text = CommandUtil.readLogTail("record", RECORD_LOG_LINES) ?: return recordLogTailCache
        recordLogTailCache = text.lineSequence()
            .filter { it.isNotBlank() }
            // [LOCAL FEATURE] 单行截断：部分行带完整 RPC 响应，单行可达数 KB。
            .map { if (it.length > RECORD_LOG_LINE_MAX) it.take(RECORD_LOG_LINE_MAX) + "…" else it }
            .toList()
            .takeLast(RECORD_LOG_LINES)
        recordLogTailAt.set(now)
        return recordLogTailCache
    }

    /**
     * [LOCAL FEATURE] 最近若干轮任务执行的统计行，取自 summary.log。
     *
     * record.log 里每轮统计只占 4 行，其余全是业务日志，100 行尾部往往只够 1 轮；
     * summary.log 只有调度与执行统计，读 120 行即可稳定拿到 10 轮以上。
     * 这里只负责取原始行，合并成一行由 dashboard 完成。
     */
    private fun runSummaryLines(): List<String> {
        val now = System.currentTimeMillis()
        if (now - runSummaryAt.get() < RECORD_LOG_CACHE_MS) return runSummaryCache
        val text = CommandUtil.readLogTail("summary", RUN_SUMMARY_LINES) ?: return runSummaryCache
        val lines = text.lineSequence()
            .filter { it.isNotBlank() }
            .map { if (it.length > RECORD_LOG_LINE_MAX) it.take(RECORD_LOG_LINE_MAX) + "…" else it }
            .toList()
        // 从后往前找 RUN_SUMMARIES_KEEP 个「总耗时」起点，再按原顺序返回这一段。
        var start = lines.size
        var found = 0
        var i = lines.lastIndex
        while (i >= 0 && found < RUN_SUMMARIES_KEEP) {
            if (lines[i].contains("总耗时:")) {
                start = i
                found++
            }
            i--
        }
        runSummaryCache = if (found == 0) emptyList() else lines.subList(start, lines.size).toList()
        runSummaryAt.set(now)
        return runSummaryCache
    }

    private fun configuredAccountSummaries(activeUserId: String?): List<Map<String, Any?>> =
        runCatching { Files.listExistingUserConfigIds() }
            .getOrDefault(emptyList())
            .take(MAX_ACCOUNTS)
            .map { userId ->
                linkedMapOf(
                    "id" to hashId(userId),
                    "active" to (userId == activeUserId),
                    "today" to readTodaySummary(userId),
                )
            }

    private fun readTodaySummary(userId: String): Map<String, Any?>? =
        runCatching {
            val file = Files.child(Files.child(Files.CONFIG_DIR, userId), "status.json")
            if (!file.exists()) return@runCatching null
            val node = ServerCommon.jsonMapper.readTree(Files.readText(file))
            linkedMapOf(
                "saveTime" to node.path("saveTime").asLong(0L),
                "lastTaskTime" to node.path("lastTaskTime").asLong(0L),
                "nextExecutionTime" to node.path("nextExecutionTime").asLong(0L),
                "isTaskRunning" to node.path("isTaskRunning").asBoolean(false),
                "flags" to readFlagMap(node.path("moduleFlags")),
            )
        }.getOrNull()

    private fun readFlagMap(root: JsonNode): Map<String, Map<String, Int>> {
        val result = LinkedHashMap<String, Map<String, Int>>()
        var total = 0
        for ((module, moduleNode) in root.properties()) {
            if (total >= MAX_FLAGS) break
            val flags = LinkedHashMap<String, Int>()
            for ((name, value) in moduleNode.properties()) {
                if (total >= MAX_FLAGS) break
                if (value.isNumber) {
                    flags[name] = value.asInt()
                    total++
                }
            }
            if (flags.isNotEmpty()) result[module] = flags
        }
        return result
    }

    private fun runningTaskNames(): List<String> =
        runCatching {
            Model.modelArray
                .filterIsInstance<ModelTask>()
                .filter { it.isRunning }
                .mapNotNull { it.getName() }
        }.getOrDefault(emptyList())

    private fun pausedTasks(): List<Map<String, Any?>> =
        runCatching {
            ModelTask
                .activeTaskPauseMap()
                .entries
                .sortedBy { it.value }
                .map { linkedMapOf<String, Any?>("name" to it.key, "untilMs" to it.value) }
        }.getOrDefault(emptyList())

    /**
     * [LOCAL FEATURE] 本轮计数，供 `summary.log` 打印。
     *
     * dashboard 的「本轮执行进度」读的就是这份数据（`lastRun.counters`）。任务轮摘要过去由
     * TaskRunner 自己维护一套 AtomicInteger，两边的累加点不同（协程取消等路径只加了那边），
     * 同一轮会显示成两套数字。现在统一从这里取，面板两块必然一致。
     */
    fun currentRunCounters(): Map<String, Int> = runState.get().counters

    /**
     * 本轮开始时间（0 表示本次进程里还没跑过任何一轮）。
     *
     * 会话恢复校验要用它区分「重载后新跑的一轮」和「上一轮的旧计数」：
     * `currentRunCounters()` 在 `beginRun()` 之前返回的仍是上一轮的结果。
     */
    fun currentRunStartedAtMs(): Long = runState.get().startedAtMs

    private fun buildLastRun(run: RunState): Map<String, Any?> {
        return linkedMapOf(
            "startedAtMs" to run.startedAtMs,
            "finishedAtMs" to run.finishedAtMs,
            "running" to (run.startedAtMs > 0L && run.finishedAtMs == 0L),
            "counters" to run.counters,
            "tasks" to
                run.tasks.entries
                    .sortedBy { it.value.atMs }
                    .takeLast(MAX_LAST_RUN_TASKS)
                    .map { (name, task) ->
                        linkedMapOf(
                            "name" to name,
                            "outcome" to task.outcome,
                            "durationMs" to task.durationMs,
                            "atMs" to task.atMs,
                            "model" to task.modelCode.takeIf { it.isNotBlank() },
                        )
                    },
        )
    }

    private fun buildSchedules(): List<Map<String, Any?>> =
        runCatching {
            PersistentScheduleRegistry
                .listFresh()
                .sortedBy { it.triggerAtMs }
                .take(MAX_SCHEDULES)
                .map { schedule ->
                    linkedMapOf<String, Any?>(
                        "id" to schedule.id.take(8),
                        "name" to schedule.name,
                        "kind" to schedule.kind,
                        "state" to schedule.state,
                        "triggerAtMs" to schedule.triggerAtMs,
                        "attemptCount" to schedule.attemptCount,
                        "lastFireAtMs" to schedule.lastFireAtMs,
                        "lastError" to schedule.lastError?.take(MAX_ERROR_LENGTH),
                        "ownerUserId" to schedule.ownerUserId?.let(::hashId),
                    )
                }
        }.getOrDefault(emptyList())

    private fun instanceId(): String {
        cachedInstanceId?.let { return it }
        val existing =
            runCatching { DataStore.get(KEY_INSTANCE_ID, String::class.java) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        if (existing != null) {
            cachedInstanceId = existing
            return existing
        }

        val generated = UUID.randomUUID().toString().replace("-", "").take(12)
        val persisted =
            runCatching {
                DataStore.put(KEY_INSTANCE_ID, generated)
                true
            }.getOrDefault(false)
        if (persisted) cachedInstanceId = generated
        return generated
    }

    private fun exportFileName(activeUserId: String?): String {
        val raw = activeUserId?.takeIf { it.isNotBlank() } ?: instanceId()
        val safe =
            raw
                .replace(UNSAFE_FILE_NAME_CHARS, "-")
                .trim('-')
                .take(48)
                .ifBlank { instanceId() }
        // [LOCAL FEATURE] 升级为独立文件名，避免与上游版本互相覆盖；旧 `status-<账号>.json`
        // 仍会被 [removeStaleExports] 清理，不会在电脑端留下重复卡片。
        return "$EXPORT_FILE_PREFIX$safe.json"
    }

    /** 切换账号后删除该设备上一个账号的导出文件，避免电脑端出现重复卡片。 */
    private fun removeStaleExports(
        context: Context,
        keepName: String,
    ) {
        if (lastExportedName == keepName) return
        val cleaned =
            runCatching {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR/"
                val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
                val selection =
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
                resolver
                    .query(collection, projection, selection, arrayOf(relativePath, EXPORT_FILE_LIKE), null)
                    ?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val name = cursor.getString(1) ?: continue
                            if (name == keepName) continue
                            val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                            runCatching { resolver.delete(uri, null, null) }
                        }
                    }
                // [LOCAL FEATURE] 顺带清理老版本留下的 `status-<账号>.json`，避免重复卡片。
                resolver
                    .query(collection, projection, selection, arrayOf(relativePath, LEGACY_EXPORT_FILE_LIKE), null)
                    ?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                            runCatching { resolver.delete(uri, null, null) }
                        }
                    }
                true
            }.getOrDefault(false)
        if (cleaned) lastExportedName = keepName
    }

    /** 登录后清掉本实例之前未登录时按 instanceId 写出的旧文件名，避免电脑端留下空壳卡片。 */
    private fun removeOwnStaleInstanceExport(fileName: String) {
        if (staleInstanceExportRemoved) return
        val instanceFileName = "$EXPORT_FILE_PREFIX${instanceId()}.json"
        if (instanceFileName == fileName) return
        val deleted =
            runCatching {
                CommandUtil.deleteStatusExport("$PRIMARY_EXPORT_DIR/$instanceFileName")
            }.getOrDefault(false)
        if (deleted) staleInstanceExportRemoved = true
    }

    private fun deviceName(): String {
        cachedDeviceName?.let { return it }
        val custom =
            runCatching { DataStore.get(KEY_DEVICE_NAME, String::class.java) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.trim()
        val name =
            custom
                ?: listOf(Build.MANUFACTURER, Build.MODEL)
                    .filterNot { it.isNullOrBlank() }
                    .joinToString(" ")
                    .ifBlank { "android" }
        cachedDeviceName = name
        return name
    }

    private fun hashId(userId: String): String =
        runCatching { AccountSlotRegistry.shortHash(userId) }.getOrDefault(userId.takeLast(4))

    private fun formatTime(ms: Long): String? =
        if (ms <= 0L) {
            null
        } else {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
        }

    /** [LOCAL FEATURE] 直接写入主用户下载目录；Root 通道不可用时返回 false 由调用方回退。 */
    private fun writeToPrimaryUser(fileName: String, json: String): Boolean {
        val written = CommandUtil.writeStatusExport("$PRIMARY_EXPORT_DIR/$fileName", json)
        if (!written && primaryWriteFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "主用户状态写入不可用，回退到当前用户下载目录")
        }
        return written
    }

    /**
     * [LOCAL FEATURE] 主用户写入生效后，清理当前用户下的旧版状态文件。
     *
     * 旧文件只存在于目标应用所在用户，不参与 Syncthing 同步；清理后不再残留与主用户重复的状态。
     */
    private fun removeLegacyExports(context: Context) {
        if (!legacyExportCleaned.compareAndSet(false, true)) return
        runCatching {
            // [LOCAL FEATURE] 新名字优先写主用户后，当前用户名下的新老状态文件都清掉，避免重复。
            val resolver = context.contentResolver
            val selection =
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            listOf(EXPORT_FILE_LIKE, LEGACY_EXPORT_FILE_LIKE).forEach { like ->
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    selection,
                    arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR/", like),
                )
            }
        }
    }

    /**
     * [LOCAL FEATURE] 清理同名状态文件的 MediaStore 冲突副本（`status-<账号> (N).json`）。
     *
     * MediaStore 在目录里已有同名文件、但自身没有对应行时会自动改名插入；
     * 主用户写入恢复后这些副本不再更新，留着只会让电脑端看到重复的旧卡片。
     */
    private fun removeConflictCopies(
        context: Context,
        fileName: String,
        keepName: String? = null,
    ) {
        val base = fileName.removeSuffix(".json")
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR/"
        runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
            resolver
                .query(
                    collection,
                    projection,
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf(relativePath, "$base (%).json"),
                    null,
                )
                ?.use { cursor ->
                    while (cursor.moveToNext()) {
                        if (keepName != null && cursor.getString(1) == keepName) continue
                        val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                        runCatching { resolver.delete(uri, null, null) }
                    }
                }
        }.onFailure { Log.printStackTrace(TAG, "清理状态冲突副本失败", it) }
    }

    private fun writeToDownloads(
        context: Context,
        fileName: String,
        json: String,
    ): String {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR/"
        val existing = findExistingDocument(resolver, collection, fileName, relativePath)
        val created = existing == null
        val targetUri =
            existing
                ?: run {
                    val values =
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                    resolver.insert(collection, values) ?: throw IllegalStateException("无法创建状态文件")
                }

        if (!created) {
            resolver.update(
                targetUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) },
                null,
                null,
            )
        }

        try {
            val stream =
                resolver.openOutputStream(targetUri, "wt")
                    ?: throw IllegalStateException("无法写入状态文件")
            stream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        } catch (t: Throwable) {
            if (created) runCatching { resolver.delete(targetUri, null, null) }
            throw t
        } finally {
            runCatching {
                resolver.update(
                    targetUri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
        }
        return queryDisplayName(resolver, collection, targetUri) ?: fileName
    }

    private fun queryDisplayName(
        resolver: ContentResolver,
        collection: Uri,
        uri: Uri,
    ): String? =
        runCatching {
            val id = ContentUris.parseId(uri)
            resolver
                .query(
                    collection,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns._ID}=?",
                    arrayOf(id.toString()),
                    null,
                )
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()

    private fun findExistingDocument(
        resolver: ContentResolver,
        collection: Uri,
        fileName: String,
        relativePath: String,
    ): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        queryDocument(
            resolver,
            collection,
            projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(fileName, relativePath),
        )?.let { return it }

        // 部分 ROM 会改写 RELATIVE_PATH，退化为只按文件名匹配。
        queryDocument(
            resolver,
            collection,
            projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(fileName),
        )?.let { return it }

        // Root 直接写出的主文件不在 MediaStore 里时，复用旧回退产生的冲突副本，避免每轮新建一个。
        val base = fileName.removeSuffix(".json")
        val conflictLike = "$base (%).json"
        val newestFirst = "${MediaStore.MediaColumns._ID} DESC"
        return queryDocument(
            resolver,
            collection,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf(relativePath, conflictLike),
            newestFirst,
        ) ?: queryDocument(
            resolver,
            collection,
            projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf(conflictLike),
            newestFirst,
        )
    }

    private fun queryDocument(
        resolver: ContentResolver,
        collection: Uri,
        projection: Array<String>,
        selection: String,
        selectionArgs: Array<String>,
        sortOrder: String? = null,
    ): Uri? =
        runCatching {
            resolver.query(collection, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(collection, cursor.getLong(0))
                } else {
                    null
                }
            }
        }.getOrNull()
}
