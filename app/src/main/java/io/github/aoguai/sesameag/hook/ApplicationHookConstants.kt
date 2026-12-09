package io.github.aoguai.sesameag.hook

import io.github.aoguai.sesameag.core.guard.RiskSignal
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.task.ModelTask.Companion.stopAllTask
import io.github.aoguai.sesameag.util.GlobalThreadPools
import io.github.aoguai.sesameag.util.Log.record
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

object ApplicationHookConstants {
    private const val TAG = "ApplicationHook"

    object BroadcastActions {
        const val RESTART: String = "com.eg.android.AlipayGphone.sesame.restart"
        const val EXECUTE: String = "com.eg.android.AlipayGphone.sesame.execute"
        const val PRE_WAKEUP: String = "com.eg.android.AlipayGphone.sesame.prewakeup"
        const val RE_LOGIN: String = "com.eg.android.AlipayGphone.sesame.reLogin"
        const val RPC_TEST: String = "com.eg.android.AlipayGphone.sesame.rpctest"
        const val MANUAL_TASK: String = "com.eg.android.AlipayGphone.sesame.manual_task"
        const val HOOK_READY: String = "com.eg.android.AlipayGphone.sesame.hook_ready"
        const val HOOK_READY_RESULT: String = "com.eg.android.AlipayGphone.sesame.hook_ready_result"
        const val PERMISSION_SNAPSHOT: String = "com.eg.android.AlipayGphone.sesame.permission_snapshot"
        const val PERMISSION_SNAPSHOT_RESULT: String = "com.eg.android.AlipayGphone.sesame.permission_snapshot_result"
        const val CAPTURE_PAGE_SNAPSHOT: String = "com.eg.android.AlipayGphone.sesame.capture_page_snapshot"
        const val REFRESH_FRIENDS: String = "com.eg.android.AlipayGphone.sesame.refresh_friends"
        const val REFRESH_FRIENDS_RESULT: String = "com.eg.android.AlipayGphone.sesame.refresh_friends_result"
        const val REFRESH_EXCHANGE_OPTIONS: String = "com.eg.android.AlipayGphone.sesame.refresh_exchange_options"
        const val REFRESH_EXCHANGE_OPTIONS_RESULT: String = "com.eg.android.AlipayGphone.sesame.refresh_exchange_options_result"
        const val ACCOUNT_CONTEXT_CHANGED: String = "com.eg.android.AlipayGphone.sesame.account_context_changed"
    }

    object AlipayClasses {
        const val APPLICATION: String = "com.alipay.mobile.framework.AlipayApplication"
        const val SOCIAL_SDK: String = "com.alipay.mobile.personalbase.service.SocialSdkContactService"
        const val LAUNCHER_ACTIVITY: String = "com.alipay.mobile.quinox.LauncherActivity"
        const val SERVICE: String = "android.app.Service"
        const val LOADED_APK: String = "android.app.LoadedApk"
    }

    const val MAX_INACTIVE_TIME: Long = 3600000L

    /**
     * [LOCAL FEATURE] 出现“重新登录”后的等待时长。
     *
     * 会话刚掉线时立刻重载或拉起会反复撞风控，统一先冷却 5 分钟再重载配置、必要时重启目标应用。
     */
    const val RELOGIN_COOLDOWN_MS: Long = 5L * 60L * 1000L

    /**
     * [LOCAL FEATURE] 会话失效恢复的阶梯退避。
     *
     * 固定 5 分钟冷却在会话确实失效时会变成死循环，需要逐级拉长。
     *
     * [LOCAL FEATURE] 但阶梯上限必须远小于“一小时以上”：
     * 退避是**整天停摆**而不是退一步重试，真机 12-08 因此出现「进离线 3 次、当前还剩 20 分钟、
     * 之后每轮 2 秒就中止」——一天能跑的轮数从几十轮掉到个位数，
     * 完成量反而比老版本的“3 分钟冷却后自愈”更少。
     * 这里把档位压到 3→5→10→20→30 分钟：既避免死循环空转，又保证当天有足够多的重试机会。
     */
    private val RELOGIN_BACKOFF_LADDER_MS = longArrayOf(
        3 * 60_000L,
        5 * 60_000L,
        10 * 60_000L,
        20 * 60_000L,
        30 * 60_000L,
    )

