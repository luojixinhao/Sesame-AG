package io.github.aoguai.sesameag.task

import android.annotation.SuppressLint
import android.os.SystemClock
import io.github.aoguai.sesameag.core.config.RiskModeRuntime
import io.github.aoguai.sesameag.core.state.CompletionKind
import io.github.aoguai.sesameag.core.state.DailyPlan
import io.github.aoguai.sesameag.core.state.DailyPlanPolicy
import io.github.aoguai.sesameag.core.state.DailyPlanStore
import io.github.aoguai.sesameag.core.state.PlanItemState
import io.github.aoguai.sesameag.core.state.RunMode
import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.hook.AccountSessionCheck
import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.hook.CustomRpcScheduler
import io.github.aoguai.sesameag.hook.status.StatusExport
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.model.CustomSettings
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.task.antDodo.AntDodo
import io.github.aoguai.sesameag.task.antFarm.AntFarm
import io.github.aoguai.sesameag.task.antForest.AntForest
import io.github.aoguai.sesameag.task.antForestPatrol.AntForestPatrol
import io.github.aoguai.sesameag.task.antMember.AntMember
import io.github.aoguai.sesameag.task.antOcean.AntOcean
import io.github.aoguai.sesameag.task.antOrchard.AntOrchard
import io.github.aoguai.sesameag.task.antSesameCredit.AntSesameCredit
import io.github.aoguai.sesameag.task.goldenBean.GoldenBeanTreasure
import io.github.aoguai.sesameag.task.antSports.AntSports
import io.github.aoguai.sesameag.task.customTasks.ManualTask
import io.github.aoguai.sesameag.task.youthPrivilege.YouthPrivilege
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.Notify.updateRunningTaskOrder
import io.github.aoguai.sesameag.util.TimeUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 统一任务调度：管理模块执行顺序、并发、超时、取消和执行结果。
 * 具体业务进展由模块及统一任务执行流程确认；持久续接须显式注册到持久任务调度。
 */
class CoroutineTaskRunner(allModels: List<Model>) {

    companion object {
        private const val TAG = "CoroutineTaskRunner"
        private const val DEFAULT_TASK_TIMEOUT = 10 * 60 * 1000L // 10分钟
        private const val TASK_STOP_TIMEOUT_MS = 5_000L

        private const val DEFAULT_MAX_CONCURRENCY = 1

        /** 增量模式下单大项的总时长预算；FULL 模式不设总预算，只受空闲超时约束。 */
        private const val INCREMENTAL_BUDGET_MS = 15 * 60 * 1000L

        /** [LOCAL FEATURE] 未在 ItemPolicies 登记的大项统一放到最后一波，保证不被漏跑。 */
        private const val FALLBACK_WAVE = 9

        /**
         * [LOCAL FEATURE] 该波次及之后的大项固定留在最后，不参与循环继续的旋转。
         *
         * 合种/古树/保护地（wave 4）共用森林能量，必须在森林收完能量之后再跑；
         * 手动任务与 AI 答题（wave 5）依赖用户交互。把它们提前会直接改变业务结果。
         */
        private const val PINNED_TAIL_WAVE = 4
    }

    private val taskList: List<ModelTask> = allModels.filterIsInstance<ModelTask>()

    @Volatile
    private var currentRunMode: RunMode = RunMode.FULL

    // 统计数据
    private val allTasksSucceeded = AtomicBoolean(true)
    private val timedTaskCount = AtomicInteger(0)
    private val executionTimeMs = AtomicLong(0L)
    private val schedulingWaitMs = AtomicLong(0L)
    private var runSessionOwnerUserId: String? = null
    private var runSessionEpoch: Long = 0L
    private var maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY
    private lateinit var taskConcurrencyLimiter: Semaphore

