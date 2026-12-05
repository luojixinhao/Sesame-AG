package io.github.aoguai.sesameag.hook.status

import io.github.aoguai.sesameag.hook.server.ServerCommon
import io.github.aoguai.sesameag.task.TaskExecutionOutcome
import io.github.aoguai.sesameag.util.Files
import java.io.File

/**
 * [LOCAL FEATURE] 按功能累计每次任务执行的结果，供状态导出与 dashboard 展示。
 *
 * - 计数跨运行、跨天保留，按账号分别存储；
 * - 每次任务结束后累加一次总次数与对应结果次数（含失败）；
 * - 持久化到独立配置文件，目标进程重启后不会清零，也不会触发 DataStore 的调度监听。
 */
object TaskExecutionStats {
    private const val FILE_NAME = "task-execution-stats.json"
    private const val DEFAULT_FILE_NAME = "task-execution-stats.default.json"
    private const val DEFAULT_OWNER = "default"

    data class Counters(
        var total: Long = 0L,
        var success: Long = 0L,
        var failed: Long = 0L,
        var skipped: Long = 0L,
        var cancelled: Long = 0L,
        var deferred: Long = 0L,
        var lastAtMs: Long = 0L,
    )

    data class Snapshot(
        var tasks: MutableMap<String, Counters> = LinkedHashMap(),
        // [LOCAL FEATURE] 当日计数：dayKey 为本地日期 yyyy-MM-dd，跨天后清空 today 重新累计。
        var dayKey: String = "",
        var today: MutableMap<String, Counters> = LinkedHashMap(),
    )

    private val cache = HashMap<String, Snapshot>()

    private fun ownerKey(userId: String?): String =
        userId?.takeIf { it.isNotBlank() } ?: DEFAULT_OWNER

    private fun statsFile(owner: String): File? =
        if (owner == DEFAULT_OWNER) {
            Files.child(Files.CONFIG_DIR, DEFAULT_FILE_NAME)
        } else {
            Files.getTargetFileofUser(owner, FILE_NAME)
        }

    @Synchronized
    private fun load(owner: String): Snapshot {
        cache[owner]?.let { return it }
        val loaded =
            runCatching {
                val file = statsFile(owner) ?: return@runCatching Snapshot()
                if (!file.exists() || file.length() <= 0L) {
                    Snapshot()
                } else {
                    ServerCommon.jsonMapper.readValue(Files.readText(file), Snapshot::class.java)
                }
            }.getOrElse { Snapshot() }
        cache[owner] = loaded
        return loaded
    }

    @Synchronized
    fun record(
        userId: String?,
        taskName: String,
        outcome: TaskExecutionOutcome,
    ) {
        if (taskName.isBlank()) return
        val owner = ownerKey(userId)
        val snapshot = load(owner)
        val now = System.currentTimeMillis()
        bump(snapshot.tasks.getOrPut(taskName) { Counters() }, outcome, now)
        // [LOCAL FEATURE] 跨天先清空当日计数，再累加本次结果。
        val dayKey = dayKey(now)
        if (snapshot.dayKey != dayKey) {
            snapshot.dayKey = dayKey
            snapshot.today.clear()
        }
        bump(snapshot.today.getOrPut(taskName) { Counters() }, outcome, now)
        persist(owner, snapshot)
    }

    private fun bump(
        counters: Counters,
        outcome: TaskExecutionOutcome,
        now: Long,
    ) {
        counters.total += 1L
        when (outcome) {
            TaskExecutionOutcome.SUCCESS -> counters.success += 1L
            TaskExecutionOutcome.FAILED -> counters.failed += 1L
            TaskExecutionOutcome.SKIPPED -> counters.skipped += 1L
            TaskExecutionOutcome.CANCELLED -> counters.cancelled += 1L
            TaskExecutionOutcome.DEFERRED -> counters.deferred += 1L
        }
        counters.lastAtMs = now
    }

    private fun dayKey(nowMs: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(nowMs))

    @Synchronized
    fun snapshot(userId: String?): List<Map<String, Any?>> {
        val snapshot = load(ownerKey(userId))
        // [LOCAL FEATURE] 跨过午夜但当天还没执行过任务时，当日计数按 0 处理。
        val today = if (snapshot.dayKey == dayKey(System.currentTimeMillis())) snapshot.today else emptyMap()
        return snapshot.tasks.entries
            .sortedWith(compareByDescending<Map.Entry<String, Counters>> { it.value.total }.thenBy { it.key })
            .map { (name, counters) ->
                linkedMapOf<String, Any?>(
                    "name" to name,
                    "total" to counters.total,
                    "success" to counters.success,
                    "failed" to counters.failed,
                    "skipped" to counters.skipped,
                    "cancelled" to counters.cancelled,
                    "deferred" to counters.deferred,
                    "lastAtMs" to counters.lastAtMs,
                    "today" to countersMap(today[name]),
                )
            }
    }

    private fun countersMap(counters: Counters?): Map<String, Any?> =
        linkedMapOf(
            "total" to (counters?.total ?: 0L),
            "success" to (counters?.success ?: 0L),
            "failed" to (counters?.failed ?: 0L),
            "skipped" to (counters?.skipped ?: 0L),
            "cancelled" to (counters?.cancelled ?: 0L),
            "deferred" to (counters?.deferred ?: 0L),
            "lastAtMs" to (counters?.lastAtMs ?: 0L),
        )

    private fun persist(
        owner: String,
        snapshot: Snapshot,
    ) {
        runCatching {
            val file = statsFile(owner) ?: return@runCatching
            Files.writeAtomically(ServerCommon.jsonMapper.writeValueAsString(snapshot), file)
        }
    }
}
