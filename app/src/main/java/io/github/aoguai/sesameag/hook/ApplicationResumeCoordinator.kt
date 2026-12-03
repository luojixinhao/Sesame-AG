package io.github.aoguai.sesameag.hook

import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.hook.keepalive.PersistentReconcileMode
import io.github.aoguai.sesameag.hook.keepalive.UnifiedScheduler
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.task.ModelTask
import io.github.aoguai.sesameag.util.CommandUtil
import io.github.aoguai.sesameag.util.DataStore
import io.github.aoguai.sesameag.util.GlobalThreadPools
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.Log.record
import io.github.aoguai.sesameag.util.Notify
import io.github.aoguai.sesameag.util.Notify.updateRunningStatus

internal object ApplicationResumeCoordinator {
    private const val TAG = ApplicationHook.TAG
    private const val AUTH_LIKE_AUTO_RECOVER_GUARD_MS: Long = 1500L
    private const val MODULE_FOREGROUND_RESUME_GUARD_MS: Long = 15_000L
    private const val TARGET_APP_FOREGROUND_KEY = "targetAppForeground"
    private const val RELOAD_VERIFY_DELAY_MS: Long = 15_000L

    @Volatile
    private var hostAppWentBackground = false

    @Volatile
    private var pendingModuleForegroundResume = false

    @Volatile
    private var hostAppForeground = false

    @Volatile
    private var foregroundSessionEpoch = 0L

    @Volatile
    private var lastReOpenAppLaunchAtMs: Long = 0L

    fun reset() {
        hostAppWentBackground = false
        pendingModuleForegroundResume = false
        hostAppForeground = false
        foregroundSessionEpoch = 0L
        persistHostAppForeground(false)
    }

    fun clearBackgroundFlag() {
        hostAppWentBackground = false
    }

    fun markHostAppBackgrounded() {
        hostAppWentBackground = true
        hostAppForeground = false
        persistHostAppForeground(false)
    }

    fun markHostAppForegrounded() {
        if (!hostAppForeground) {
            foregroundSessionEpoch++
        }
        // 当前前台状态与“从后台返回”事件分开更新，由入口消费返回事件。
        hostAppForeground = true
        persistHostAppForeground(true)
    }

    fun consumeHostAppBackgrounded(): Boolean {
        val wasBackgrounded = hostAppWentBackground
        hostAppWentBackground = false
        return wasBackgrounded
    }

    fun recordReOpenAppLaunch(now: Long = System.currentTimeMillis()) {
        lastReOpenAppLaunchAtMs = now
        pendingModuleForegroundResume = true
    }

    fun wasRecentlyReopenedByModule(now: Long): Boolean {
        val lastLaunchAt = lastReOpenAppLaunchAtMs
        return lastLaunchAt > 0L && (now - lastLaunchAt) in 0..AUTH_LIKE_AUTO_RECOVER_GUARD_MS
    }

    fun consumeModuleForegroundResume(now: Long): Boolean {
        val pendingResume = if (!pendingModuleForegroundResume) {
            false
        } else {
            val lastLaunchAt = lastReOpenAppLaunchAtMs
            val delta = now - lastLaunchAt
            val active = lastLaunchAt > 0L && delta in 0..MODULE_FOREGROUND_RESUME_GUARD_MS
            if (!active) {
                pendingModuleForegroundResume = false
            }
            active
        }

        val moduleInitiatedResume = pendingResume || wasRecentlyReopenedByModule(now)
        if (moduleInitiatedResume) {
            pendingModuleForegroundResume = false
        }
        return moduleInitiatedResume
    }

    fun isHostAppForeground(): Boolean {
        if (hostAppForeground) return true
        return runCatching { DataStore.get(TARGET_APP_FOREGROUND_KEY, Boolean::class.javaObjectType) == true }
            .getOrDefault(false)
    }