    /**
     * 启动任务执行流程
     * 注意：现在这是一个 suspend 函数，需要在一个协程作用域内调用
     */
    suspend fun run(
        isFirst: Boolean = true,
        rounds: Int = BaseModel.taskExecutionRounds.value ?: 1
    ) = coroutineScope { // 使用 coroutineScope 创建子作用域
        val startTime = SystemClock.elapsedRealtime()
        // 本轮是否真正开跑。没开跑就不写统计行，否则 summary.log 会多出一条
        // 复制上一轮数字的“幽灵轮次”，面板的任务轮摘要会跟着出现重复条目。
        var runStarted = false
        var finishedNormally = false
        val activeSession = AccountSessionCoordinator.currentSession()
        runSessionOwnerUserId = activeSession?.userId
        runSessionEpoch = activeSession?.sessionEpoch ?: 0L

        val startSessionCheck = runSessionCheck()
        if (startSessionCheck !is AccountSessionCheck.Current) {
            logSessionInvalid("runner_start", startSessionCheck)
            return@coroutineScope
        }
        // [LOCAL FEATURE] 会话档位切换（进程重建/重登）后，旧会话的 PENDING/FAILED 工作作废。
        runCatching {
            io.github.aoguai.sesameag.core.state.ItemStateStore.discardStaleEpoch(
                runSessionEpoch,
                runSessionOwnerUserId,
            )
        }.onFailure { Log.printStackTrace(TAG, "清理旧会话状态失败", it) }

        try {
            // 手动任务优先，但合法跳过仍须经过 finally 安排下一轮。
            if (ManualTask.isManualRunning) {
                Log.record(TAG, "⏸ 检测到“手动庄园任务流”正在运行中，跳过本轮自动执行并保留下轮调度")
                return@coroutineScope
            }
            if (isFirst) {
                ApplicationHook.updateDay()
                resetCounters()
            }

            // [LOCAL FEATURE] 并发上限由 riskMode 决定：配置里的 taskMaxConcurrency
            // 只能在该上限内进一步收紧，不能突破风险模式。保守/均衡强制串行，激进最多 2。
            val riskMode = RiskModeRuntime.current()
            val riskProfile = RiskModeRuntime.profile()
            maxConcurrency =
                (BaseModel.taskMaxConcurrency.value ?: DEFAULT_MAX_CONCURRENCY)
                    .coerceIn(1, riskProfile.maxConcurrency)
            taskConcurrencyLimiter = Semaphore(maxConcurrency)
            Log.record(
                TAG,
                "🚀 开始执行任务流程 (风险模式: ${riskMode.displayName}, 并发数: $maxConcurrency, " +
                    "瞬时重试: ${riskProfile.transientRetries})",
            )
            runStarted = true
            StatusExport.beginRun()

            CustomSettings.loadForTaskRunner()
            val loadedPlan = runCatching {
                DailyPlanStore.ensureForToday(runSessionOwnerUserId, runSessionEpoch)
            }.onFailure { Log.printStackTrace(TAG, "生成每日计划失败", it) }.getOrNull()
            val runMode = loadedPlan?.let {
                DailyPlanPolicy.decide(it, System.currentTimeMillis(), TaskCommon.IS_ENERGY_TIME)
            } ?: RunMode.FULL
            val dailyPlan = if (loadedPlan != null && runMode == RunMode.FULL) {
                runCatching { DailyPlanStore.markFullRun(loadedPlan, runSessionOwnerUserId) }
                    .getOrDefault(loadedPlan)
            } else {
                loadedPlan
            }
            Log.record(
                TAG,
                "🗓 今日计划: ${dailyPlan?.items?.size ?: 0} 项，" +
                    "MUST_DONE 待补 ${dailyPlan?.mustDoneIncomplete()?.size ?: 0} 项，模式=$runMode",
            )
            val status = CustomSettings.getOnceDailyStatus(enableLog = true)

            // 自定义 RPC（配置文件 + 定时执行）：每个调度周期执行一次（对每条最多执行 1 次）
            if (ApplicationHookConstants.isOffline()) {
                Log.record(TAG, "⏸ 检测到离线模式，跳过自定义 RPC 与后续任务流程")
            } else {
                CustomRpcScheduler.runIfEnabled()
            }

            // 执行多轮任务
            for (roundIndex in 0 until rounds) {
                val roundSessionCheck = runSessionCheck()
                if (roundSessionCheck !is AccountSessionCheck.Current) {
                    allTasksSucceeded.set(false)
                    logSessionInvalid("before_round_${roundIndex + 1}", roundSessionCheck)
                    break
                }
                if (ApplicationHookConstants.isOffline()) {
                    Log.record(TAG, "⏸ 检测到离线模式，停止后续轮次")
                    break
                }
                val round = roundIndex + 1
                executeRound(round, rounds, status, dailyPlan, runMode)
            }

            // [LOCAL FEATURE] 计划收尾：把本轮结果同步回 DailyPlan，供下一轮/重启后续跑。
            runCatching {
                io.github.aoguai.sesameag.core.state.DailyPlanStore.ensureForToday(
                    runSessionOwnerUserId,
                    runSessionEpoch,
                )
            }.onFailure { Log.printStackTrace(TAG, "刷新每日计划失败", it) }

            // [LOCAL FEATURE] 日结：CLOSE 模式结算“上一天”并立即刷新面板。
            // 结算发生在次日日界之后，避免 23:50 仍在执行的任务被提前判为未完成。
            if (runMode == RunMode.CLOSE) {
                runCatching {
                    val settled = DailyPlanStore.load(runSessionOwnerUserId)
                    if (settled != null) {
                        val report = DailyPlanStore.settle(settled, runSessionOwnerUserId)
                        Log.record(
                            TAG,
                            "🧾 日结 ${report.dayKey}: MUST_DONE ${report.mustDoneDone}/${report.mustDoneTotal}，" +
                                "完成 ${report.completed}，剩余 ${report.remaining}",
                        )
                    }
                }.onFailure { Log.printStackTrace(TAG, "结算上一天失败", it) }
                runCatching { StatusExport.requestWrite("daily_close", immediate = true) }
                    .onFailure { Log.printStackTrace(TAG, "刷新日结状态失败", it) }
            }

            // [LOCAL FEATURE] 循环继续游标收尾：屏蔽失效后回到默认波次顺序。
            runCatching { settleRotationCursor() }
                .onFailure { Log.printStackTrace(TAG, "循环游标收尾失败", it) }

            // [LOCAL FEATURE] 会话可用的正向证据：本轮有任务真正跑成，且结束时没有处于离线。
            //
            // 旧条件用的是 allTasksSucceeded（每个大项都必须 SUCCESS）。真机上当天必然有
            // 风控/额度耗尽导致的失败项，这个条件几乎永远不成立，于是退避档位一路上调到
            // 1 小时以上、再也降不下来（真机 12-08 小米 8：进离线 3 次，当天成功数 396 → 171）。
            // “跑成了任务且没进离线”已经足以证明会话可用，据此清零档位。
            if ((StatusExport.currentRunCounters()["success"] ?: 0) > 0 && !ApplicationHookConstants.isOffline()) {
                runCatching { ApplicationHookConstants.noteReloginStableRun() }
            }

            val finalCheck = runSessionCheck()
            if (finalCheck !is AccountSessionCheck.Current) {
                logSessionInvalid("after_rounds", finalCheck)
            } else if (CustomSettings.onlyOnceDaily.value == true) {
                // 确保时间状态是最新的
                TaskCommon.update()
                if (ApplicationHookConstants.isOffline()) {
                    Log.record(TAG, "⏸ 检测到离线模式，不设置 ${StatusFlags.FLAG_ONCE_DAILY_FINISHED} 标记")
                } else if (TaskCommon.IS_MODULE_SLEEP_TIME) {
                    Log.record(TAG, "💤 当前处于模块休眠时间，不设置 ${StatusFlags.FLAG_ONCE_DAILY_FINISHED} 标记")
                } else {
                    val planForClose = runCatching {
                        DailyPlanStore.ensureForToday(runSessionOwnerUserId, runSessionEpoch)
                    }.getOrNull()
                    val canFinish = if (planForClose == null) {
                        allTasksSucceeded.get()
                    } else {
                        planForClose.mustDoneIncomplete().isEmpty()
                    }
                    if (!canFinish) {
                        Log.record(
                            TAG,
                            "仍有 MUST_DONE / 失败 / 待续接任务，不设置 ${StatusFlags.FLAG_ONCE_DAILY_FINISHED} 标记",
                        )
                    } else {
                        Status.setFlagToday(StatusFlags.FLAG_ONCE_DAILY_FINISHED)
                    }
                }
            }
            finishedNormally = finalCheck is AccountSessionCheck.Current && !ApplicationHookConstants.isOffline()
        } catch (e: CancellationException) {
            allTasksSucceeded.set(false)
            Log.record(TAG, "🚫 任务流程被取消")
            throw e
        } catch (e: Exception) {
            allTasksSucceeded.set(false)
            Log.printStackTrace(TAG, "任务流程异常", e)
        } finally {
            val finalSessionCheck = runSessionCheck()
            if (finalSessionCheck is AccountSessionCheck.Current) {
                scheduleNext(finishedNormally)
            } else {
                Log.record(
                    TAG,
                    "⏭ ${runSessionCheckDescription(finalSessionCheck)}，跳过下次调度 owner=$runSessionOwnerUserId session=$runSessionEpoch",
                )
            }
            if (runStarted) {
                printExecutionSummary(startTime, SystemClock.elapsedRealtime())
                StatusExport.endRun()
            }
        }
    }