    private const val KEY_RELOGIN_FAILURES = "reloginBackoffFailures"
    private const val KEY_RELOGIN_LAST_FAIL_AT = "reloginBackoffLastFailAtMs"
    private const val KEY_RELOGIN_LAST_OK_AT = "reloginBackoffLastOkAtMs"

    @Volatile
    private var reloginFailureStreak: Int = -1

    @Volatile
    private var reloginLastFailAtMs: Long = 0L

    @Volatile
    private var reloginLastOkAtMs: Long = 0L

    private fun loadReloginBackoff() {
        if (reloginFailureStreak >= 0) return
        synchronized(this) {
            if (reloginFailureStreak >= 0) return
            reloginFailureStreak = runCatching {
                io.github.aoguai.sesameag.util.DataStore.get(KEY_RELOGIN_FAILURES, Int::class.javaObjectType)
            }.getOrNull() ?: 0
            reloginLastFailAtMs = runCatching {
                io.github.aoguai.sesameag.util.DataStore.get(KEY_RELOGIN_LAST_FAIL_AT, Long::class.javaObjectType)
            }.getOrNull() ?: 0L
            reloginLastOkAtMs = runCatching {
                io.github.aoguai.sesameag.util.DataStore.get(KEY_RELOGIN_LAST_OK_AT, Long::class.javaObjectType)
            }.getOrNull() ?: 0L
        }
    }

    /** 当前会话失效恢复的冷却时长（按连续失败次数阶梯放大）。 */
    @JvmStatic
    fun reloginCooldownMs(): Long {
        loadReloginBackoff()
        val index = reloginFailureStreak.coerceIn(0, RELOGIN_BACKOFF_LADDER_MS.size - 1)
        return RELOGIN_BACKOFF_LADDER_MS[index]
    }

    /** 记录一次会话失效恢复失败，返回新的冷却时长。 */
    @JvmStatic
    fun noteReloginRecoveryFailure(): Long {
        loadReloginBackoff()
        synchronized(this) {
            reloginFailureStreak = (reloginFailureStreak + 1).coerceAtMost(RELOGIN_BACKOFF_LADDER_MS.size - 1)
            reloginLastFailAtMs = nowProvider()
            runCatching { io.github.aoguai.sesameag.util.DataStore.put(KEY_RELOGIN_FAILURES, reloginFailureStreak) }
            runCatching { io.github.aoguai.sesameag.util.DataStore.put(KEY_RELOGIN_LAST_FAIL_AT, reloginLastFailAtMs) }
        }
        val cooldown = reloginCooldownMs()
        record(
            TAG,
            "会话恢复连续失败 ${reloginFailureStreak + 1} 次，冷却延长至 ${cooldown / 60_000} 分钟",
        )
        return cooldown
    }

    /**
     * 记录一次「确实跑起来了」的成功信号。
     *
     * 恢复成功只说明这一轮起来了，不代表会话已经稳定：
     * 因此这里只记录成功时间，真正的档位清零由 [noteReloginStableRun] 在
     * 之后仍有成功执行时完成，避免偶发一次成功后立刻回到 5 分钟循环。
     */
    @JvmStatic
    fun noteReloginRecoverySuccess() {
        loadReloginBackoff()
        if (reloginFailureStreak <= 0) return
        val now = nowProvider()
        synchronized(this) {
            reloginLastOkAtMs = now
            runCatching { io.github.aoguai.sesameag.util.DataStore.put(KEY_RELOGIN_LAST_OK_AT, now) }
        }
        noteReloginStableRun(now)
    }

    /**
     * 稳定运行判定：跑完一整轮且没有失败，就说明会话已经可用，立即清零退避档位。
     *
     * [LOCAL FEATURE] 旧实现还要求「距上次失败满 1 小时」，结果是失败一次就得背着高档位一整天：
     * 真机 12-08 小米 8 进离线 3 次、冷却还剩 20 分钟，之后每轮 2 秒就中止，
     * 当天只有排在最前面的运动/青春特权真正跑起来。成功跑完一轮本身就是最强的可用证据，
     * 这里改为直接清零。
     */
    @JvmStatic
    fun noteReloginStableRun(nowMs: Long = nowProvider()) {
        loadReloginBackoff()
        if (reloginFailureStreak <= 0) return
        if (isOffline()) return
        synchronized(this) {
            if (reloginFailureStreak <= 0) return
            reloginFailureStreak = 0
            runCatching { io.github.aoguai.sesameag.util.DataStore.put(KEY_RELOGIN_FAILURES, 0) }
        }
        record(TAG, "整轮执行成功，重置会话恢复退避档位")
    }

