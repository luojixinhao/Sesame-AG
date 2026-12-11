package io.github.aoguai.sesameag.hook

import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.hook.keepalive.PersistentReconcileMode
import io.github.aoguai.sesameag.hook.keepalive.UnifiedScheduler
import io.github.aoguai.sesameag.hook.status.StatusExport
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

    /**
     * 重载校验最多复核几次。
     *
     * 重载本身不会立刻执行一轮（要等下一次调度），15 秒校验很可能落在“本轮还没开始”上，
     * 所以允许多看几个周期；超过上限后按实际结果判定，避免无限等待。
     */
    private const val RELOAD_VERIFY_MAX_ATTEMPTS: Int = 4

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

    /**
     * [LOCAL FEATURE] 进入离线时的目标应用前后台快照。
     *
     * 重载会调用 [reset] 清空前台标志，等真要杀进程重启时已经无从判断，
     * 所以在会话掉线那一刻先记下来，重启时按它决定是否回到前台。
     */
    @Volatile
    private var foregroundSnapshotAtEnter: Boolean? = null

    @Volatile
    private var foregroundSnapshotAtMs: Long = 0L

    /** 记录当前前后台位置，供稍后的进程重启还原。 */
    fun rememberTargetAppForeground(now: Long = System.currentTimeMillis()) {
        val foreground = runCatching { isHostAppForeground() }.getOrDefault(false)
        foregroundSnapshotAtEnter = foreground
        foregroundSnapshotAtMs = now
        record(TAG, "记录目标应用前后台快照 foreground=$foreground")
    }

    /**
     * 取用前后台快照。
     *
     * @param maxAgeMs 超过该时限的快照视为过期，避免用很久以前的位置决定是否抢前台
     */
    fun consumeTargetAppForegroundSnapshot(maxAgeMs: Long = 30L * 60_000L): Boolean? {
        val snapshot = foregroundSnapshotAtEnter ?: return null
        foregroundSnapshotAtEnter = null
        val age = System.currentTimeMillis() - foregroundSnapshotAtMs
        return if (age in 0..maxAgeMs) snapshot else null
    }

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
            // [LOCAL FEATURE] “重新登录”必须等满 5 分钟冷却：会话已失效，
            // 用户回到前台也不代表会话恢复，提前重载只会再撞一次风控。
            ApplicationHookConstants.OFFLINE_REASON_RELOGIN -> false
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
            // 重新开始校验链：上一轮排队中的复核属于更早的离线周期，不能在这里继续追加重启。
            repeat(RELOAD_VERIFY_MAX_ATTEMPTS + 1) { attempt ->
                UnifiedScheduler.cancelNamedTask("风控重载校验#$attempt")
            }
            ApplicationHook.lastExecTime = 0

            val statusMsg = when {
                reloadConfig -> "✅ 风控冷却结束，正在重载配置并重启任务"
                reason == "auth_like" -> "✅ 验证已解除，恢复执行"
                reason == "system_busy" -> "✅ 已解除系统繁忙/验证态，恢复执行"
                reason == ApplicationHookConstants.OFFLINE_REASON_RELOGIN -> "✅ 重新登录冷却结束，恢复执行"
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
                if (!started) {
                    // [LOCAL FEATURE] 重载会保留“空闲”状态：没有排队触发、没有持久调度时
                    // `initHandler` 不会主动跑一轮，而恢复校验只认“重载后这一轮有没有结果”，
                    // 于是每 15 秒复核都只能看到“本轮尚未开始”，60 秒后必然判失败并升级冷却。
                    // 真机 12-10：两台设备整天停在“冷却 30 分钟 → 重载 → 空等 60 秒 → 再冷却”。
                    // 这里补一条高优先级触发，让校验有东西可验证，而不是继续等 50 分钟后的轮询。
                    val queued = ApplicationHookCore.requestExecution(
                        ApplicationHookConstants.TriggerInfo(
                            type = ApplicationHookConstants.TriggerType.ON_RESUME,
                            priority = ApplicationHookConstants.TriggerPriority.HIGH,
                            reason = triggerReason,
                            dedupeKey = "offline_recovery_probe",
                            ownerUserId = AccountSessionCoordinator.currentUserId(),
                            sessionEpoch = AccountSessionCoordinator.currentSessionEpoch()
                        )
                    )
                    record(TAG, "风控恢复：重载未自动开始，已主动排队一轮验证 queued=$queued")
                }
                scheduleReloadVerification(started, reason)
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

    /**
     * [LOCAL FEATURE] 重载配置后确认任务是否真的恢复。
     *
     * “会话需重新登录”（`relogin_required`）**不是账号退出，而是宿主进程里的会话失效**：
     * 登出标志没变、用户打开支付宝也看不到登录页，但进程内所有 RPC 都返回
     * `2000/登录超时，请重新登录。`，只有重建进程才会拿到新会话（真机 12-09 四台设备整天 2 秒空转即为此）。
     *
     * 因此校验不能只看「本地是否已退出离线」——重载一定会把离线标志清掉，
     * 真正要看的是**重载后这一轮有没有跑成**（成功后失败计数都不为 0）。
     * 一轮都没有正向结果，说明会话仍失效，这时才升级为重建进程（等价于用户手动结束支付宝再打开）。
     */
    private fun scheduleReloadVerification(
        restartReturned: Boolean,
        offlineReason: String? = null,
        verifyAttempt: Int = 0,
        reloadAtMs: Long = System.currentTimeMillis(),
    ) {
        val sessionLost = offlineReason == ApplicationHookConstants.OFFLINE_REASON_RELOGIN
        // 任务名带序号：`scheduleLongDelay` 会先按名字取消同名任务，
        // 在回调里重排同名任务会把自己取消掉，复核链会断在这里。
        UnifiedScheduler.scheduleLongDelay(RELOAD_VERIFY_DELAY_MS, "风控重载校验#$verifyAttempt") {
            val running = ApplicationHook.mainTask?.isRunning == true
            // 重载可能刚好在跑一轮：此刻下结论会把“正在恢复”误判成失败，等下一轮再判。
            if (running) {
                record(TAG, "风控恢复：重载后任务已恢复")
                // 只有真正跑起来才算恢复成功，退避档位才会在稳定运行一段时间后清零。
                ApplicationHookConstants.noteReloginRecoverySuccess()
                return@scheduleLongDelay
            }
            val runStartedAtMs = StatusExport.currentRunStartedAtMs()
            val counters = StatusExport.currentRunCounters()
            val freshRun = runStartedAtMs >= reloadAtMs
            val progressed = freshRun &&
                ((counters["success"] ?: 0) > 0 || (counters["failed"] ?: 0) > 0)
            if (progressed) {
                record(TAG, "风控恢复：重载后本轮已跑出结果（成功=${counters["success"] ?: 0} 失败=${counters["failed"] ?: 0}），视为恢复成功")
                ApplicationHookConstants.noteReloginRecoverySuccess()
                return@scheduleLongDelay
            }
            // 重载后这一轮还没开始（调度还没触发）：此刻不能说失败，再等一个周期复核。
            if (!freshRun && !ApplicationHookConstants.isOffline() && verifyAttempt < RELOAD_VERIFY_MAX_ATTEMPTS) {
                record(TAG, "风控恢复：重载后本轮尚未开始，等待复核(${verifyAttempt + 1}/$RELOAD_VERIFY_MAX_ATTEMPTS)")
                scheduleReloadVerification(restartReturned, offlineReason, verifyAttempt + 1, reloadAtMs)
                return@scheduleLongDelay
            }
            val offline = ApplicationHookConstants.isOffline()
            record(
                TAG,
                "风控恢复：重载后未跑出任何结果（离线=$offline 本轮已开始=$freshRun）" +
                    " restart=$restartReturned reason=${offlineReason ?: "null"}",
            )
            // [LOCAL FEATURE] 每次恢复失败都加一档冷却，避免 force-stop 重启把失败计数清零后
            // 又回到 5 分钟循环（真机 12-08 一天空转上百轮即由此产生）。
            val nextCooldownMs = ApplicationHookConstants.noteReloginRecoveryFailure()
            record(
                TAG,
                "风控恢复：连续失败档位=${ApplicationHookConstants.reloginFailureStreak()}，" +
                    "下次冷却 ${nextCooldownMs / 60_000} 分钟",
            )
            // [LOCAL FEATURE] 会话失效（2000/登录超时）与普通 RPC 超时不同：
            // 进程内的登录态已经坏了，重载配置、拉起界面都拿不回来，只有重建进程才会重新握手。
            // 用户手动「结束支付宝再打开」之所以立刻恢复，就是这条路径。
            // 旧逻辑在“本地已退出离线”时直接判定恢复成功，于是每轮 2 秒撞 2000 → 重载 → 再撞，整天空转。
            // 这里改成：确认什么都没跑成之后，才升级为进程重建（等价于手动杀进程），
            // 并且不再受 `timeoutRestart` 开关约束（那个开关是给普通 RPC 超时用的）。
            if (!sessionLost && BaseModel.timeoutRestart.value != true) {
                record(TAG, "风控恢复：非会话失效且未开启“超时重启”，跳过重启目标应用")
                return@scheduleLongDelay
            }
            // [LOCAL FEATURE] 普通离线进入长退避后不再重启进程：重启会清空内存状态，
            // 却清不掉服务端的限制，只会把同一轮失败重放一遍。
            // 但 `relogin_required` 是宿主进程内的会话失效，重载配置和后台重建都拿不回来，
            // 只有重建进程才能重新握手；长退避期间也必须允许这条路径，否则会永久卡死。
            if (!sessionLost && nextCooldownMs > ApplicationHookConstants.RELOGIN_COOLDOWN_MS) {
                record(TAG, "风控恢复：非会话失效且已进入长退避，跳过重启目标应用")
                return@scheduleLongDelay
            }
            forceRestartTargetApp(forceForeground = sessionLost)
        }
    }

    /**
     * 结束并重启目标应用。
     *
     * [LOCAL FEATURE] 保持原来的前后台位置：
     * - 原本在前台：拉起登录 Activity，用户回到刚才的界面；
     * - 原本在后台：只启动宿主服务重建进程，不启动 Activity，避免把用户从其它应用抢走。
     *
     * @param forceForeground 会话失效（2000/登录超时）时必须回到前台：
     *   后台重建出的进程拿不到登录握手，之后所有 RPC 仍会返回 2000。
     */
    private fun forceRestartTargetApp(forceForeground: Boolean = false) {
        val context = ApplicationHook.appContext ?: return
        // 优先用进入离线时记录的位置：重载会清空前台标志，那时已无从判断。
        // 只有快照过期或被用户重新带回前台时，才退回当前状态。
        val restoreForeground =
            forceForeground ||
                (consumeTargetAppForegroundSnapshot()
                    ?: runCatching { isHostAppForeground() }.getOrDefault(false))
        record(TAG, "风控恢复：重载未能拉起任务，重启目标应用（原前台=$restoreForeground）")
        updateRunningStatus(if (restoreForeground) "风控恢复：重启目标应用" else "风控恢复：后台重建目标应用")
        GlobalThreadPools.execute {
            // force-stop 会终结当前进程，两行必须在同一条命令里交给模块命令服务执行，
            // 否则第二行永远发不出来。多行由 ShellManager 逐行顺序执行，不能用 ; 或 sleep。
            val userId = android.os.Process.myUserHandle().hashCode()
            val foregroundCommand =
                "am start --user $userId -n ${General.PACKAGE_NAME}/${General.CURRENT_USING_ACTIVITY}"
            val backgroundCommand =
                // 后台：启动宿主前台服务重建进程并让 Hook 完成初始化，不会切换前台界面。
                "am start-foreground-service --user $userId -n " +
                    "${General.PACKAGE_NAME}/${General.CURRENT_USING_SERVICE}"
            val command =
                "am force-stop --user $userId ${General.PACKAGE_NAME}\n" +
                    if (restoreForeground) foregroundCommand else backgroundCommand
            val result = runCatching { CommandUtil.executeCommand(context, command) }
                .onFailure { Log.printStackTrace(TAG, "重启目标应用失败", it) }
                .getOrNull()
            record(
                TAG,
                "风控恢复：重启目标应用命令已提交 foreground=$restoreForeground result=${result ?: "null"}",
            )

            // [LOCAL FEATURE] 后台重建失败时降级为拉起前台：部分机型不允许后台启动前台服务，
            // 此时宁可让界面回到前台，也不能让任务一直停着。
            if (!restoreForeground && result == null) {
                record(TAG, "风控恢复：后台重建未成功，降级为拉起前台")
                val fallback = runCatching {
                    CommandUtil.executeCommand(context, foregroundCommand)
                }.onFailure { Log.printStackTrace(TAG, "降级拉起前台失败", it) }.getOrNull()
                record(TAG, "风控恢复：降级拉起前台已提交 result=${fallback ?: "null"}")
            }
            if (restoreForeground || result == null) {
                recordReOpenAppLaunch()
            }
        }
    }

    private fun persistHostAppForeground(foreground: Boolean) {
        runCatching { DataStore.put(TARGET_APP_FOREGROUND_KEY, foreground) }
    }
}
