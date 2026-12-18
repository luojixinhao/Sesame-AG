package io.github.aoguai.sesameag.task.antSesameCredit

import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.guard.ItemContext
import io.github.aoguai.sesameag.data.Status.Companion.hasFlagToday
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.task.antFarm.AntFarm
import io.github.aoguai.sesameag.task.common.TaskFlowExecutionState
import io.github.aoguai.sesameag.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

internal data class AntSesameCreditWorkflowPlan(
    val claimSesame: Boolean,
    val claimProgress: Boolean,
    val allowed: Boolean,
    val alchemyExecutionState: TaskFlowExecutionState = TaskFlowExecutionState(),
    var alchemyTasksComplete: Boolean = false,
)

/**
 * [LOCAL FEATURE] 把一次业务动作标注到具体小项。
 *
 * 芝麻信用的多个子流程共用同一批 RPC，响应阶段只剩模块名 `AntSesameCredit`，
 * 无法从方法名/调用栈反查。归属必须由流程入口声明，风控才能只屏蔽命中的小项。
 */
private suspend fun <T> AntSesameCredit.inItem(
    fieldCode: String,
    block: suspend () -> T,
): T = ItemContext.withSuspend(ItemKey("AntSesameCredit", fieldCode), block)

internal suspend fun AntSesameCredit.prepareSesameWorkflows(
    scope: CoroutineScope,
    deferredTasks: MutableList<Deferred<Unit>>
): AntSesameCreditWorkflowPlan {
    val antFarm = Model.getModel(AntFarm::class.java)
    val claimPendingZhimaPigeonReward = antFarm?.hasPendingZhimaPigeonRewardReceipt() == true
    val needSesameWorkflow =
        sesameGrainExchange?.value == true ||
            sesameSplitActivity?.value == true ||
            sesameTask?.value == true ||
            sesameAchievements?.value == true ||
            collectSesame?.value == true ||
            sesameAlchemy?.value == true ||
            enableZhimaTree?.value == true ||
            claimPendingZhimaPigeonReward
    if (!needSesameWorkflow) {
        return AntSesameCreditWorkflowPlan(false, false, false)
    }

    if (!AntSesameCredit.checkSesameCanRun()) {
        return AntSesameCreditWorkflowPlan(false, false, false)
    }

    resetSesamePushModelTaskSnapshots()
    val alchemyExecutionState = TaskFlowExecutionState()

    var claimSesame = false
    var claimProgress = false
    var accountInterrupted = false
    var splitBrowseRemaining: Int? = null

    if (sesameGrainExchange?.value == true) {
        deferredTasks.add(scope.async(Dispatchers.IO) {
            inItem("sesameGrainExchange") { doSesameGrainExchange() }
        })
    }

    if (sesameTask?.value == true || collectSesame?.value == true) {
        if (hasFlagToday(StatusFlags.FLAG_SESAME_ZML_CHECKIN_DONE)) {
            Log.sesame("⏭️ 今天已处理过芝麻粒福利签到，跳过执行")
        } else {
            val checkInField = if (collectSesame?.value == true) "collectSesame" else "sesameTask"
            inItem(checkInField) { doSesameZmlCheckIn() }
        }

        if (sesameTask?.value == true) {
            if (hasFlagToday(StatusFlags.FLAG_SESAME_DO_ALL_AVAILABLE_TASK)) {
                Log.sesame("⏭️ 今天已完成过芝麻信用任务，跳过执行")
            } else {
                Log.sesame("🎮 开始执行芝麻信用任务")
                val summary = inItem("sesameTask") { doAllAvailableSesameTask() }
                accountInterrupted = summary.interrupted
                splitBrowseRemaining = summary.splitBrowseRemaining
            }
            if (accountInterrupted || ApplicationHookConstants.isOffline()) {
                Log.sesame("芝麻信用任务被离线或验证状态中断，保留后续重试机会")
            } else {
                claimProgress = true
                inItem("sesameTask") {
                    handleGrowthGuideTasks()
                    handleNewTaskCenterTasks()
                    handleSmallGoals()
                    handleCreditPassages()
                    markSesameTaskDoneIfReady()
                }
                Log.sesame("芝麻信用任务已执行，稍后统一领取涨分进度球")
            }
        }

        if (collectSesame?.value == true) {
            if (hasFlagToday(StatusFlags.FLAG_SESAME_COLLECT_DONE)) {
                Log.sesame("⏭️ 今天已处理过芝麻粒领取，跳过执行")
            } else {
                claimSesame = true
                claimProgress = true
            }
        }
    }

    if (sesameSplitActivity?.value == true && !accountInterrupted) {
        inItem("sesameSplitActivity") { handleSplitActivity(splitBrowseRemaining) }
    }

    if (sesameAchievements?.value == true && !accountInterrupted) {
        inItem("sesameAchievements") { handleCreditAchievements() }
    }

    val plan = AntSesameCreditWorkflowPlan(
        claimSesame = (claimSesame || sesameAlchemy?.value == true) &&
            !hasFlagToday(StatusFlags.FLAG_SESAME_COLLECT_DONE),
        claimProgress = claimProgress,
        allowed = true,
        alchemyExecutionState = alchemyExecutionState,
    )
    if (sesameAlchemy?.value == true) {
        deferredTasks.add(scope.async(Dispatchers.IO) {
            inItem("sesameAlchemy") {
                if (!hasFlagToday(StatusFlags.FLAG_SESAME_ALCHEMY_NEXT_DAY_AWARD)) {
                    doSesameAlchemyNextDayAward()
                } else {
                    Log.sesame("芝麻粒次日奖励今日已检查，跳过重复执行")
                }
                if (!ApplicationHookConstants.isOffline()) doSesameAlchemy(plan)
            }
        })
    }

    if (enableZhimaTree?.value == true) {
        deferredTasks.add(scope.async(Dispatchers.IO) {
            inItem("enableZhimaTree") { doZhimaTree() }
        })
    }

    return plan
}

