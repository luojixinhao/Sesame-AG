package io.github.aoguai.sesameag.core.state

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.maps.UserMap
import java.io.File

/**
 * [LOCAL FEATURE] 一天结束后的结报。
 *
 * 结算发生在次日凌晨（见 [DailyPlanStore.deadlineAtMs]），而不是 23:00：
 * 23:50 仍然可能在跑任务，提前结算会把当晚的完成情况算成未完。
 *
 * 结报只保留最近 [MAX_REPORTS] 天，独立落盘 `config/<账号>/lxself-close.json`，
 * 不随当天计划重建而丢失。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DailyCloseReport(
    /** 被结算的自然日，格式 yyyy-MM-dd。 */
    val dayKey: String = "",
    val settledAtMs: Long = 0L,
    val mustDoneTotal: Int = 0,
    val mustDoneDone: Int = 0,
    val completed: Int = 0,
    val remaining: Int = 0,
    val blocked: Int = 0,
    val failed: Int = 0,
    /** 结算时仍未完成的 MUST_DONE，供第二天优先补跑。 */
    val mustDoneOpen: List<CloseOpenItem> = emptyList(),
) {
    val mustDoneComplete: Boolean get() = mustDoneOpen.isEmpty()
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class CloseOpenItem(
    val key: String = "",
    val model: String = "",
    val state: String = "",
    val attemptCount: Long = 0L,
    val lastErrorCode: String = "",
)

object DailyCloseStore {
    private const val TAG = "DailyClose"
    const val FILE_NAME = "lxself-close.json"
    const val MAX_REPORTS = 7

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Snapshot(
        val schemaVersion: Int = 1,
        val reports: MutableList<DailyCloseReport> = mutableListOf(),
    )

    private fun ownerKey(userId: String? = null): String =
        (userId ?: UserMap.currentUid)?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    private fun closeFile(owner: String): File =
        if (owner == "default") {
            Files.child(Files.CONFIG_DIR, FILE_NAME)
        } else {
            Files.child(Files.child(Files.CONFIG_DIR, owner), FILE_NAME)
        }

    @JvmStatic
    fun load(userId: String? = null): List<DailyCloseReport> = synchronized(this) {
        runCatching {
            val file = closeFile(ownerKey(userId))
            if (!file.exists() || file.length() <= 0L) return@synchronized emptyList()
            mapper.readValue(Files.readText(file), Snapshot::class.java).reports.toList()
        }.getOrElse { error ->
            Log.printStackTrace(TAG, "读取日结失败", error)
            emptyList()
        }
    }

    /** 结算一天：同一天只记录一次，重复调用返回已有结报。 */
    @JvmStatic
    fun record(
        report: DailyCloseReport,
        userId: String? = null,
    ): DailyCloseReport = synchronized(this) {
        val owner = ownerKey(userId)
        val existing = load(owner)
        existing.firstOrNull { it.dayKey == report.dayKey }?.let { return@synchronized it }
        val reports = existing.filter { it.dayKey != report.dayKey }
            .plus(report)
            .sortedByDescending { it.dayKey }
            .take(MAX_REPORTS)
        val json = mapper.writerWithDefaultPrettyPrinter()
            .writeValueAsString(Snapshot(reports = reports.toMutableList()))
        runCatching { Files.writeAtomically(json, closeFile(owner)) }
            .onFailure { Log.printStackTrace(TAG, "保存日结失败", it) }
        report
    }

    /** 从一份当天计划生成结报。 */
    @JvmStatic
    fun reportOf(
        plan: DailyPlan,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyCloseReport {
        val items = plan.items.values
        val mustDone = items.filter { it.completionKind == CompletionKind.MUST_DONE }
        // 口径与 DailyPlan.mustDoneIncomplete() 一致：DONE 与 SKIPPED 都算当天终态。
        val done = mustDone.count {
            it.state == PlanItemState.DONE || it.state == PlanItemState.SKIPPED
        }
        val open = mustDone
            .filter { it.state != PlanItemState.DONE && it.state != PlanItemState.SKIPPED }
            .sortedWith(compareBy({ it.priority }, { it.key }))
            .map {
                CloseOpenItem(
                    key = it.key,
                    model = it.model,
                    state = it.state.name,
                    attemptCount = it.attemptCount,
                    lastErrorCode = it.lastErrorCode,
                )
            }
        return DailyCloseReport(
            dayKey = plan.dayKey,
            settledAtMs = nowMs,
            mustDoneTotal = mustDone.size,
            mustDoneDone = done,
            completed = items.count { it.state == PlanItemState.DONE },
            remaining = plan.remainingItems().size,
            blocked = items.count { it.state == PlanItemState.BLOCKED },
            failed = items.count { it.state == PlanItemState.FAILED },
            mustDoneOpen = open,
        )
    }
}
