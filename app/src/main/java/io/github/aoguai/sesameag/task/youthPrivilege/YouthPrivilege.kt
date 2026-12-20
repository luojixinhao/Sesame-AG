package io.github.aoguai.sesameag.task.youthPrivilege

import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.state.MetricStore
import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.model.ModelFields
import io.github.aoguai.sesameag.model.ModelGroup
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.model.withDesc
import io.github.aoguai.sesameag.task.ModelTask
import io.github.aoguai.sesameag.task.TaskExecutionOutcome
import io.github.aoguai.sesameag.task.TaskExecutionReport
import io.github.aoguai.sesameag.task.antForest.AntForestRpcCall
import io.github.aoguai.sesameag.task.common.TaskFlowAction
import io.github.aoguai.sesameag.task.common.TaskFlowActionResult
import io.github.aoguai.sesameag.task.common.TaskFlowAdapter
import io.github.aoguai.sesameag.task.common.TaskFlowDecision
import io.github.aoguai.sesameag.task.common.TaskFlowEngine
import io.github.aoguai.sesameag.task.common.TaskFlowItem
import io.github.aoguai.sesameag.task.common.TaskFlowPhase
import io.github.aoguai.sesameag.task.common.TaskFlowSnapshot
import io.github.aoguai.sesameag.task.common.TaskRpcFailureType
import io.github.aoguai.sesameag.util.DailyActionGuard
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TaskBlacklist
import io.github.aoguai.sesameag.util.UserDataStoreManager
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

class YouthPrivilege : ModelTask() {
    companion object {
        const val TAG = "YouthPrivilege"
        const val SUCCESS = "SUCCESS"
        const val CHECK_IN_ACTION = "CHECK_IN"
        const val CHECKED_IN_ACTION = "DO_TASK"
        const val STATUS_FINISHED = "FINISHED"
        const val STATUS_RECEIVED = "RECEIVED"
        const val STATUS_COMPLETE = "COMPLETE"
        const val STATUS_PROCESSING = "PROCESSING"
        const val STATUS_TO_APPLY = "TO_APPLY"
        const val STATUS_NONE = "NONE"
        const val ACTION_SIGNUP = "SIGNUP"
        const val ACTION_DO_NOTHING = "DO_NOTHING"
        const val ACTION_COMPLETE = "COMPLETE"
        const val TASK_TYPE_BROWSER = "BROWSER"
        const val RESULT_NOT_TARGET_USER = "NOT_TARGET_USER"
        private const val YOUTH_ZONE = "Asia/Shanghai"
        private const val LEGACY_MULTI_DRAW_PENDING_KEY = "youthMultiDraws:2026-09-30:pending"
        private const val MAX_LOG_JSON_LENGTH = 300

        private val LEGACY_FOREST_ROUTES = listOf(
            ForestRewardRoute("DNHZ_SL_college", "DNHZ_SL_college", "DAXUESHENG_SJK", "双击卡"),
            ForestRewardRoute("DXS_BHZ", "202212TJBRW", "NENGLIANGZHAO_20230807", "保护罩"),
            ForestRewardRoute("DXS_JSQ", "202212TJBRW", "JIASUQI_20230808", "加速器"),
        )

        internal fun claimForestPropsFromForest(): Boolean =
            Model.getModel(YouthPrivilege::class.java)?.claimForestPropsForForest() ?: false
    }

    private data class ForestRewardRoute(
        val firstTaskType: String,
        val source: String,
        val awardTaskType: String,
        val displayName: String,
    )

    private var checkIn: BooleanModelField? = null
    private var forestProps: BooleanModelField? = null
    private var youthTasks: BooleanModelField? = null
    private var multiDraws: BooleanModelField? = null

    override fun getName(): String = "青春特权"

    override fun getGroup(): ModelGroup = ModelGroup.MEMBER

    override fun getIcon(): String = "AntMember.png"

    override fun getFields(): ModelFields =
        ModelFields().apply {
            addField(
                BooleanModelField("youthPrivilegeCheckIn", "青春特权 | 签到青春豆", false)
                    .withDesc("自动签到领取青春豆。")
                    .also { checkIn = it },
            )
            addField(
                BooleanModelField("youthPrivilegeForestProps", "青春特权 | 森林道具", false)
                    .withDesc("领取青春特权中的双击卡、保护罩和加速器。")
                    .also { forestProps = it },
            )
            addField(
                BooleanModelField("youthPrivilegeTasks", "青春特权 | 青春任务", false)
                    .withDesc("自动完成青春特权任务。")
                    .also { youthTasks = it },
            )
            addField(
                BooleanModelField("youthPrivilegeMultiDraws", "青春特权 | 青春豆十连抽", false)
                    .withDesc("消耗服务端显示的青春豆成本执行十连抽，受余额和每周额度限制。")
                    .also { multiDraws = it },
            )
        }

    override suspend fun runSuspend() {
        try {
            Log.youthPrivilege("青春特权执行开始")
            if (checkIn?.value == true) {
                handleCheckIn()
            }
            if (forestProps?.value == true) {
                claimForestProps()
            }
            if (youthTasks?.value == true) {
                val taskAdapter = YouthTaskFlowAdapter()
                TaskFlowEngine(taskAdapter, roundSleepMs = 680L).run()
                taskAdapter.recordTaskMetrics()
                claimTrialPrize()
                val monthlyAdapter = MonthlyPrivilegeAdapter()
                TaskFlowEngine(monthlyAdapter, roundSleepMs = 0L).run()
                monthlyAdapter.recordMetrics()
            }
            if (multiDraws?.value == true) {
                handleMultiDraws()
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            throw t
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "青春特权执行异常", t)
            TaskExecutionReport.current()?.recordException()
        } finally {
            Log.youthPrivilege("青春特权执行结束")
        }
    }