    /** 当前退避档位，供 dashboard/日志展示。 */
    @JvmStatic
    fun reloginFailureStreak(): Int {
        loadReloginBackoff()
        return reloginFailureStreak.coerceAtLeast(0)
    }

    /**
     * [LOCAL FEATURE] “重新登录”离线原因。
     *
     * 独立于 `auth_like`：验证类离线会在用户回到前台时立刻恢复，
     * 而会话掉线必须等满冷却才能重载，否则会紧接着再撞一次。
     */
    const val OFFLINE_REASON_RELOGIN: String = "relogin_required"

    // --------------------------------------------------------------------
    // Offline policy (Phase 3)
    // 目标：在不改变现有熔断阈值/通知逻辑的前提下，补齐离线原因/事件队列等可观测能力，
    // 并提供统一的 shouldBlockRpc() gating 点，避免“部分入口绕过离线”。
    // --------------------------------------------------------------------

    @Volatile
    var nowProvider: () -> Long = { System.currentTimeMillis() }

    @Volatile
    var offline: Boolean = false
        private set

    @JvmStatic
    fun isOffline(): Boolean = offline

    @Volatile
    var offlineUntilMs: Long = 0L
        private set

    @Volatile
    var offlineReason: String? = null
        private set

    @Volatile
    var offlineReasonDetail: String? = null
        private set

    val offlineEnterCount: AtomicInteger = AtomicInteger(0)
    val offlineExitCount: AtomicInteger = AtomicInteger(0)

    // [LOCAL FEATURE] 离线恢复看门狗：离线冷却到期后自动解除，不再依赖目标应用 onResume。
    private const val OFFLINE_RECOVERY_WATCHDOG_MS: Long = 30_000L

    @Volatile
    private var offlineRecoveryJob: Job? = null

    @Volatile
    var lastOfflineEnterAtMs: Long = 0L
        private set

    @Volatile
    var lastOfflineExitAtMs: Long = 0L
        private set

    @Volatile
    var lastOfflineEnterReason: String? = null
        private set

    @Volatile
    var lastOfflineEnterReasonDetail: String? = null
        private set

    enum class OfflineEventType {
        ENTER,
        REFRESH,
        EXIT,
    }

    data class OfflineEvent(
        val type: OfflineEventType,
        val atMs: Long,
        val cooldownMs: Long,
        val untilMs: Long,
        val reason: String?,
        val detail: String?,
    )

    data class AuthLikeOfflineSnapshot(
        val active: Boolean,
        val untilMs: Long,
        val detail: String,
        val method: String,
        val code: String,
        val message: String,
    )

    private const val OFFLINE_EVENT_MAX = 64
    private val offlineEvents = ConcurrentLinkedQueue<OfflineEvent>()
    private val offlineEventSize = AtomicInteger(0)

    private fun addOfflineEvent(event: OfflineEvent) {
        offlineEvents.add(event)
        val size = offlineEventSize.incrementAndGet()
        if (size <= OFFLINE_EVENT_MAX) return

        while (offlineEventSize.get() > OFFLINE_EVENT_MAX) {
            val removed = offlineEvents.poll() ?: break
            offlineEventSize.decrementAndGet()
            if (removed === event) break
        }
    }

    @JvmStatic
    fun getOfflineEventsSnapshot(): List<OfflineEvent> = offlineEvents.toList()

    private fun extractOfflineDetailValue(
        detail: String,
        key: String,
        vararg nextKeys: String,
    ): String {
        val marker = "$key="
        val start = detail.indexOf(marker)
        if (start < 0) {
            return ""
        }
        val valueStart = start + marker.length
        var valueEnd = detail.length
        for (nextKey in nextKeys) {
            val candidate = detail.indexOf(" $nextKey=", valueStart)
            if (candidate >= 0 && candidate < valueEnd) {
                valueEnd = candidate
            }
        }
        return detail.substring(valueStart, valueEnd).trim()
    }