    /**
     * 执行一轮任务 (并发模式)
     */
    private suspend fun executeRound(
        round: Int,
        totalRounds: Int,
        status: CustomSettings.OnceDailyStatus,
        plan: DailyPlan?,
        mode: RunMode,
    ) = coroutineScope {
        currentRunMode = mode
        val roundStartTime = SystemClock.elapsedRealtime()
        val roundSessionCheck = runSessionCheck()
        if (roundSessionCheck !is AccountSessionCheck.Current) {
            logSessionInvalid("round_$round", roundSessionCheck)
            return@coroutineScope
        }
        if (ApplicationHookConstants.isOffline()) {
            Log.record(TAG, "⏸ [第 $round/$totalRounds 轮] 检测到离线模式，跳过本轮")
            return@coroutineScope
        }

        TaskCommon.update()
        val energyOnlyMode = TaskCommon.IS_ENERGY_TIME

        // [LOCAL FEATURE] 到期解除 + 状态判定（只读 lxself-state.json，不动配置）。
        runCatching { io.github.aoguai.sesameag.core.guard.RiskGovernor.purgeExpired() }

        // 1. 筛选任务
        val tasksToRun = taskList.filter { task ->
            task.isEnable() &&
                !CustomSettings.isOnceDailyBlackListed(task.getName(), status) &&
                (!energyOnlyMode || task is AntForest) &&
                !isBlockedByRisk(task) &&
                planAllowsTask(task, plan, mode)
        }

        val excludedCount = taskList.count { it.isEnable() } - tasksToRun.size
        if (excludedCount > 0) StatusExport.recordCount(TaskExecutionOutcome.SKIPPED, excludedCount)

        if (energyOnlyMode) {
            Log.record(TAG, "⏸ 当前为只收能量时间【${BaseModel.energyTime.value}】，本轮仅保留蚂蚁森林任务")
        }
        if (tasksToRun.isEmpty()) {
            Log.record(TAG, "✅ [第 $round/$totalRounds 轮] 模式=$mode 今日没有待执行任务")
            return@coroutineScope
        }

        val taskBatches = buildExecutionBatches(tasksToRun).map { batch ->
            batch.sortedWith(compareBy({ planUrgency(it, plan) }, { it.getName().orEmpty() }))
        }
        updateRunningTaskOrder(taskBatches.flatten().map { it.getName() })
        Log.record(TAG, "🔄 [第 $round/$totalRounds 轮] 开始，共 ${tasksToRun.size} 个任务，分 ${taskBatches.size} 个批次")

        // 保留依赖批次屏障；只有明确独立的普通任务可以跨批补位。
        val pendingTasks = taskBatches.flatten().toMutableSet()
        val runningTasks = mutableMapOf<ModelTask, Job>()
        var batchIndex = 0
        while (batchIndex < taskBatches.size) {
            runningTasks.entries.removeAll { it.value.isCompleted }
            while (batchIndex < taskBatches.size &&
                taskBatches[batchIndex].none { it in pendingTasks || it in runningTasks }
            ) {
                batchIndex++
            }
            if (batchIndex == taskBatches.size) break
            if (ApplicationHookConstants.isOffline()) {
                Log.record(TAG, "⏸ [第 $round/$totalRounds 轮] 检测到离线模式，停止后续批次")
                break
            }

            // 当前批次优先，按剩余容量补入后续独立任务，避免等待者占用调度名额。
            for (readyBatchIndex in batchIndex until taskBatches.size) {
                val availableSlots = maxConcurrency - runningTasks.size
                if (availableSlots <= 0) break
                val readyTasks = taskBatches[readyBatchIndex].filter { task ->
                    task in pendingTasks && (readyBatchIndex == batchIndex ||
                        task.javaClass in BaseModel.taskOrderModelClasses)
                }.take(availableSlots)
                if (readyTasks.isEmpty()) continue

                pendingTasks.removeAll(readyTasks)
                val jobs = scheduleTaskBatch(
                    round, totalRounds, readyBatchIndex + 1, taskBatches.size, readyTasks, roundStartTime,
                )
                readyTasks.zip(jobs).forEach { (task, job) -> runningTasks[task] = job }
            }

            // 任一任务结束就重新计算就绪任务，让依赖链恢复及空闲槽位补位都能及时发生。
            if (runningTasks.isNotEmpty()) {
                select<Unit> {
                    runningTasks.values.forEach { job -> job.onJoin {} }
                }
            }
        }
        runningTasks.values.joinAll()

        val roundTime = SystemClock.elapsedRealtime() - roundStartTime
        Log.record(TAG, "✅ [第 $round/$totalRounds 轮] 结束，耗时: ${roundTime}ms")
    }

