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
        val counters = snapshot.tasks.getOrPut(taskName) { Counters() }
        counters.total += 1L
        when (outcome) {
            TaskExecutionOutcome.SUCCESS -> counters.success += 1L
            TaskExecutionOutcome.FAILED -> counters.failed += 1L
            TaskExecutionOutcome.SKIPPED -> counters.skipped += 1L
            TaskExecutionOutcome.CANCELLED -> counters.cancelled += 1L
            TaskExecutionOutcome.DEFERRED -> counters.deferred += 1L
        }
        counters.lastAtMs = System.currentTimeMillis()
        persist(owner, snapshot)
    }

    @Synchronized
    fun snapshot(userId: String?): List<Map<String, Any?>> {
        val snapshot = load(ownerKey(userId))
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
                )
            }
    }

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