    private fun extractOfflineMethod(detail: String): String {
        val explicitMethod = extractOfflineDetailValue(detail, "method", "code", "msg", "reason")
        if (explicitMethod.isNotBlank()) {
            return explicitMethod
        }
        val firstMarker =
            sequenceOf(" code=", " msg=", " reason=")
                .map { detail.indexOf(it) }
                .filter { it >= 0 }
                .minOrNull()
                ?: -1
        if (firstMarker <= 0) {
            return ""
        }
        val candidate = detail.substring(0, firstMarker).trim()
        return candidate.takeIf { it.contains(".") && !it.contains(" ") }.orEmpty()
    }

    @JvmStatic
    fun getLatestAuthLikeOfflineSnapshot(): AuthLikeOfflineSnapshot? {
        val active = offline && offlineReason == "auth_like"
        val detail =
            when {
                active -> offlineReasonDetail
                lastOfflineEnterReason == "auth_like" -> lastOfflineEnterReasonDetail
                else -> null
            }?.trim().orEmpty()
        if (detail.isBlank()) {
            return null
        }
        return AuthLikeOfflineSnapshot(
            active = active,
            untilMs = if (active) offlineUntilMs else 0L,
            detail = detail,
            method = extractOfflineMethod(detail),
            code = extractOfflineDetailValue(detail, "code", "msg", "reason"),
            message = extractOfflineDetailValue(detail, "msg", "reason"),
        )
    }

    @JvmStatic
    fun enterOffline(
        cooldownMs: Long,
        reason: String? = null,
        detail: String? = null,
    ) {
        // [LOCAL FEATURE] “重新登录”单独处理：固定 5 分钟冷却 + 独立原因，
        // 让冷却到期后走“重载配置 → 必要时重启进程”的恢复路径，而不是等用户手动回到前台。
        val relogin = RiskSignal.isReloginSignal(detail.orEmpty())
        val effectiveReason = if (relogin) OFFLINE_REASON_RELOGIN else reason
        // [LOCAL FEATURE] 会话失效按连续失败次数阶梯退避（5m→15m→30m→1h→4h）。
        // 固定 5 分钟会让确认失效的会话陷入「冷却→重载→重启→再冷却」的死循环。
        val effectiveCooldownMs = if (relogin) reloginCooldownMs() else cooldownMs
        if (relogin) {
            // 结束进程前无法再判断前后台，进入离线时就记住原始位置。
            runCatching { ApplicationResumeCoordinator.rememberTargetAppForeground() }
        }
        val wasOffline = offline
        val now = nowProvider()

        offline = true
        offlineReason = effectiveReason
        offlineReasonDetail = detail

        if (!wasOffline) {
            offlineEnterCount.incrementAndGet()
            lastOfflineEnterAtMs = now
            lastOfflineEnterReason = effectiveReason
            lastOfflineEnterReasonDetail = detail
        }

        offlineUntilMs = if (effectiveCooldownMs > 0) (now + effectiveCooldownMs) else 0L

        record(
            TAG,
            "enterOffline: type=${if (wasOffline) OfflineEventType.REFRESH else OfflineEventType.ENTER} cooldownMs=$effectiveCooldownMs untilMs=$offlineUntilMs reason=${effectiveReason ?: "null"} detail=${detail ?: "null"}",
        )

        addOfflineEvent(
            OfflineEvent(
                type = if (wasOffline) OfflineEventType.REFRESH else OfflineEventType.ENTER,
                atMs = now,
                cooldownMs = effectiveCooldownMs,
                untilMs = offlineUntilMs,
                reason = effectiveReason,
                detail = detail,
            ),
        )

        if (!wasOffline) {
            if (effectiveCooldownMs > 0L) {
                record(TAG, "离线冷却 ${effectiveCooldownMs / 60_000} 分钟后自动重载配置并恢复任务")
            }
            val runningMainTask = ApplicationHook.mainTask
            if (runningMainTask?.isRunning == true) {
                record(TAG, "offline entered, stop current mainTask to pause workflow")
                runningMainTask.stopTask()
            }
            stopAllTask()
            // 离线/风控发生时实时通知用户（含滑块验证 auth_like），补齐“风控无感知”缺口。
            if (BaseModel.errNotify.value == true) {
                val title =
                    when (effectiveReason) {
                        "auth_like" -> "检测到风控/验证，已暂停"
                        OFFLINE_REASON_RELOGIN -> "会话需重新登录，已暂停"
                        "rpc_error_threshold" -> "RPC 连续失败，已暂停"
                        "network_error_threshold" -> "网络异常次数超过阈值，已暂停"
                        else -> "模块已进入离线，已暂停"
                    }
                runCatching {
                    io.github.aoguai.sesameag.util.Notify.sendAlert(
                        title,
                        detail?.takeIf { it.isNotBlank() } ?: "请打开目标应用完成验证或查看错误日志",
                    )
                }
            }
        }

        AccountSessionCoordinator.refreshWorkflowState(
            ApplicationHook.appContext,
            if (wasOffline) "offline_refresh" else "offline_enter",
        )
        ModuleStatusReporter.requestUpdate(if (wasOffline) "offline_refresh" else "offline_enter")
        ensureOfflineRecoveryWatchdog()
    }