    /**
     * [LOCAL FEATURE] 一轮跑完后收尾循环游标。
     *
     * 只有当游标大项已经不再处于风控屏蔽时才清空：屏蔽还在的话保留游标，
     * 下一轮继续从它之后起跑，避免反复撞同一个被拒模块。
     */
    private fun settleRotationCursor() {
        val cursor = runCatching {
            io.github.aoguai.sesameag.core.state.ItemStateStore.rotationStartModel()
        }.getOrDefault("")
        if (cursor.isBlank()) return
        // 大项级屏蔽也算「仍在屏蔽中」，不能只看小项记录。
        val stillHeld = runCatching {
            val modelKey = io.github.aoguai.sesameag.core.catalog.ItemKey.model(cursor)
            io.github.aoguai.sesameag.core.guard.RiskGovernor.holdingReason(modelKey) != null ||
                io.github.aoguai.sesameag.core.state.ItemStateStore.holdingItems(cursor).isNotEmpty()
        }.getOrDefault(false)
        if (stillHeld) {
            Log.record(TAG, "↻ 循环继续保留：「$cursor」仍在风控屏蔽中，下一轮从其后开始")
            return
        }
        runCatching { io.github.aoguai.sesameag.core.state.ItemStateStore.clearRotationStartModel() }
        Log.record(TAG, "↻ 循环继续结束：「$cursor」屏蔽已失效，恢复默认波次顺序")
    }

    private fun CoroutineScope.scheduleTaskBatch(
        round: Int,
        totalRounds: Int,
        batchIndex: Int,
        totalBatches: Int,
        tasks: List<ModelTask>,
        roundStartTime: Long,
    ): List<Job> {
        if (tasks.isEmpty()) {
            return emptyList()
        }
        val batchSessionCheck = runSessionCheck()
        if (batchSessionCheck !is AccountSessionCheck.Current) {
            allTasksSucceeded.set(false)
            logSessionInvalid("batch_${round}_$batchIndex", batchSessionCheck)
            StatusExport.recordCount(TaskExecutionOutcome.SKIPPED, tasks.size)
            return emptyList()
        }
        if (ApplicationHookConstants.isOffline()) {
            StatusExport.recordCount(TaskExecutionOutcome.SKIPPED, tasks.size)
            Log.record(TAG, "⏸ [第 $round/$totalRounds 轮][批次 $batchIndex/$totalBatches] 检测到离线模式，跳过批次")
            return emptyList()
        }

        // [LOCAL FEATURE] 批次明细降到 debug：正常运行时每轮都会打印，
        // 开启任务轮次刷新后会把 record.log 迅速刷满（真机日志爆量的主要来源之一）。
        Log.debug(
            TAG,
            "🧩 [第 $round/$totalRounds 轮][批次 $batchIndex/$totalBatches] ${tasks.joinToString("、") { it.getName().orEmpty() }}"
        )

        return tasks.map { task ->
            async {
                val taskSessionCheck = runSessionCheck()
                if (taskSessionCheck !is AccountSessionCheck.Current) {
                    allTasksSucceeded.set(false)
                    Log.record(TAG, "⏸ 任务 ${task.getName()} 因${runSessionCheckDescription(taskSessionCheck)}而中止")
                    StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
                    return@async
                }
                if (ManualTask.isManualRunning) {
                    allTasksSucceeded.set(false)
                    StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
                    Log.record(TAG, "⏸ 任务 ${task.getName()} 因手动模式启动而中止")
                    return@async
                }
                executeSingleTask(task, round, roundStartTime)
            }
        }
    }