    fun tryRecoverOffline(resumeSource: String, reloadConfig: Boolean = false): Boolean {
        // 用户回到目标应用的时机同时探测通知权限补授权，自愈常驻通知
        Notify.ensureStarted()
        if (!ApplicationHook.reconcileHostSession(resumeSource)) return false
        if (!ApplicationHookConstants.isOffline()) return false

        val reason = ApplicationHookConstants.offlineReason
        val untilMs = ApplicationHookConstants.offlineUntilMs
        val now = System.currentTimeMillis()
        val cooldownExpired = untilMs > 0L && now >= untilMs

        val lastReopenAt = lastReOpenAppLaunchAtMs
        val autoResumeByReopen =
            reason == "auth_like" &&
                !cooldownExpired &&
                lastReopenAt > 0L &&
                (now - lastReopenAt) in 0..AUTH_LIKE_AUTO_RECOVER_GUARD_MS
        if (autoResumeByReopen) {
            record(TAG, "检测到 auth_like 离线，但 $resumeSource 由 reOpenApp 触发(${now - lastReopenAt}ms)，保持离线等待用户完成验证")
            return false
        }

        val shouldRecover = cooldownExpired || when (reason) {
            "auth_like",
            "system_busy",
            "login_timeout",
            "network_error_threshold",
            "rpc_error_threshold" -> true
            else -> false
        }
        if (!shouldRecover) return false

        val session = AccountSessionCoordinator.currentSession() ?: return false
        val recover = recover@{
            val loader = ApplicationHook.classLoader ?: return@recover
            if (!ApplicationHookConstants.isOffline() ||
                HookUtil.getUserId(loader) != session.userId ||
                !AccountSessionCoordinator.isCurrentSession(session.userId, session.sessionEpoch)
            ) return@recover
            if (reloadConfig) {
                record(TAG, "离线冷却到期（${reason ?: "unknown"}），在 $resumeSource 重载配置并恢复任务")
            } else {
                record(TAG, "检测到 ${reason ?: "unknown"} 离线状态，尝试在 $resumeSource 退出离线并恢复任务执行")
            }
            ApplicationHookConstants.setOffline(false)
            UnifiedScheduler.cancelNamedTask("重新登录")
            ApplicationHook.lastExecTime = 0

            val statusMsg = when {
                reloadConfig -> "✅ 风控冷却结束，正在重载配置并重启任务"
                reason == "auth_like" -> "✅ 验证已解除，恢复执行"
                reason == "system_busy" -> "✅ 已解除系统繁忙/验证态，恢复执行"
                reason == "login_timeout" -> "✅ 登录已恢复，继续执行"
                else -> "✅ 离线已解除，恢复执行"
            }
            updateRunningStatus(statusMsg)

            val triggerReason =
                if (reason == "auth_like") "auth_like_recovered"
                else "offline_recovered:${reason ?: "unknown"}"
            val dedupeKey =
                if (reason == "auth_like") "auth_like_recovered"
                else "offline_recovered"

            ApplicationHookConstants.clearPendingTriggers("offline_recover")

            ApplicationHook.appContext?.let { context ->
                UnifiedScheduler.reconcilePersistentSchedules(
                    context,
                    mode = PersistentReconcileMode.FIRE_ALARM_DUE
                )
            }

            if (reloadConfig) {
                // [LOCAL FEATURE] 冷却到期直接重载配置；重载后仍没有任务在跑时按配置重启目标应用。
                val started = ApplicationHook.restartWorkflow("risk_offline_reload")
                record(TAG, "风控恢复：已请求重载配置 started=$started")
                scheduleReloadVerification(started)
            } else {
                ApplicationHookCore.requestExecution(
                    ApplicationHookConstants.TriggerInfo(
                        type = ApplicationHookConstants.TriggerType.ON_RESUME,
                        priority = ApplicationHookConstants.TriggerPriority.HIGH,
                        reason = triggerReason,
                        dedupeKey = dedupeKey,
                        ownerUserId = AccountSessionCoordinator.currentUserId(),
                        sessionEpoch = AccountSessionCoordinator.currentSessionEpoch()
                    )
                )
            }
            // Login 入口已恢复时，后续 Launcher.onResume 不应再按人工返回补跑。
            clearBackgroundFlag()
        }
        if (ModelTask.stopAllTaskAndNotify(ApplicationHook.mainTask) {
                ApplicationHookConstants.submitEntry("offline_tasks_stopped", recover)
            }) {
            // 看门狗可能在后台线程触发重载，InitHandler 必须回到统一入口线程执行。
            if (reloadConfig) {
                ApplicationHookConstants.submitEntry("offline_reload_recover", recover)
            } else {
                recover()
            }
        } else {
            updateRunningStatus("等待旧任务退出后恢复")
        }
        return true
    }

    /** [LOCAL FEATURE] 重载配置后确认任务是否真的恢复；未恢复且开启“超时重启”时重启目标应用。 */
    private fun scheduleReloadVerification(restartReturned: Boolean) {
        UnifiedScheduler.scheduleLongDelay(RELOAD_VERIFY_DELAY_MS, "风控重载校验") {
            val running = ApplicationHook.mainTask?.isRunning == true
            if (running) {
                record(TAG, "风控恢复：重载后任务已恢复")
                return@scheduleLongDelay
            }
            record(TAG, "风控恢复：重载后任务仍未恢复 restart=$restartReturned")
            if (BaseModel.timeoutRestart.value != true) {
                record(TAG, "风控恢复：未开启“超时重启”，跳过重启目标应用")
                return@scheduleLongDelay
            }
            forceRestartTargetApp()
        }
    }

    private fun forceRestartTargetApp() {
        val context = ApplicationHook.appContext ?: return
        record(TAG, "风控恢复：重载未能拉起任务，强制结束并重启目标应用")
        updateRunningStatus("风控恢复：重启目标应用")
        GlobalThreadPools.execute {
            // 多行命令由 ShellManager 逐行顺序执行：Shizuku 执行器不走 shell，不能用 ; 或 sleep。
            val command =
                "am force-stop --user 0 ${General.PACKAGE_NAME}\n" +
                    "am start -n ${General.PACKAGE_NAME}/${General.CURRENT_USING_ACTIVITY}"
            val result = runCatching { CommandUtil.executeCommand(context, command) }
                .onFailure { Log.printStackTrace(TAG, "强制重启目标应用失败", it) }
                .getOrNull()
            record(TAG, "风控恢复：强制重启目标应用命令已提交 result=${result ?: "null"}")
        }
    }

    private fun persistHostAppForeground(foreground: Boolean) {
        runCatching { DataStore.put(TARGET_APP_FOREGROUND_KEY, foreground) }
    }
}