    /**
     * [LOCAL FEATURE] 离线冷却到期后自动尝试恢复执行。
     * 目标应用已在前台时不会触发 onResume，原先只能靠杀进程重置离线静态状态；
     * 这里在冷却到期后主动调用恢复入口，避免任务永久卡死。
     */
    private fun ensureOfflineRecoveryWatchdog() {
        synchronized(this) {
            if (offlineRecoveryJob?.isActive == true) return
            offlineRecoveryJob = GlobalThreadPools.execute(
                Dispatchers.Default + CoroutineName("OfflineRecoveryWatchdog"),
            ) {
                while (isOffline()) {
                    val untilMs = offlineUntilMs
                    val remainingMs = if (untilMs > 0L) untilMs - nowProvider() else 0L
                    delay(
                        if (remainingMs > 0L) {
                            remainingMs.coerceAtMost(OFFLINE_RECOVERY_WATCHDOG_MS)
                        } else {
                            OFFLINE_RECOVERY_WATCHDOG_MS
                        },
                    )
                    if (!isOffline()) break
                    if (offlineUntilMs > 0L && nowProvider() < offlineUntilMs) continue
                    record(TAG, "offline watchdog: 冷却到期，重载配置并恢复任务 reason=${offlineReason ?: "null"}")
                    runCatching {
                        ApplicationResumeCoordinator.tryRecoverOffline("offline_watchdog", reloadConfig = true)
                    }
                    // 恢复入口可能因旧任务未退出而暂不解除离线，只有真正退出离线才结束看门狗。
                    if (!isOffline()) break
                }
            }
        }
    }

    @JvmStatic
    fun getOfflineCooldownMs(): Long {
        val configured = BaseModel.offlineCooldown.value?.toLong() ?: 0L
        if (configured > 0L) {
            return maxOf(configured, 180000L)
        }

        return maxOf(
            BaseModel.checkInterval.value?.toLong() ?: 180000L,
            180000L,
        )
    }

    @JvmStatic
    fun setOffline(value: Boolean) {
        setOffline(value, null, null)
    }

    @JvmStatic
    fun setOffline(
        value: Boolean,
        reason: String?,
        detail: String?,
    ) {
        if (value) {
            enterOffline(0L, reason, detail)
        } else {
            exitOffline()
        }
    }