    /**
     * [LOCAL FEATURE] 大项是否处于风控屏蔽/暂停窗口。
     *
     * 只读 `lxself-state.json`：命中时不执行该大项，但**不修改任何配置**。
     */
    private fun isBlockedByRisk(task: ModelTask): Boolean {
        return runCatching {
            val modelCode = task.javaClass.simpleName
            val key = io.github.aoguai.sesameag.core.catalog.ItemKey.model(modelCode)
            val reason = io.github.aoguai.sesameag.core.guard.RiskGovernor.holdingReason(key)
            if (reason != null) {
                Log.record(TAG, "⛔ 跳过 ${task.getName()}：$reason")
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /** 仍需尝试的计划项状态。 */
    private val pendingPlanStates = setOf(
        PlanItemState.PENDING,
        PlanItemState.DEFERRED,
        PlanItemState.FAILED,
    )

    private fun planItemsFor(
        task: ModelTask,
        plan: DailyPlan?,
    ): List<io.github.aoguai.sesameag.core.state.PlanItem> {
        if (plan == null) return emptyList()
        val model = task.javaClass.simpleName
        return plan.items.values.filter { it.model == model }
    }

    private fun planAllowsTask(
        task: ModelTask,
        plan: DailyPlan?,
        mode: RunMode,
    ): Boolean {
        if (plan == null) return true
        val items = planItemsFor(task, plan)
        if (items.isEmpty()) return mode == RunMode.FULL
        return when (mode) {
            RunMode.FULL -> true
            RunMode.CLOSE -> items.any {
                it.completionKind == CompletionKind.MUST_DONE &&
                    it.state != PlanItemState.DONE &&
                    it.state != PlanItemState.SKIPPED
            }
            RunMode.RETRY,
            RunMode.CATCH_UP,
            -> task is AntForest || items.any { it.state in pendingPlanStates }
            RunMode.WINDOW -> task is AntForest ||
                items.any { it.completionKind == CompletionKind.WINDOWED && it.state in pendingPlanStates }
        }
    }

    /** 同波次内的优先级：MUST_DONE > WINDOWED > SHOULD_DO > BEST_EFFORT。 */
    private fun planUrgency(
        task: ModelTask,
        plan: DailyPlan?,
    ): Int {
        if (plan == null) return 9
        val pending = planItemsFor(task, plan).filter { it.state in pendingPlanStates }
        return when {
            pending.any { it.completionKind == CompletionKind.MUST_DONE } -> 0
            pending.any { it.completionKind == CompletionKind.WINDOWED } -> 1
            pending.any { it.completionKind == CompletionKind.SHOULD_DO } -> 2
            pending.any { it.completionKind == CompletionKind.BEST_EFFORT } -> 3
            else -> 4
        }
    }

    /**
     * [LOCAL FEATURE] 循环继续：把上轮命中风控的大项排到本轮队尾，从它之后的大项起跑。
     *
     * 规则：
     * - 只在可自由排序的波次内旋转（wave < [PINNED_TAIL_WAVE]）；
     * - 合种/古树/保护地（wave 4）与手动任务（wave 5）固定留在最后：
     *   它们共用森林能量，提到前面会在森林收能量之前把能量花掉；
     * - 命中的大项可能已整体屏蔽而不在待跑列表里，此时按波次比较继续向后旋转；
     * - 屏蔽窗口结束后游标由 [settleRotationCursor] 清空，回到默认顺序。
     */
    private fun rotateFromCursor(batches: List<List<ModelTask>>): List<List<ModelTask>> {
        if (batches.size < 2) return batches
        val cursor = runCatching {
            io.github.aoguai.sesameag.core.state.ItemStateStore.rotationStartModel()
        }.getOrDefault("")
        if (cursor.isBlank()) return batches

        val stillHeld = runCatching {
            val modelKey = io.github.aoguai.sesameag.core.catalog.ItemKey.model(cursor)
            io.github.aoguai.sesameag.core.guard.RiskGovernor.holdingReason(modelKey) != null ||
                io.github.aoguai.sesameag.core.state.ItemStateStore.holdingItems(cursor).isNotEmpty()
        }.getOrDefault(false)
        if (!stillHeld) {
            runCatching { io.github.aoguai.sesameag.core.state.ItemStateStore.clearRotationStartModel() }
            return batches
        }

        fun waveOf(task: ModelTask): Int =
            io.github.aoguai.sesameag.core.catalog.ItemPolicies
                .major(task.javaClass.simpleName)?.wave ?: FALLBACK_WAVE

        val flat = batches.flatten()
        val movable = flat.filter { waveOf(it) < PINNED_TAIL_WAVE }
        val pinned = flat.filter { waveOf(it) >= PINNED_TAIL_WAVE }
        if (movable.isEmpty()) return batches

        val cursorWave = io.github.aoguai.sesameag.core.catalog.ItemPolicies
            .major(cursor)?.wave ?: FALLBACK_WAVE
        val cursorIndex = movable.indexOfFirst { it.javaClass.simpleName == cursor }
        val rotated = if (cursorIndex >= 0) {
            movable.drop(cursorIndex + 1) + movable.take(cursorIndex + 1)
        } else {
            // 命中的大项已整体屏蔽、不在待跑列表里：按波次把「之后的大项」提到前面。
            movable.filter { waveOf(it) > cursorWave } + movable.filter { waveOf(it) <= cursorWave }
        }
        if (rotated == movable) return batches

        val startName = rotated.firstOrNull()?.getName() ?: return batches
        Log.record(TAG, "🔄 循环继续：「$cursor」上轮命中风控，本轮从「$startName」开始")

        // 相邻同波次归批，保持原有并发语义。
        val grouped = mutableListOf<MutableList<ModelTask>>()
        var previousWave: Int? = null
        (rotated + pinned).forEach { task ->
            val wave = waveOf(task)
            if (wave != previousWave) {
                grouped.add(mutableListOf())
                previousWave = wave
            }
            grouped.last().add(task)
        }
        return grouped
    }

    private fun buildExecutionBatches(tasks: List<ModelTask>): List<List<ModelTask>> {
        if (tasks.isEmpty()) {
            return emptyList()
        }

        // [LOCAL FEATURE] 批次改由大项目录驱动（ItemPolicies.majors 的 wave）。
        //
        // 旧实现是 12 段 if/else 硬编码，与目录里的波次一一对应，但任何新增模块都要改两处。
        // 现在统一读目录：wave 小的先跑；未登记的模块归入最后一波（兜底，不丢任务）。
        val byWave = tasks.groupBy { task ->
            io.github.aoguai.sesameag.core.catalog.ItemPolicies
                .major(task.javaClass.simpleName)?.wave ?: FALLBACK_WAVE
        }.toSortedMap()

        val batches = rotateFromCursor(byWave.values.map { it.toList() })
        if (batches.isEmpty()) {
            return emptyList()
        }

        // [LOCAL FEATURE] 执行顺序完全交由 DailyPlan 决定：波次 + 计划优先级 + 依赖。
        // 不再支持手动排序/同批随机，避免与计划的 MUST_DONE 优先相冲突。
        return batches
    }

    /**
     * 执行单个任务
     */
    private suspend fun executeSingleTask(task: ModelTask, round: Int, roundStartTime: Long) {
        val taskName = task.getName() ?: "未知任务"
        val taskId = "$taskName-R$round"
        var startedAt: Long? = null

        val taskSessionCheck = runSessionCheck()
        if (taskSessionCheck !is AccountSessionCheck.Current) {
            allTasksSucceeded.set(false)
            StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
            Log.record(TAG, "⏸ ${runSessionCheckDescription(taskSessionCheck)}，跳过: $taskName")
            return
        }

        if (ApplicationHookConstants.isOffline()) {
            StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
            Log.record(TAG, "⏸ 检测到离线模式，跳过: $taskName")
            return
        }

        TaskCommon.update()
        if (TaskCommon.IS_ENERGY_TIME && task !is AntForest) {
            allTasksSucceeded.set(false)
            StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
            Log.record(TAG, "⏸ 当前为只收能量时间【${BaseModel.energyTime.value}】，跳过: $taskName")
            return
        }

        val timeout = (BaseModel.taskTimeout.value ?: DEFAULT_TASK_TIMEOUT).toLong()
        val limiter = taskConcurrencyLimiter
        var releaseOnReturn = false
        var executionJob: Deferred<TaskExecutionOutcome>? = null
        // 结果只允许上报一次：recordTaskOutcome 本身出错时 catch 会再进来，
        // 不加标记会把同一个任务算成两次，摘要的计数就会再次与面板进度卡不一致。
        var outcomeRecorded = false
        try {
            limiter.acquire()
            releaseOnReturn = true

            val acquiredSlotSessionCheck = runSessionCheck()
            if (acquiredSlotSessionCheck !is AccountSessionCheck.Current) {
                allTasksSucceeded.set(false)
                StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
                Log.record(TAG, "⏸ 任务 ${task.getName()} 在等待并发槽位后因${runSessionCheckDescription(acquiredSlotSessionCheck)}而中止")
                return
            }
            if (ManualTask.isManualRunning) {
                allTasksSucceeded.set(false)
                StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
                Log.record(TAG, "⏸ 任务 ${task.getName()} 在等待并发槽位后因手动模式启动而中止")
                return
            }
            if (ApplicationHookConstants.isOffline()) {
                StatusExport.recordCount(TaskExecutionOutcome.SKIPPED)
                Log.record(TAG, "⏸ 任务 ${task.getName()} 在等待并发槽位后因离线模式启动而中止")
                return
            }

            startedAt = SystemClock.elapsedRealtime()
            Log.record(TAG, "▶️ 启动: $taskId (轮内调度等待: ${startedAt - roundStartTime}ms)")

            val job = task.startTask(force = false, rounds = 1)
            executionJob = job
            // 启动后的槽位只随实际 Job 完成而释放；只有取消等待超时后才兜底回收，防止整轮永久卡死。
            val slotReleased = AtomicBoolean(false)
            val releaseSlot = { if (slotReleased.compareAndSet(false, true)) limiter.release() }
            job.invokeOnCompletion { releaseSlot() }
            releaseOnReturn = false
            val totalBudgetMs = if (currentRunMode == RunMode.FULL) 0L else INCREMENTAL_BUDGET_MS
            val outcome = try {
                awaitTaskOutcome(task, job, taskId, timeout, totalBudgetMs)
            } finally {
                if (!job.isCompleted) {
                    withContext(NonCancellable) {
                        job.cancel()
                        if (!task.stopTaskAndWait(TASK_STOP_TIMEOUT_MS) || !job.isCompleted) {
                            // 取消信号未能让任务退出时只记录并回收槽位，不再抛异常打断整轮统计。
                            allTasksSucceeded.set(false)
                            Log.error(
                                TAG,
                                "⚠️ 任务取消后 ${TASK_STOP_TIMEOUT_MS}ms 内未退出，回收并发槽位并继续本轮: $taskId",
                            )
                            releaseSlot()
                        }
                    }
                }
            }
            outcomeRecorded = true
            recordTaskOutcome(taskId, task.javaClass.simpleName, roundStartTime, startedAt, outcome)
        } catch (e: CancellationException) {
            allTasksSucceeded.set(false)
            if (!outcomeRecorded) {
                outcomeRecorded = true
                recordTaskOutcome(
                    taskId, task.javaClass.simpleName, roundStartTime, startedAt, TaskExecutionOutcome.CANCELLED, e.message,
                )
            }
            Log.record(TAG, "⏸ 任务取消: $taskId (${e.message})")
            throw e
        } catch (e: Exception) {
            allTasksSucceeded.set(false)
            if (!outcomeRecorded) {
                outcomeRecorded = true
                recordTaskOutcome(
                    taskId, task.javaClass.simpleName, roundStartTime, startedAt, TaskExecutionOutcome.FAILED, e.message,
                )
            }
            Log.error(TAG, "❌ 失败: $taskId (${e.message})")
            if (executionJob != null) throw e
        } finally {
            if (releaseOnReturn) limiter.release()
        }
    }

    private suspend fun awaitTaskOutcome(
        task: ModelTask,
        job: Deferred<TaskExecutionOutcome>,
        taskId: String,
        timeoutMs: Long,
        totalBudgetMs: Long = 0L,
    ): TaskExecutionOutcome {
        val startedAtElapsedMs = SystemClock.elapsedRealtime()
        while (!job.isCompleted) {
            currentCoroutineContext().ensureActive()
            val sessionCheck = runSessionCheck()
            val offline = ApplicationHookConstants.isOffline()
            val cancelled = job.isCancelled
            val activityUntil = task.executionActivityUntilElapsedMs(job)
                ?: startedAtElapsedMs
            val nowElapsedMs = SystemClock.elapsedRealtime()
            val idleMs = (nowElapsedMs - activityUntil).coerceAtLeast(0L)
            val totalElapsedMs = (nowElapsedMs - startedAtElapsedMs).coerceAtLeast(0L)
            val budgetExceeded = totalBudgetMs > 0L && totalElapsedMs >= totalBudgetMs
            val interrupted = sessionCheck !is AccountSessionCheck.Current || offline || cancelled
            if (interrupted || idleMs >= timeoutMs || budgetExceeded) {
                if (job.isCompleted) break
                if (budgetExceeded && !interrupted && idleMs < timeoutMs) {
                    Log.record(TAG, "⏳ 任务 $taskId 达到增量预算 ${totalBudgetMs}ms，转待续接")
                    return TaskExecutionOutcome.DEFERRED
                }
                val reason = when {
                    sessionCheck !is AccountSessionCheck.Current -> runSessionCheckDescription(sessionCheck)
                    offline -> "离线模式"
                    cancelled -> "任务已取消"
                    else -> "连续 ${idleMs}ms 无执行活动，超过 ${timeoutMs}ms"
                }
                val stage = task.executionStartupStage(job) ?: "未取得启动阶段"
                Log.record(TAG, "⏸ 中断任务: $taskId，原因: $reason，最后阶段：$stage")
                return if (interrupted) TaskExecutionOutcome.CANCELLED else TaskExecutionOutcome.FAILED
            }
            // 只限制连续无活动的窗口；RPC 返回、任务流结束及显式等待会更新预算。
            withTimeoutOrNull(minOf(timeoutMs - idleMs, 1_000L)) {
                job.join()
            }
        }
        return try {
            // 等待前置任务的真实完成结果后再衔接依赖任务；没有人为固定睡眠时长。
            job.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            TaskExecutionOutcome.CANCELLED
        } catch (e: Exception) {
            Log.printStackTrace(TAG, "任务执行异常: $taskId", e)
            TaskExecutionOutcome.FAILED
        }
    }

    private fun recordTaskOutcome(
        taskId: String,
        modelCode: String,
        roundStartTime: Long,
        startedAt: Long?,
        result: TaskExecutionOutcome,
        message: String? = null,
    ) {
        val endTime = SystemClock.elapsedRealtime()
        val outcome = if (result != TaskExecutionOutcome.FAILED && result != TaskExecutionOutcome.CANCELLED &&
            (runSessionCheck() !is AccountSessionCheck.Current || ApplicationHookConstants.isOffline())
        ) TaskExecutionOutcome.CANCELLED else result
        if (outcome != TaskExecutionOutcome.SUCCESS) allTasksSucceeded.set(false)
        val timing = if (startedAt == null) {
            "未启动，调度等待: ${endTime - roundStartTime}ms"
        } else {
            val elapsed = endTime - startedAt
            if (result != TaskExecutionOutcome.SKIPPED) {
                timedTaskCount.incrementAndGet()
                executionTimeMs.addAndGet(elapsed)
                schedulingWaitMs.addAndGet(startedAt - roundStartTime)
            }
            "耗时: ${elapsed}ms"
        }
        val durationMs = startedAt?.let { endTime - it } ?: 0L
        val reason = message?.let { "，原因: $it" }.orEmpty()
        when (outcome) {
            TaskExecutionOutcome.SUCCESS -> {
                Log.record(TAG, "✅ 完成: $taskId ($timing)")
            }
            TaskExecutionOutcome.FAILED -> {
                Log.error(TAG, "❌ 执行失败: $taskId ($timing)$reason，详见任务错误记录")
            }
            TaskExecutionOutcome.SKIPPED -> {
                Log.record(TAG, "⏭ 未执行: $taskId ($timing)")
            }
            TaskExecutionOutcome.CANCELLED -> {
                Log.record(TAG, "⏸ 中断: $taskId ($timing)$reason")
            }
            TaskExecutionOutcome.DEFERRED -> {
                Log.record(TAG, "⏳ 待续接: $taskId ($timing)")
            }
        }
        StatusExport.recordOutcome(taskId, outcome, durationMs, modelCode)
    }

    private fun scheduleNext(finishedNormally: Boolean) {
        try {
            ApplicationHook.scheduleNextExecutionInternal(System.currentTimeMillis(), afterNormalRun = finishedNormally)
            if (ApplicationHook.nextExecutionTime > 0L) {
                Log.record(TAG, "📅 下次主轮询计划: ${TimeUtil.getCommonDate(ApplicationHook.nextExecutionTime)}")
            }
        } catch (e: Exception) {
            Log.printStackTrace(TAG, "调度失败", e)
        }
    }

    private fun resetCounters() {
        allTasksSucceeded.set(true)
        timedTaskCount.set(0)
        executionTimeMs.set(0L)
        schedulingWaitMs.set(0L)
    }

    private fun runSessionCheck(): AccountSessionCheck =
        AccountSessionCoordinator.checkCurrentSession(runSessionOwnerUserId, runSessionEpoch)

    private fun runSessionCheckDescription(check: AccountSessionCheck): String =
        when (check) {
            AccountSessionCheck.NoCurrentSession -> "当前会话不存在"
            is AccountSessionCheck.AccountMismatch -> {
                "账号已切换(expected=${check.requestedUserId.ifBlank { "UNKNOWN" }} current=${check.currentUserId})"
            }
            is AccountSessionCheck.EpochMismatch -> {
                "会话轮次已切换(expected=${check.requestedEpoch} current=${check.currentEpoch})"
            }
            AccountSessionCheck.RuntimeIdentityUntrusted -> "运行时身份不可信"
            is AccountSessionCheck.AccountSlotInactive -> "执行账号槽位已撤销(user=${check.userId})"
            AccountSessionCheck.AccountSlotRegistryUnavailable -> "执行授权注册表不可用"
            is AccountSessionCheck.Current -> "会话状态已恢复(user=${check.session.userId} epoch=${check.session.sessionEpoch})"
        }

    private fun logSessionInvalid(
        stage: String,
        check: AccountSessionCheck,
    ) {
        Log.record(
            TAG,
            "⏹ ${runSessionCheckDescription(check)}，停止任务: stage=$stage owner=$runSessionOwnerUserId session=$runSessionEpoch current=${AccountSessionCoordinator.currentSession()}",
        )
    }

    @SuppressLint("DefaultLocale")
    private fun printExecutionSummary(startTime: Long, endTime: Long) {
        val totalTime = endTime - startTime
        val count = timedTaskCount.get()

        // [LOCAL FEATURE] 统计行直接取 StatusExport 的本轮计数，与面板「本轮执行进度」同源。
        // 这里曾维护一套独立的 AtomicInteger：取消、批量跳过等路径的累加点不同，
        // 同一轮会出现「进度卡片 成功 6/失败 5」而「任务轮摘要 中断 1」对不上的情况。
        val counters = StatusExport.currentRunCounters()

        Log.summary(TAG, "=== 执行统计 (并发模式) ===")
        Log.summary(TAG, "总耗时: ${totalTime}ms")
        Log.summary(
            TAG,
            "成功: ${counters["success"] ?: 0} | 失败: ${counters["failed"] ?: 0} | 跳过: ${counters["skipped"] ?: 0} | " +
                "中断: ${counters["cancelled"] ?: 0} | 待续接: ${counters["deferred"] ?: 0}"
        )
        if (count > 0) {
            val elapsed = executionTimeMs.get()
            Log.summary(TAG, "计时模块: $count | 执行累计: ${elapsed}ms | 平均耗时: %.0fms".format(elapsed.toDouble() / count))
            Log.summary(TAG, "轮内调度等待累计: ${schedulingWaitMs.get()}ms（从轮次开始到模块启动，各模块可重叠）")
        }

        val nextTime = ApplicationHook.nextExecutionTime
        if (nextTime > 0) {
            Log.summary(TAG, "下次: ${TimeUtil.getCommonDate(nextTime)}")
        }
        Log.summary(TAG, "============================")
    }
}