    private fun handleMultiDraws() {
        // [LOCAL FEATURE] 十连抽按周保存待确认标记并明确记录小项结果，避免未抽取时误标完成。
        val store = UserDataStoreManager.getCurrentInstance() ?: return
        val itemKey = ItemKey("YouthPrivilege", "youthPrivilegeMultiDraws")
        fun recordOutcome(outcome: TaskExecutionOutcome) {
            TaskExecutionReport.current()?.recordItemOutcome(itemKey, outcome)
        }
        if (Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_MULTI_DRAW_DONE)) {
            Log.youthPrivilege("青春豆十连抽今日已确认完成，跳过重复查询")
            recordOutcome(TaskExecutionOutcome.SUCCESS)
            return
        }
        val zone = ZoneId.of(YOUTH_ZONE)
        val today = LocalDate.now(zone)
        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val pendingKey = "youthMultiDraws:${weekStart.format(DateTimeFormatter.BASIC_ISO_DATE)}:pending"
        val pendingExpireMs = weekStart.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
        // 旧版本使用固定日期 key，周期早已结束；清理掉，避免永久挡住后续周额度。
        store.removePersistentFlag(LEGACY_MULTI_DRAW_PENDING_KEY)
        if (ApplicationHookConstants.isOffline()) {
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        val index = JSONObject(YouthPrivilegeRpcCall.queryLotteryIndex())
        if (!isYouthSuccess(index)) {
            Log.error(TAG, "青春豆十连抽首页查询失败:${index.toString().take(MAX_LOG_JSON_LENGTH)}")
            recordOutcome(TaskExecutionOutcome.FAILED)
            return
        }
        val status = index.optString("multiDrawsLotteryStatus")
        val costRaw = index.optString("multiDrawsCost")
        val balanceRaw = index.optString("totalAmount")
        val cost = costRaw.toBigDecimalOrNull()
        val balance = balanceRaw.toBigDecimalOrNull()
        val metrics = linkedMapOf<String, Long?>(
            MetricStore.Keys.YOUTH_MULTI_DRAW_AVAILABLE to if (status == "DRAW") 1L else 0L,
        )
        cost?.toLong()?.let { metrics[MetricStore.Keys.YOUTH_MULTI_DRAW_COST] = it }
        balance?.toLong()?.let { metrics[MetricStore.Keys.YOUTH_BEAN_BALANCE] = it }
        MetricStore.putAll(metrics)
        if (status == "LIMIT") {
            store.removePersistentFlag(pendingKey)
            Log.youthPrivilege("青春豆十连抽本周额度已用完，当前余额=$balanceRaw")
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        if (status != "DRAW") {
            Log.youthPrivilege("青春豆十连抽当前不可执行#status=$status 余额=$balanceRaw 成本=$costRaw")
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        if (store.hasPersistentFlag(pendingKey)) {
            Log.youthPrivilege("青春豆十连抽本周已有未确认请求，仅回查额度，暂不再次消费#余额=$balanceRaw 成本=$costRaw")
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        if (cost == null || balance == null || cost.signum() <= 0 || balance.signum() < 0) {
            Log.error(TAG, "青春豆十连抽缺少有效成本或余额#status=$status 余额=$balanceRaw 成本=$costRaw")
            recordOutcome(TaskExecutionOutcome.FAILED)
            return
        }
        if (balance < cost) {
            Log.youthPrivilege("青春豆十连抽余额不足#余额=$balanceRaw 成本=$costRaw")
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        if (ApplicationHookConstants.isOffline()) {
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        // 付费动作没有抓到幂等键；请求结果不确定时保留待确认，避免再次扣除青春豆。
        store.setPersistentFlag(pendingKey, pendingExpireMs)
        val result = try {
            JSONObject(YouthPrivilegeRpcCall.multiDrawsLottery())
        } catch (t: Throwable) {
            if (!ApplicationHookConstants.isOffline()) TaskExecutionReport.current()?.recordException()
            Log.printStackTrace(TAG, "青春豆十连抽响应异常，保留回查", t)
            null
        }
        if (result != null && isYouthSuccess(result)) {
            val prizes = result.optJSONArray("lotteryPrizeInfoList")
            if (prizes == null) Log.error(TAG, "青春豆十连抽响应缺少实际奖励列表:${result.toString().take(MAX_LOG_JSON_LENGTH)}")
            for (indexInPrizes in 0 until (prizes?.length() ?: 0)) {
                val prize = prizes?.optJSONObject(indexInPrizes) ?: continue
                Log.youthPrivilege("青春豆十连抽🎁[${prize.optString("title")}] ${prize.optString("subTitle")}")
            }
        } else if (result != null) {
            Log.error(TAG, "青春豆十连抽失败，不立即重试:${result.toString().take(MAX_LOG_JSON_LENGTH)}")
        }
        val confirmed = try {
            JSONObject(YouthPrivilegeRpcCall.queryLotteryIndex())
        } catch (t: Throwable) {
            if (!ApplicationHookConstants.isOffline()) TaskExecutionReport.current()?.recordException()
            Log.printStackTrace(TAG, "青春豆十连抽回查异常，保留待确认", t)
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        if (!isYouthSuccess(confirmed)) {
            Log.error(TAG, "青春豆十连抽回查失败，保留待确认:${confirmed.toString().take(MAX_LOG_JSON_LENGTH)}")
            recordOutcome(TaskExecutionOutcome.SKIPPED)
            return
        }
        val confirmedStatus = confirmed.optString("multiDrawsLotteryStatus")
        val confirmedMetrics = linkedMapOf<String, Long?>(
            MetricStore.Keys.YOUTH_MULTI_DRAW_AVAILABLE to if (confirmedStatus == "DRAW") 1L else 0L,
        )
        confirmed.optString("multiDrawsCost").toBigDecimalOrNull()?.toLong()?.let {
            confirmedMetrics[MetricStore.Keys.YOUTH_MULTI_DRAW_COST] = it
        }
        confirmed.optString("totalAmount").toBigDecimalOrNull()?.toLong()?.let {
            confirmedMetrics[MetricStore.Keys.YOUTH_BEAN_BALANCE] = it
        }
        MetricStore.putAll(confirmedMetrics)
        if (confirmedStatus == "LIMIT") {
            store.removePersistentFlag(pendingKey)
            Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_MULTI_DRAW_DONE)
            MetricStore.add(MetricStore.Keys.YOUTH_MULTI_DRAW_COUNT_TODAY, 1L)
            Log.youthPrivilege("青春豆十连抽额度已确认消耗，剩余余额=${confirmed.optString("totalAmount")}")
            recordOutcome(TaskExecutionOutcome.SUCCESS)
        } else {
            Log.error(
                TAG,
                "青春豆十连抽额度尚未确认变化，不重复抽取#status=${confirmedStatus.ifBlank { "UNKNOWN" }} 余额=${confirmed.optString("totalAmount")}",
            )
            recordOutcome(TaskExecutionOutcome.SKIPPED)
        }
    }

    internal fun claimForestPropsForForest(): Boolean {
        if (!isEnable() || forestProps?.value != true) {
            return false
        }
        return claimForestProps()
    }

    private fun handleCheckIn() {
        if (Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE)) {
            MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 1L)
            Log.youthPrivilege("青春特权今日签到已确认，跳过重复签到查询")
            return
        }
        if (Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_NOT_TARGET)) {
            Log.youthPrivilege("青春特权签到当前账号非目标用户，今日跳过重复查询")
            return
        }
        // 离线/熔断期间查询必然返回同一失败，直接退出，避免同一错误在本轮被反复记录。
        if (ApplicationHookConstants.isOffline()) {
            Log.youthPrivilege("青春特权签到[离线模式，本轮跳过]")
            return
        }
        val model = JSONObject(YouthPrivilegeRpcCall.queryCheckInModel())
        if (!isYouthSuccess(model)) {
            if (markCheckInNotTargetIfMatched(model)) return
            MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 0L)
            Log.error(TAG, "青春特权签到模型查询失败:$model")
            return
        }
        val checkInInfo = model.optJSONObject("studentCheckInInfo")
        val action = checkInInfo?.optString("action").orEmpty()
        when (action) {
            CHECK_IN_ACTION -> {
                val result = JSONObject(YouthPrivilegeRpcCall.checkIn())
                if (!isYouthSuccess(result)) {
                    if (markCheckInNotTargetIfMatched(result)) return
                    MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 0L)
                    Log.error(TAG, "青春特权签到执行失败:$result")
                    return
                }
                confirmCheckInAfterAction()
            }

            CHECKED_IN_ACTION -> {
                Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE)
                MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 1L)
                Log.youthPrivilege("青春特权签到已完成#action=$action")
            }