    @JvmStatic
    fun exitOffline() {
        if (!offline) return

        val now = nowProvider()
        val enterAtMs = lastOfflineEnterAtMs
        val durationMs = if (enterAtMs > 0L) (now - enterAtMs).coerceAtLeast(0L) else -1L
        val enterReason = offlineReason
        val enterDetail = offlineReasonDetail

        offline = false
        offlineUntilMs = 0L
        offlineReason = null
        offlineReasonDetail = null

        offlineExitCount.incrementAndGet()
        lastOfflineExitAtMs = now

        addOfflineEvent(
            OfflineEvent(
                type = OfflineEventType.EXIT,
                atMs = now,
                cooldownMs = 0L,
                untilMs = 0L,
                reason = enterReason,
                detail = enterDetail,
            ),
        )

        record(TAG, "exitOffline: type=EXIT durationMs=$durationMs reason=${enterReason ?: "null"} detail=${enterDetail ?: "null"}")

        // 恢复后重新累计 RPC 失败次数，避免残留计数让下一次个别失败立刻再次触发熔断。
        RequestManager.resetFailureCounter()
        // [LOCAL FEATURE] 会话已恢复，清空升级全局离线用的证据，
        // 否则上一轮命中过的记录会让下一轮的单次 2000 立刻又算成「多个大项同时失效」。
        runCatching { io.github.aoguai.sesameag.core.guard.RiskGovernor.clearSessionEvidence() }

        AccountSessionCoordinator.refreshWorkflowState(
            ApplicationHook.appContext,
            "offline_exit",
        )
        ModuleStatusReporter.requestUpdate("offline_exit")
    }

    @JvmStatic
    fun shouldBlockRpc(): Boolean = offline

    enum class TriggerPriority(
        val weight: Int,
    ) {
        HIGH(2),
        NORMAL(1),
        LOW(0),
    }

    enum class TriggerType {
        ON_RESUME,
        INIT,
        ALARM_POLL,
        ALARM_WAKEUP,
        BROADCAST_EXECUTE,
        BROADCAST_PREWAKEUP,
        INTERVAL_RETRY,
    }

    data class TriggerInfo(
        val type: TriggerType,
        val priority: TriggerPriority = TriggerPriority.NORMAL,
        val createdAtMs: Long = System.currentTimeMillis(),
        val alarmTriggered: Boolean = false,
        val wakenAtTime: Boolean = false,
        val wakenTime: String? = null,
        val reason: String? = null,
        val dedupeKey: String? = null,
        val persistentScheduleId: String? = null,
        val ownerUserId: String? = null,
        val sessionEpoch: Long = 0L,
    ) {
        fun summary(): String {
            val parts = mutableListOf<String>()
            parts.add(type.name)
            parts.add("p=${priority.name}")
            if (alarmTriggered) parts.add("alarm")
            if (wakenAtTime) parts.add("wakenAtTime")
            if (!wakenTime.isNullOrBlank()) parts.add("wakenTime=$wakenTime")
            if (!reason.isNullOrBlank()) parts.add("reason=$reason")
            if (!persistentScheduleId.isNullOrBlank()) parts.add("schedule=$persistentScheduleId")
            if (!ownerUserId.isNullOrBlank()) parts.add("owner=$ownerUserId")
            if (sessionEpoch > 0L) parts.add("session=$sessionEpoch")
            return parts.joinToString(" ")
        }
    }

    private const val MAX_TRIGGER_QUEUE_SIZE = 32
    private data class TriggerState(
        val pending: TriggerInfo? = null,
        val queued: List<TriggerInfo> = emptyList(),
        val lastConsumed: TriggerInfo? = null,
    )
    private val triggers = java.util.concurrent.atomic.AtomicReference(TriggerState())

    val lastConsumedTrigger: TriggerInfo?
        get() = triggers.get().lastConsumed

    fun hasPendingTriggers(): Boolean = triggers.get().let { it.pending != null || it.queued.isNotEmpty() }

    fun pendingTriggerCount(): Int = triggers.get().let { (if (it.pending == null) 0 else 1) + it.queued.size }

    data class TriggerQueueResult(
        val accepted: Boolean,
        val displaced: TriggerInfo? = null,
        val replaced: List<TriggerInfo> = emptyList(),
    )

