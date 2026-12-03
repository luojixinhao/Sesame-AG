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
    private const val SCHEMA_VERSION = 1
    private const val WRITE_INTERVAL_MS = 15_000L
    private const val RUN_TICK_MS = 15_000L
    private const val HEARTBEAT_INTERVAL_MS = 5 * 60_000L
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
    private const val RECORD_LOG_CACHE_MS = 60_000L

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
    private var recordLogTailCache: List<String> = emptyList()

    private val recordLogTailAt = AtomicLong(0L)

    private data class TaskResult(
        val outcome: String,
        val durationMs: Long,
        val atMs: Long,
    )

    private data class RunState(
        val startedAtMs: Long = 0L,
        val finishedAtMs: Long = 0L,
        val tasks: Map<String, TaskResult> = emptyMap(),
    )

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
    ) {
        val name = taskId.substringBefore("-R").ifBlank { taskId }
        val now = System.currentTimeMillis()
        val userId = runCatching { AccountSessionCoordinator.currentSession()?.userId }.getOrNull()
        TaskExecutionStats.record(userId, name, outcome)
        runState.updateAndGet { current ->
            val tasks = LinkedHashMap(current.tasks)
            tasks[name] = TaskResult(outcome.name, durationMs, now)
            current.copy(tasks = tasks)
        }
        requestWrite("task_${outcome.name}", immediate = outcome != TaskExecutionOutcome.SUCCESS)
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

    private fun writeNow(reason: String) {
        synchronized(writeLock) {
            val context = ApplicationHook.appContext ?: return
            lastWriteAt.set(System.currentTimeMillis())
            try {
                val session = runCatching { AccountSessionCoordinator.currentSession() }.getOrNull()
                val activeUserId = session?.userId
                val json =
                    ServerCommon.jsonMapper
                        .writerWithDefaultPrettyPrinter()
                        .writeValueAsString(buildSnapshot(reason, session))
                val fileName = exportFileName(activeUserId)
                if (writeToPrimaryUser(fileName, json)) {
                    removeLegacyExports(context)
                } else {
                    writeToDownloads(context, fileName, json)
                    if (activeUserId != null) removeStaleExports(context, fileName)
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
            // [LOCAL FEATURE] 风控屏蔽列表、record.log 尾部与业务指标
            "riskSuspended" to suspendedItems(),
            "recordLogTail" to recordLogTail(),
            "metrics" to buildMetrics(activeUserId),
            // [LOCAL FEATURE] 每个功能的累计执行次数（含失败）
            "taskStats" to TaskExecutionStats.snapshot(activeUserId),
            "lastRun" to buildLastRun(run),
            "schedules" to buildSchedules(),
        )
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
            RiskItemSuspender.activeItems()
                .take(MAX_SUSPENDED_ITEMS)
                .map { item ->
                    linkedMapOf<String, Any?>(
                        "model" to item.modelCode,
                        "field" to item.fieldCode,
                        "label" to item.label,
                        "untilMs" to item.untilMs,
                        "source" to item.source.take(MAX_ERROR_LENGTH),
                        "detail" to item.detail.take(MAX_ERROR_LENGTH),
                    )
                }
        }.getOrDefault(emptyList())

    /** 通过模块存储服务读取 record.log 尾部，避免每分钟重复跨进程读取。 */
    private fun recordLogTail(): List<String> {
        val now = System.currentTimeMillis()
        if (now - recordLogTailAt.get() < RECORD_LOG_CACHE_MS) return recordLogTailCache
        val text = CommandUtil.readLogTail("record", RECORD_LOG_LINES) ?: return recordLogTailCache
        recordLogTailCache = text.lineSequence().filter { it.isNotBlank() }.toList().takeLast(RECORD_LOG_LINES)
        recordLogTailAt.set(now)
        return recordLogTailCache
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

    private fun buildLastRun(run: RunState): Map<String, Any?> {
        val counters = linkedMapOf("success" to 0, "failed" to 0, "skipped" to 0, "cancelled" to 0, "deferred" to 0)
        run.tasks.values.forEach { task ->
            when (task.outcome) {
                TaskExecutionOutcome.SUCCESS.name -> counters["success"] = counters.getValue("success") + 1
                TaskExecutionOutcome.FAILED.name -> counters["failed"] = counters.getValue("failed") + 1
                TaskExecutionOutcome.SKIPPED.name -> counters["skipped"] = counters.getValue("skipped") + 1
                TaskExecutionOutcome.CANCELLED.name -> counters["cancelled"] = counters.getValue("cancelled") + 1
                TaskExecutionOutcome.DEFERRED.name -> counters["deferred"] = counters.getValue("deferred") + 1
            }
        }
        return linkedMapOf(
            "startedAtMs" to run.startedAtMs,
            "finishedAtMs" to run.finishedAtMs,
            "running" to (run.startedAtMs > 0L && run.finishedAtMs == 0L),
            "counters" to counters,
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
        return "status-$safe.json"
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
                    .query(collection, projection, selection, arrayOf(relativePath, "status-%.json"), null)
                    ?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val name = cursor.getString(1) ?: continue
                            if (name == keepName) continue
                            val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                            runCatching { resolver.delete(uri, null, null) }
                        }
                    }
                true
            }.getOrDefault(false)
        if (cleaned) lastExportedName = keepName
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
            context.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR/", "status-%.json"),
            )
        }
    }

    private fun writeToDownloads(
        context: Context,
        fileName: String,
        json: String,
    ) {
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
    }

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
        return queryDocument(
            resolver,
            collection,
            projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(fileName),
        )
    }

    private fun queryDocument(
        resolver: ContentResolver,
        collection: Uri,
        projection: Array<String>,
        selection: String,
        selectionArgs: Array<String>,
    ): Uri? =
        runCatching {
            resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(collection, cursor.getLong(0))
                } else {
                    null
                }
            }
        }.getOrNull()
}