            else -> Log.youthPrivilege("青春特权签到暂不处理#action=${action.ifBlank { "UNKNOWN" }} raw=$model")
        }
    }

    private fun markCheckInNotTargetIfMatched(response: JSONObject): Boolean {
        // [LOCAL FEATURE] 非目标用户属于业务终态：写当日跳过标记，不再每轮重复报错。
        if (!isNotTargetUser(response)) return false
        Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_NOT_TARGET)
        MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 0L)
        Log.youthPrivilege("青春特权签到当前账号非目标用户，今日不再尝试#code=${response.optString("resultCode")}")
        return true
    }

    private fun confirmCheckInAfterAction() {
        val confirmation = JSONObject(YouthPrivilegeRpcCall.queryCheckInModel())
        if (!isYouthSuccess(confirmation)) {
            if (markCheckInNotTargetIfMatched(confirmation)) return
            Log.error(TAG, "青春特权签到回查失败:$confirmation")
            return
        }
        val action = confirmation.optJSONObject("studentCheckInInfo")?.optString("action").orEmpty()
        if (action == CHECKED_IN_ACTION) {
            Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_CHECK_IN_DONE)
            MetricStore.put(MetricStore.Keys.YOUTH_CHECK_IN_DONE, 1L)
            Log.youthPrivilege("青春特权签到回查确认完成")
        } else {
            Log.error(TAG, "青春特权签到执行成功但未确认进展#action=${action.ifBlank { "UNKNOWN" }} raw=$confirmation")
        }
    }

    private fun claimForestProps(): Boolean {
        if (Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_FOREST_PROPS_DONE)) {
            MetricStore.put(MetricStore.Keys.YOUTH_FOREST_PROPS_CLAIMED, LEGACY_FOREST_ROUTES.size.toLong())
            return true
        }
        if (ApplicationHookConstants.isOffline()) {
            Log.youthPrivilege("青春特权森林道具[离线模式，本轮跳过]")
            return false
        }
        var allConfirmed = true
        var claimed = 0
        for (route in LEGACY_FOREST_ROUTES) {
            val initialStatus = queryForestTaskStatus(route)
            when (initialStatus) {
                STATUS_RECEIVED -> {
                    claimed++
                    Log.youthPrivilege("青春特权森林道具[${route.displayName}]已领取")
                }
                STATUS_FINISHED -> {
                    val award = JSONObject(
                        AntForestRpcCall.receiveYouthPrivilegeTaskAward(route.source, route.awardTaskType),
                    )
                    if (!isAntiepSuccess(award)) {
                        allConfirmed = false
                        Log.error(TAG, "青春特权森林道具[${route.displayName}]领奖失败:$award")
                        continue
                    }
                    val confirmedStatus = queryForestTaskStatus(route)
                    if (confirmedStatus == STATUS_RECEIVED) {
                        claimed++
                        Log.youthPrivilege("青春特权森林道具[${route.displayName}]回查确认领取")
                    } else {
                        allConfirmed = false
                        Log.error(
                            TAG,
                            "青春特权森林道具[${route.displayName}]处理成功但未确认进展#status=${confirmedStatus.ifBlank { "UNKNOWN" }}",
                        )
                    }
                }

                else -> {
                    allConfirmed = false
                    Log.youthPrivilege(
                        "青春特权森林道具[${route.displayName}]暂不处理#status=${initialStatus.ifBlank { "NOT_FOUND" }}",
                    )
                }
            }
        }
        MetricStore.put(MetricStore.Keys.YOUTH_FOREST_PROPS_CLAIMED, claimed.toLong())
        if (allConfirmed) {
            Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_FOREST_PROPS_DONE)
        }
        return allConfirmed
    }

    private fun queryForestTaskStatus(route: ForestRewardRoute): String {
        val response = JSONObject(AntForestRpcCall.queryYouthPrivilegeTaskList(route.firstTaskType, route.source))
        val payload = response.optJSONObject("resData") ?: response
        if (!isAntiepSuccess(payload)) {
            Log.error(TAG, "青春特权森林道具[${route.displayName}]状态查询失败:$payload")
            return ""
        }
        val task = collectOpenGreenTaskInfos(payload).firstOrNull { taskInfo ->
            taskInfo.optJSONObject("taskBaseInfo")?.optString("taskType") == route.awardTaskType
        } ?: return ""
        return task.optJSONObject("taskBaseInfo")?.optString("taskStatus").orEmpty()
    }

    private fun collectOpenGreenTaskInfos(payload: JSONObject): List<JSONObject> {
        val taskInfos = mutableListOf<JSONObject>()
        fun appendTaskInfoList(taskInfoList: JSONArray?) {
            if (taskInfoList == null) return
            for (index in 0 until taskInfoList.length()) {
                taskInfoList.optJSONObject(index)?.let(taskInfos::add)
            }
        }
        fun appendGroups(groups: JSONArray?) {
            if (groups == null) return
            for (index in 0 until groups.length()) {
                val group = groups.optJSONObject(index) ?: continue
                appendTaskInfoList(group.optJSONArray("taskInfoList"))
            }
        }
        appendTaskInfoList(payload.optJSONArray("taskInfoList"))
        appendGroups(payload.optJSONArray("taskGroupList"))
        appendGroups(payload.optJSONArray("forestTasksNew"))
        payload.optJSONObject("result")?.let { result ->
            appendTaskInfoList(result.optJSONArray("taskInfoList"))
            appendGroups(result.optJSONArray("taskGroupList"))
        }
        return taskInfos
    }

    private fun isYouthSuccess(response: JSONObject): Boolean =
        response.optBoolean("success") && response.optString("resultCode") == SUCCESS

    private fun isAntiepSuccess(response: JSONObject): Boolean =
        response.optBoolean("success") ||
            response.optString("resultCode") == SUCCESS ||
            response.optString("code") == "100000000"

    private fun isNotTargetUser(response: JSONObject): Boolean =
        response.optString("resultCode") == RESULT_NOT_TARGET_USER ||
            (!response.optBoolean("success") &&
                (response.optString("resultMessage").contains("非目标用户") ||
                    response.optString("resultDesc").contains("非目标用户")))

    private fun classifyYouthActionFailure(response: JSONObject): TaskRpcFailureType {
        if (isNotTargetUser(response)) return TaskRpcFailureType.TERMINAL_DONE
        val hasRetryable = response.has("retryable") && !response.isNull("retryable")
        return when {
            hasRetryable && response.optBoolean("retryable") -> TaskRpcFailureType.RETRYABLE_RPC
            hasRetryable && !response.optBoolean("retryable") -> TaskRpcFailureType.NON_RETRYABLE_INVALID
            else -> TaskRpcFailureType.UNKNOWN_NEEDS_REVIEW
        }
    }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

    private inner class YouthTaskFlowAdapter : TaskFlowAdapter {
        private val loggedUnsupportedTaskCodes = mutableSetOf<String>()
        private val loggedNoneTaskCodes = mutableSetOf<String>()
        private var lastTaskTotal: Int? = null
        private var lastTaskDone: Int? = null
        private var lastTaskPending: Int? = null

        override val continueCurrentRoundOnRetryableFailure: Boolean = true
        override val moduleName: String = getName()
        override val flowName: String = "青春特权任务"

        override fun query(): JSONObject = JSONObject(YouthPrivilegeRpcCall.queryTaskModel())

        override fun isQuerySuccess(response: JSONObject): Boolean = isYouthSuccess(response)

        override fun isQueryComplete(response: JSONObject): Boolean {
            val module = response.optJSONObject("studentTaskModule") ?: return false
            val groups = module.optJSONArray("taskGroupList") ?: return false
            val tasks = mutableListOf<JSONObject>()
            for (index in 0 until groups.length()) {
                val list = groups.optJSONObject(index)?.optJSONArray("taskList") ?: return false
                for (taskIndex in 0 until list.length()) {
                    tasks.add(list.optJSONObject(taskIndex) ?: return false)
                }
            }
            module.optJSONObject("checkInRecommendTask")?.let(tasks::add)
            return tasks.all { task ->
                listOf("taskCode", "taskSource", "taskType").all { task.optString(it).isNotBlank() }
            }
        }

        override fun extractItems(response: JSONObject): List<TaskFlowItem> {
            val module = response.optJSONObject("studentTaskModule") ?: JSONObject()
            val rawTasks = linkedMapOf<String, Pair<JSONObject, String>>()
            fun appendTask(task: JSONObject?, groupCode: String = "") {
                val safeTask = task ?: return
                val taskCode = safeTask.optString("taskCode")
                val taskSource = safeTask.optString("taskSource")
                val taskType = safeTask.optString("taskType")
                if (taskCode.isBlank() || taskSource.isBlank() || taskType.isBlank()) {
                    Log.error(TAG, "青春特权任务缺少服务端执行参数:$safeTask")
                    return
                }
                rawTasks.putIfAbsent(taskCode, safeTask to groupCode)
            }
            val groups = module.optJSONArray("taskGroupList")
            if (groups != null) {
                for (groupIndex in 0 until groups.length()) {
                    val group = groups.optJSONObject(groupIndex) ?: continue
                    val taskList = group.optJSONArray("taskList") ?: continue
                    for (taskIndex in 0 until taskList.length()) {
                        val task = taskList.optJSONObject(taskIndex) ?: continue
                        for (key in listOf("currentCount", "totalCount")) {
                            if (!task.has(key) && group.has(key)) task.put(key, group.get(key))
                        }
                        appendTask(task, group.optString("groupCode"))
                    }
                }
            }
            appendTask(module.optJSONObject("checkInRecommendTask"))

            val items = rawTasks.values.map { (task, groupCode) ->
                TaskFlowItem(
                    id = task.optString("taskCode"),
                    sceneCode = groupCode,
                    title = task.optString("taskName").ifBlank { task.optString("taskCode") },
                    status = task.optString("taskStatus"),
                    type = task.optString("taskType"),
                    actionType = task.optString("taskAction"),
                    blacklistKeys = listOf(task.optString("taskCode")),
                    raw = task,
                    progress = task.optString("currentCount"),
                    current = task.optIntOrNull("currentCount"),
                    limit = task.optIntOrNull("totalCount"),
                )
            }.toMutableList()
            response.optJSONObject("feedsTaskVO")?.let { feeds ->
                items.add(TaskFlowItem(
                    id = "DO_FEEDS_TASK", title = "滑动浏览15秒", status = feeds.optString("feedsTaskStatus"),
                    type = "FEEDS", raw = feeds,
                    progress = "${feeds.optString("feedsTaskStatus")}:${response.optString("taskFlowInAmountInfo")}",
                ))
            }
            items.forEach { item ->
                if (item.status == STATUS_NONE && loggedNoneTaskCodes.add(item.id)) {
                    Log.youthPrivilege(
                        "青春特权任务[无可用状态] taskCode=${item.id} taskName=${item.title} " +
                            "taskType=${item.type.ifBlank { "UNKNOWN" }} actionType=${item.actionType.ifBlank { "UNKNOWN" }}",
                    )
                }
            }
            updateTaskMetrics(items)
            return items
        }

        private fun updateTaskMetrics(items: List<TaskFlowItem>) {
            // [LOCAL FEATURE] 统计今日任务总数/完成/待处理，供面板展示。
            var total = 0
            var done = 0
            for (item in items) {
                val skipped = shouldSkip(item) ||
                    (isBlacklisted(item) && mapPhase(item) != TaskFlowPhase.REWARD_READY)
                if (skipped) {
                    if (isUnresolvedWhenSkipped(item, TaskBlacklist.getBlacklist(moduleName))) total++
                    continue
                }
                total++
                if (mapPhase(item) == TaskFlowPhase.TERMINAL) done++
            }
            lastTaskTotal = total
            lastTaskDone = done
            lastTaskPending = (total - done).coerceAtLeast(0)
        }

        fun recordTaskMetrics() {
            val total = lastTaskTotal ?: return
            val done = lastTaskDone ?: return
            val pending = lastTaskPending ?: return
            MetricStore.putAll(
                linkedMapOf(
                    MetricStore.Keys.YOUTH_TASK_TOTAL to total.toLong(),
                    MetricStore.Keys.YOUTH_TASK_DONE to done.toLong(),
                    MetricStore.Keys.YOUTH_TASK_PENDING to pending.toLong(),
                ),
            )
        }

        override fun mapPhase(item: TaskFlowItem): TaskFlowPhase =
            when {
                item.type == "FEEDS" && item.status == "FINISH" -> TaskFlowPhase.TERMINAL
                item.type == "FEEDS" && item.status == STATUS_PROCESSING -> TaskFlowPhase.SIGNUP_COMPLETE
                item.status == STATUS_COMPLETE || item.actionType == ACTION_DO_NOTHING -> TaskFlowPhase.TERMINAL
                // NONE 是服务端给出的“当前无可用状态”，不是未识别值：按业务动作跳过，不再按未知状态告警。
                item.status == STATUS_NONE -> TaskFlowPhase.BUSINESS_ACTION
                item.type != TASK_TYPE_BROWSER -> TaskFlowPhase.UNKNOWN
                item.status == STATUS_PROCESSING || item.actionType == ACTION_COMPLETE -> TaskFlowPhase.SIGNUP_COMPLETE
                item.status == STATUS_TO_APPLY || item.actionType == ACTION_SIGNUP -> TaskFlowPhase.SIGNUP_REQUIRED
                else -> TaskFlowPhase.UNKNOWN
            }

        override fun isPendingActionResolved(
            item: TaskFlowItem,
            action: TaskFlowAction,
            response: JSONObject,
            items: List<TaskFlowItem>,
        ): Boolean {
            if (action != TaskFlowAction.SEND || item.type != TASK_TYPE_BROWSER || item.sceneCode.isBlank()) return false
            val previousCount = item.current ?: return false
            val totalCount = item.limit?.takeIf { it > 0 } ?: return false
            val taskSource = item.raw?.optString("taskSource").orEmpty()
            if (taskSource.isBlank()) return false
            // 换卡后任务编号会变化，以同组同来源的累计进度确认前一张卡。
            return items.any { current ->
                current.sceneCode == item.sceneCode && current.type == item.type &&
                    current.raw?.optString("taskSource") == taskSource && current.limit == totalCount &&
                    current.current?.let { it > previousCount } == true
            }
        }

        override fun isFlowHandledToday(): Boolean =
            Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TASKS_DONE)

        override fun shouldSkip(item: TaskFlowItem): Boolean {
            if (item.type.isBlank() || item.type == TASK_TYPE_BROWSER || item.type == "FEEDS") {
                return false
            }
            if (loggedUnsupportedTaskCodes.add(item.id)) {
                Log.youthPrivilege(
                    "青春特权任务[跳过非浏览任务] taskCode=${item.id} " +
                        "taskType=${item.type} status=${item.status.ifBlank { "UNKNOWN" }}",
                )
            }
            return true
        }

        override fun isUnresolvedWhenSkipped(item: TaskFlowItem, autoBlacklist: Set<String>): Boolean =
            !isBlacklisted(item, autoBlacklist) &&
                item.status != STATUS_COMPLETE && item.actionType != ACTION_DO_NOTHING

        override fun signup(item: TaskFlowItem): TaskFlowActionResult =
            executeTaskAction(item, "taskSignUp") { taskCode, taskSource, taskType ->
                YouthPrivilegeRpcCall.taskSignUp(taskCode, taskSource, taskType)
            }

        override fun send(item: TaskFlowItem): TaskFlowActionResult {
            if (item.type == "FEEDS") {
                val response = JSONObject(YouthPrivilegeRpcCall.triggerFeedsPrize())
                if (!isYouthSuccess(response)) return TaskFlowActionResult.failure(
                    classifyYouthActionFailure(response),
                    code = response.optString("resultCode"),
                    message = response.optString("resultDesc").ifBlank { response.optString("resultMessage") },
                    rpc = "student.triggerPointPrize", raw = response.toString(),
                )
                return TaskFlowActionResult.success(refreshAfterAction = true, progressChanged = false)
            }
            return executeTaskAction(item, "taskComplete") { taskCode, taskSource, taskType ->
                YouthPrivilegeRpcCall.taskComplete(taskCode, taskSource, taskType)
            }
        }

        override fun afterFailure(
            item: TaskFlowItem,
            action: TaskFlowAction,
            result: TaskFlowActionResult,
            decision: TaskFlowDecision,
        ) {
            // [LOCAL FEATURE] 明确非目标的任务当日加入自动黑名单，不再每轮重复报名。
            if (decision == TaskFlowDecision.MARK_HANDLED &&
                result.failureType == TaskRpcFailureType.TERMINAL_DONE &&
                item.id.isNotBlank()
            ) {
                TaskBlacklist.addToBlacklist(moduleName, item.id, item.title)
            }
        }

        private fun executeTaskAction(
            item: TaskFlowItem,
            rpc: String,
            request: (taskCode: String, taskSource: String, taskType: String) -> String,
        ): TaskFlowActionResult {
            val rawTask =
                item.raw
                    ?: return unsupported(
                        item,
                        if (rpc == "taskSignUp") TaskFlowAction.SIGNUP else TaskFlowAction.SEND,
                    )
            val taskCode = rawTask.optString("taskCode")
            val taskSource = rawTask.optString("taskSource")
            val taskType = rawTask.optString("taskType")
            if (taskCode.isBlank() || taskSource.isBlank() || taskType.isBlank()) {
                return unsupported(item, if (rpc == "taskSignUp") TaskFlowAction.SIGNUP else TaskFlowAction.SEND)
            }
            val response = JSONObject(request(taskCode, taskSource, taskType))
            if (isYouthSuccess(response)) {
                // 动作成功仅说明服务端接受请求，TaskFlow 必须回查服务端状态。
                return TaskFlowActionResult.success(
                    refreshAfterAction = true,
                    progressChanged = false,
                )
            }
            val hasRetryable = response.has("retryable") && !response.isNull("retryable")
            val failureType =
                when {
                    isNotTargetUser(response) -> TaskRpcFailureType.TERMINAL_DONE
                    hasRetryable && response.optBoolean("retryable") -> TaskRpcFailureType.RETRYABLE_RPC
                    hasRetryable && !response.optBoolean("retryable") -> TaskRpcFailureType.NON_RETRYABLE_INVALID
                    else -> TaskRpcFailureType.UNKNOWN_NEEDS_REVIEW
                }
            return TaskFlowActionResult.failure(
                failureType = failureType,
                code = response.optString("resultCode"),
                message = response.optString("resultMessage").ifBlank { response.optString("resultDesc") },
                rpc = "YouthPrivilegeRpcCall.$rpc",
                raw = response.toString(),
                detail = "taskCode=$taskCode taskSource=$taskSource taskType=$taskType",
            )
        }

        override fun onAllTasksDone(snapshot: TaskFlowSnapshot) {
            Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TASKS_DONE)
            Log.youthPrivilege("青春特权任务服务端已无待处理项#${snapshot.totalTasks}")
        }

        override fun logInfo(message: String) {
            Log.youthPrivilege(message)
        }

        override fun logError(message: String) {
            Log.error(TAG, message)
        }
    }

    private fun claimTrialPrize() {
        try {
            // [LOCAL FEATURE] 体验金按日保存待确认订单与不重试标记，清理旧日期记录并写入面板指标。
            val store = UserDataStoreManager.getCurrentInstance() ?: return
            // [LOCAL FEATURE] 青春体验金按日发放，当天确认到账后不再查询。
            if (DailyActionGuard.handledToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE)) {
                MetricStore.put(MetricStore.Keys.YOUTH_TRIAL_PRIZE_ORDERS, 1L)
                Log.youthPrivilege("青春体验金今日已确认到账，跳过重复查询")
                return
            }
            if (ApplicationHookConstants.isOffline()) {
                Log.youthPrivilege("青春体验金[离线模式，本轮跳过]")
                return
            }
            val pending = store.getOrCreate<MutableMap<String, String>>("youthTrialPrizePending")
            val period = LocalDate.now(ZoneId.of(YOUTH_ZONE)).toString()
            val stalePeriods = pending.keys.filter { it != period }
            if (stalePeriods.isNotEmpty()) {
                stalePeriods.forEach(pending::remove)
                store.put("youthTrialPrizePending", pending)
            }
            fun queryAwards(month: Boolean): List<JSONObject>? {
                val awards = mutableListOf<JSONObject>()
                val response = JSONObject(YouthPrivilegeRpcCall.queryTrialPrizes(month))
                val list = response.optJSONArray("result")
                if (!response.optBoolean("success") || list == null) {
                    Log.error(TAG, "青春体验金查询失败 month=$month raw=$response")
                    return null
                }
                for (index in 0 until list.length()) list.optJSONObject(index)?.let(awards::add)
                return awards.distinctBy { it.optString("sendOrderId") }
            }
            fun confirmed(award: JSONObject): Boolean =
                award.optString("sendStatus") == "SUCCESS" &&
                    award.optString("sendOrderId").isNotBlank() &&
                    award.optJSONArray("voucherInfo")?.let { vouchers ->
                        (0 until vouchers.length()).any { vouchers.optJSONObject(it)?.optString("voucher_id")?.isNotBlank() == true }
                    } == true
            val beforeDaily = queryAwards(month = false) ?: return
            val beforeMonthly = queryAwards(month = true)
            val expected = pending[period]?.let { JSONArray(it) }
            val expectedIds = (0 until (expected?.length() ?: 0))
                .map { expected!!.getString(it) }.filter { it.isNotBlank() }.distinct()
            if (expectedIds.isNotEmpty()) {
                val confirmedOrders = (beforeDaily + beforeMonthly.orEmpty()).filter(::confirmed)
                val unresolvedIds = expectedIds.filterNot { id -> confirmedOrders.any { it.optString("sendOrderId") == id } }
                if (unresolvedIds.isNotEmpty()) {
                    pending[period] = JSONArray(unresolvedIds).toString()
                    store.put("youthTrialPrizePending", pending)
                    Log.youthPrivilege("青春体验金已有绑定订单待确认，继续回查同订单与券状态#${unresolvedIds.joinToString()}")
                    return
                }
                pending.remove(period)
                store.put("youthTrialPrizePending", pending)
            }
            val received = beforeDaily.filter(::confirmed)
            if (received.isNotEmpty()) {
                pending.remove(period)
                store.put("youthTrialPrizePending", pending)
                MetricStore.put(MetricStore.Keys.YOUTH_TRIAL_PRIZE_ORDERS, received.size.toLong())
                // [LOCAL FEATURE] 当日发放已确认，写当日标记，当天不再重复查询。
                DailyActionGuard.markHandled(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE)
                Log.youthPrivilege("青春体验金当日发放已确认#${received.joinToString { "订单=${it.optString("sendOrderId")} 券状态=${it.optString("finEquityStatus")}" }}")
                return
            }
            if (beforeDaily.isNotEmpty()) {
                MetricStore.put(MetricStore.Keys.YOUTH_TRIAL_PRIZE_ORDERS, 0L)
                Log.youthPrivilege("青春体验金当日已有订单但券状态未确认，保留后续查询")
                return
            }
            if (Status.hasFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_NO_RETRY)) {
                // 服务端已明确不重试或上次触发结果不确定时，今天只保留后续回查，不重复触发领取。
                MetricStore.put(MetricStore.Keys.YOUTH_TRIAL_PRIZE_ORDERS, 0L)
                Log.youthPrivilege("青春体验金今日已标记不重试，保留后续回查")
                return
            }
            pending[period] = "[]"
            store.put("youthTrialPrizePending", pending)
            val response = try {
                JSONObject(YouthPrivilegeRpcCall.triggerTrialPrize())
            } catch (t: Throwable) {
                if (t is CancellationException || t is InterruptedException) throw t
                if (!ApplicationHookConstants.isOffline()) {
                    Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_NO_RETRY)
                    TaskExecutionReport.current()?.recordException()
                }
                Log.printStackTrace(TAG, "青春体验金领取异常，保留后续回查", t)
                return
            }
            val results = response.optJSONArray("result")
            val ids = JSONArray()
            for (index in 0 until (results?.length() ?: 0)) {
                results?.optJSONObject(index)?.optString("sendOrderId")?.takeIf { it.isNotBlank() }?.let(ids::put)
            }
            pending[period] = ids.toString()
            store.put("youthTrialPrizePending", pending)
            if (!response.optBoolean("success")) {
                val retryMessage = if (response.has("needRetry") && !response.isNull("needRetry") && !response.optBoolean("needRetry")) {
                    "服务端标记不重试，本轮仅回查"
                } else {
                    "本轮不重复触发，保留后续查询"
                }
                // 服务端明确标记不重试（如 21005 非目标用户）属于业务状态，降级为业务日志并记当日不重试。
                val noRetry = response.has("needRetry") && !response.isNull("needRetry") && !response.optBoolean("needRetry")
                if (noRetry) {
                    Status.setFlagToday(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_NO_RETRY)
                    Log.youthPrivilege("青春体验金暂不可领[$retryMessage] code=${response.optString("resultCode")}")
                } else {
                    Log.error(
                        TAG,
                        "青春体验金领取失败，$retryMessage code=${response.optString("resultCode")} needRetry=${response.opt("needRetry")} raw=${response.toString().take(MAX_LOG_JSON_LENGTH)}",
                    )
                }
            }
            val afterDaily = queryAwards(month = false)
            val afterMonthly = queryAwards(month = true)
            val confirmedDaily = afterDaily?.filter(::confirmed).orEmpty()
            val confirmedOrders = confirmedDaily + afterMonthly?.filter(::confirmed).orEmpty()
            val orderIds = (0 until ids.length()).map { ids.getString(it) }.distinct()
            val unresolvedIds = orderIds.filterNot { id -> confirmedOrders.any { it.optString("sendOrderId") == id } }
            if ((orderIds.isNotEmpty() && unresolvedIds.isEmpty()) ||
                (orderIds.isEmpty() && confirmedDaily.isNotEmpty())
            ) {
                pending.remove(period)
                store.put("youthTrialPrizePending", pending)
            } else if (unresolvedIds.isNotEmpty()) {
                pending[period] = JSONArray(unresolvedIds).toString()
                store.put("youthTrialPrizePending", pending)
                Log.youthPrivilege("青春体验金绑定订单尚未全部确认#${unresolvedIds.joinToString()}")
            }
            MetricStore.put(MetricStore.Keys.YOUTH_TRIAL_PRIZE_ORDERS, confirmedDaily.size.toLong())
            if (confirmedDaily.isNotEmpty()) {
                // [LOCAL FEATURE] 触发后确认到账，写当日标记，当天不再重复查询。
                DailyActionGuard.markHandled(StatusFlags.FLAG_YOUTH_PRIVILEGE_TRIAL_PRIZE_DONE)
                Log.youthPrivilege("青春体验金当日发放确认#${confirmedDaily.joinToString { "订单=${it.optString("sendOrderId")} 金额=${it.optString("amount")} 券状态=${it.optString("finEquityStatus")}" }}")
            } else {
                Log.youthPrivilege("青春体验金当日到账未确认，月奖励不代替日奖励，保留后续查询")
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            throw t
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "青春体验金处理异常", t)
            if (!ApplicationHookConstants.isOffline()) TaskExecutionReport.current()?.recordException()
        }
    }

    private inner class MonthlyPrivilegeAdapter : TaskFlowAdapter {
        private var lastTotal: Int? = null
        private var lastAvailable: Int? = null
        private var lastReceived: Int? = null

        override val moduleName: String = getName()
        override val flowName: String = "青春每月理财福利"
        override fun query(): JSONObject = JSONObject(YouthPrivilegeRpcCall.queryYouth100())
        override fun isQuerySuccess(response: JSONObject): Boolean = isYouthSuccess(response)
        override fun extractItems(response: JSONObject): List<TaskFlowItem> {
            val items = mutableListOf<TaskFlowItem>()
            val feeds = response.optJSONArray("feeds") ?: return items
            for (feedIndex in 0 until feeds.length()) {
                val modules = feeds.optJSONObject(feedIndex)?.optJSONArray("modules") ?: continue
                for (moduleIndex in 0 until modules.length()) {
                    val module = modules.optJSONObject(moduleIndex) ?: continue
                    val moduleId = module.optString("moduleId")
                    if (moduleId != "FIN_MONTHLY") continue
                    val entries = module.optJSONArray("items") ?: continue
                    for (index in 0 until entries.length()) {
                        val entry = entries.optJSONObject(index) ?: continue
                        val id = entry.optString("privilegeId")
                        if (id.isBlank()) continue
                        val status = entry.optString("cardStatus")
                        items.add(TaskFlowItem(id = id, title = entry.optString("title", id), status = status,
                            sceneCode = moduleId, actionType = entry.optJSONObject("actionButton")?.optString("actionType").orEmpty(), raw = entry))
                    }
                }
            }
            lastTotal = items.size
            lastAvailable = items.count { it.status == "AVAILABLE" && it.actionType == "CLAIM" }
            lastReceived = items.count { it.status == STATUS_RECEIVED }
            return items
        }
        fun recordMetrics() {
            val total = lastTotal ?: return
            MetricStore.putAll(
                linkedMapOf(
                    MetricStore.Keys.YOUTH_MONTHLY_TOTAL to total.toLong(),
                    MetricStore.Keys.YOUTH_MONTHLY_AVAILABLE to (lastAvailable ?: 0).toLong(),
                    MetricStore.Keys.YOUTH_MONTHLY_RECEIVED to (lastReceived ?: 0).toLong(),
                ),
            )
        }
        override fun mapPhase(item: TaskFlowItem): TaskFlowPhase = when {
            item.status == "COOLDOWN" || item.status == STATUS_RECEIVED -> TaskFlowPhase.TERMINAL
            item.status == "AVAILABLE" && item.actionType == "CLAIM" -> TaskFlowPhase.REWARD_READY
            else -> TaskFlowPhase.UNKNOWN
        }
        override fun receive(item: TaskFlowItem): TaskFlowActionResult {
            val response = JSONObject(YouthPrivilegeRpcCall.receiveMonthlyPrivilege(item.id, item.sceneCode))
            if (!isYouthSuccess(response)) return TaskFlowActionResult.failure(
                classifyYouthActionFailure(response), code = response.optString("resultCode"),
                message = response.optString("resultMessage").ifBlank { response.optString("resultDesc") },
                rpc = "youth100.privilege.receive", raw = response.toString(),
            )
            return TaskFlowActionResult.success(refreshAfterAction = true, progressChanged = false)
        }
        override fun afterSuccess(item: TaskFlowItem, action: TaskFlowAction, result: TaskFlowActionResult) {
            if (action == TaskFlowAction.RECEIVE) {
                MetricStore.add(MetricStore.Keys.YOUTH_MONTHLY_CLAIMED_TODAY, 1L)
            }
        }
        override fun afterFailure(
            item: TaskFlowItem,
            action: TaskFlowAction,
            result: TaskFlowActionResult,
            decision: TaskFlowDecision,
        ) {
            if (decision == TaskFlowDecision.MARK_HANDLED &&
                result.failureType == TaskRpcFailureType.TERMINAL_DONE &&
                item.id.isNotBlank()
            ) {
                TaskBlacklist.addToBlacklist(moduleName, item.id, item.title)
            }
        }
        override fun logInfo(message: String) { Log.youthPrivilege(message) }
        override fun logError(message: String) { Log.error(TAG, message) }
    }

    private fun unsupported(
        item: TaskFlowItem,
        action: TaskFlowAction,
    ): TaskFlowActionResult =
        TaskFlowActionResult.failure(
            TaskRpcFailureType.UNKNOWN_NEEDS_REVIEW,
            message = "缺少${action.logName}任务参数",
            rpc = "YouthPrivilegeRpcCall.${action.logName}",
            detail = "taskCode=${item.id} status=${item.status}",
        )

}