internal suspend fun AntSesameCredit.finishSesameWorkflows(plan: AntSesameCreditWorkflowPlan) {
    if (plan.allowed) {
        if (ApplicationHookConstants.isOffline()) {
            Log.sesame("⏭️ 当前处于离线模式，保留芝麻大表鸽待收奖励")
        } else {
            val antFarm = Model.getModel(AntFarm::class.java)
            if (antFarm != null) {
                while (antFarm.hasPendingZhimaPigeonRewardReceipt() && !ApplicationHookConstants.isOffline()) {
                    if (!collectPendingZhimaPigeonReward(antFarm)) break
                    if (sesameAlchemy?.value != true) break
                    plan.alchemyTasksComplete = inItem("sesameAlchemy") {
                        processAlchemyTaskListsUntilStable(plan.alchemyExecutionState)
                    }
                }
            }
        }
    }

    if (plan.allowed && sesameAlchemy?.value == true && !ApplicationHookConstants.isOffline()) {
        inItem("sesameAlchemy") { finishSesameAlchemy(plan) }
    }

    // 消费、精力瓶任务及次日奖励均已处理后，再收取本轮新生成的反馈并判定领取完成。
    if (plan.claimSesame) {
        if (ApplicationHookConstants.isOffline()) {
            Log.sesame("⏭️ 当前处于离线模式，跳过统一领取芝麻粒")
        } else {
            inItem("collectSesame") {
                collectSesame(collectSesameWithOneClick?.value == true || sesameAlchemy?.value == true)
            }
        }
    }

    if (plan.claimProgress) {
        if (ApplicationHookConstants.isOffline()) {
            Log.sesame("⏭️ 当前处于离线模式，跳过统一领取涨分进度球")
        } else {
            Log.sesame("🎯 芝麻信用流程执行完成，开始统一领取涨分进度球")
            val progressField = if (sesameTask?.value == true) "sesameTask" else "collectSesame"
            inItem(progressField) { AntSesameCredit.queryAndCollect() }
        }
    }
}