    fun setPendingTrigger(trigger: TriggerInfo): TriggerQueueResult {
        while (true) {
            val before = triggers.get()
            val key = trigger.dedupeKey
            val replaced = if (key.isNullOrBlank()) emptyList() else
                (listOfNotNull(before.pending) + before.queued).filter { it.dedupeKey == key }
            var pending = before.pending?.takeUnless { candidate -> replaced.any { it === candidate } }
            val queued = before.queued.filterNot { candidate -> replaced.any { it === candidate } }.toMutableList()
            val toQueue = when {
                pending == null -> { pending = trigger; null }
                trigger.priority.weight > pending.priority.weight -> pending.also { pending = trigger }
                else -> trigger
            }
            var displaced: TriggerInfo? = null
            if (toQueue != null) {
                if (queued.size >= MAX_TRIGGER_QUEUE_SIZE) {
                    val index = queued.indexOfFirst {
                        it.type == TriggerType.ALARM_POLL && it.priority == TriggerPriority.LOW
                    }.takeIf { it >= 0 } ?: 0
                    displaced = queued.removeAt(index)
                }
                queued.add(toQueue)
            }
            val after = before.copy(pending = pending, queued = queued.toList())
            if (!triggers.compareAndSet(before, after)) continue
            displaced?.let { record(TAG, "🗑️ trigger queue full, defer displaced: ${it.summary()}") }
            record(TAG, "📥 trigger queued: ${trigger.summary()} | pending=${pending?.summary()} | q=${queued.size}")
            return TriggerQueueResult(accepted = true, displaced = displaced, replaced = replaced)
        }
    }

    fun consumePendingTrigger(): TriggerInfo? {
        while (true) {
            val before = triggers.get()
            val trigger = before.pending ?: before.queued.maxByOrNull { it.priority.weight } ?: return null
            val after = if (before.pending != null) {
                before.copy(pending = null, lastConsumed = trigger)
            } else {
                val queued = before.queued.toMutableList()
                queued.removeAt(queued.indexOfFirst { it === trigger })
                before.copy(queued = queued.toList(), lastConsumed = trigger)
            }
            if (!triggers.compareAndSet(before, after)) continue
            record(TAG, "📤 trigger consumed: ${trigger.summary()} | remain=${(if (after.pending == null) 0 else 1) + after.queued.size}")
            return trigger
        }
    }

    fun clearPendingTriggers(reason: String? = null) {
        val before = triggers.getAndUpdate { it.copy(pending = null, queued = emptyList()) }
        record(TAG, "🧹 trigger cleared${if (reason.isNullOrBlank()) "" else ": $reason"} | before=${(if (before.pending == null) 0 else 1) + before.queued.size} after=0")
    }

    fun removePendingTriggers(
        reason: String,
        predicate: (TriggerInfo) -> Boolean,
    ): List<TriggerInfo> {
        val snapshot = triggers.get()
        val rejected = (listOfNotNull(snapshot.pending) + snapshot.queued).filter(predicate)
        while (true) {
            val before = triggers.get()
            val removed = (listOfNotNull(before.pending) + before.queued).filter { candidate ->
                rejected.any { it === candidate }
            }
            if (removed.isEmpty()) return emptyList()
            val after = before.copy(
                pending = before.pending?.takeUnless { candidate -> removed.any { it === candidate } },
                queued = before.queued.filterNot { candidate -> removed.any { it === candidate } },
            )
            if (!triggers.compareAndSet(before, after)) continue
            record(TAG, "🧹 trigger removed: $reason | count=${removed.size} remain=${(if (after.pending == null) 0 else 1) + after.queued.size}")
            return removed
        }
    }

    private const val DEFAULT_ENTRY_DEBOUNCE_MS: Long = 150L

    @OptIn(ExperimentalCoroutinesApi::class)
    private val entryDispatcher = Dispatchers.Default.limitedParallelism(1)

    private val debouncedJobs = ConcurrentHashMap<String, Job>()

    fun submitEntry(
        name: String,
        block: () -> Unit,
    ): Job =
        GlobalThreadPools.execute(entryDispatcher + CoroutineName("Entry:$name")) {
            block()
        }

    fun submitEntryDebounced(
        name: String,
        debounceMs: Long = DEFAULT_ENTRY_DEBOUNCE_MS,
        block: () -> Unit,
    ): Job {
        debouncedJobs.remove(name)?.cancel()

        val job =
            GlobalThreadPools.execute(entryDispatcher + CoroutineName("Entry:$name")) {
                // 同名入口取消旧任务后等待防抖窗口，只执行最后一次触发，避免重复信号启动相同工作流。
                if (debounceMs > 0) delay(debounceMs)
                block()
            }

        debouncedJobs[name] = job
        job.invokeOnCompletion { debouncedJobs.remove(name, job) }
        return job
    }
}
