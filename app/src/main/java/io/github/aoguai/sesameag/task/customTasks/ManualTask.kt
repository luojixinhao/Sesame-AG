package io.github.aoguai.sesameag.task.customTasks

import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.state.MetricStore
import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.model.Model
import io.github.aoguai.sesameag.task.EcoProtection.EcoProtection
import io.github.aoguai.sesameag.task.ModelTask
import io.github.aoguai.sesameag.task.TaskExecutionOutcome
import io.github.aoguai.sesameag.task.TaskExecutionReport
import io.github.aoguai.sesameag.task.antCooperate.AntCooperate
import io.github.aoguai.sesameag.task.antDodo.AntDodo
import io.github.aoguai.sesameag.task.antFarm.AntFarm
import io.github.aoguai.sesameag.task.antForest.AntForest
import io.github.aoguai.sesameag.task.antForestPatrol.AntForestPatrol
import io.github.aoguai.sesameag.task.antMember.AntMember
import io.github.aoguai.sesameag.task.antOcean.AntOcean
import io.github.aoguai.sesameag.task.antOrchard.AntOrchard
import io.github.aoguai.sesameag.task.goldenBean.GoldenBeanTreasure
import io.github.aoguai.sesameag.task.antSesameCredit.AntSesameCredit
import io.github.aoguai.sesameag.task.antSports.AntSports
import io.github.aoguai.sesameag.task.antStall.AntStall
import io.github.aoguai.sesameag.task.greenFinance.GreenFinance
import io.github.aoguai.sesameag.task.myBankWelfare.MyBankWelfare
import io.github.aoguai.sesameag.task.reserve.Reserve
import io.github.aoguai.sesameag.task.youthPrivilege.YouthPrivilege
import io.github.aoguai.sesameag.util.GlobalThreadPools
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.WorkflowRootGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手动任务执行器
 */
object ManualTask {
    private const val TAG = "ManualTask"

    /**
     * 手动任务流总开关
     */
    @Volatile
    var isManualEnabled = true

    private val manualRunning = AtomicBoolean(false)

    /**
     * 标记手动任务是否正在运行，用于与自动任务互斥
     */
    val isManualRunning: Boolean
        get() = manualRunning.get()

    /**
     * 为 Java 提供的非 suspend 启动接口
     */
    @JvmStatic
    @JvmOverloads
    fun runSingle(task: CustomTask, extraParams: Map<String, Any> = emptyMap()) {
        GlobalThreadPools.execute {
            run(listOf(task), extraParams)
        }
    }

    /**
     * 顺序执行选中的手动任务
     */
    suspend fun run(tasks: List<CustomTask>, extraParams: Map<String, Any> = emptyMap()) {
        if (!isManualEnabled) {
            Log.record(TAG, "⚠️ 手动任务流总开关已关闭，无法执行")
            return
        }

        if (tasks.isEmpty()) {
            Log.record(TAG, "⚠️ 未选中任何子任务")
            return
        }

        if (!WorkflowRootGuard.hasRoot(forceRefresh = true, reason = "manual_task_run")) {
            Log.record(TAG, "⛔ 未检测到可用执行权限，手动任务不会执行")
            return
        }
        if (!Config.isLegalAcceptedForCurrentVersion() || !WorkflowRootGuard.isExecutionAllowed()) {
            Log.record(TAG, "⛔ 必需权限或使用协议未就绪，手动任务不会执行")
            return
        }

        if (!manualRunning.compareAndSet(false, true)) {
            Log.record(TAG, "⚠️ 手动任务已在运行中，请勿重复启动")
            return
        }

        try {
            withContext(Dispatchers.IO) {
                var successCount = 0
                var failCount = 0
                Log.record(TAG, "🚀 开始执行手动任务序列...")

                for (task in tasks) {
                    if (!WorkflowRootGuard.isExecutionAllowed()) {
                        Log.record(TAG, "必需权限或使用协议未就绪，已停止后续手动任务")
                        break
                    }
                    Log.record(TAG, "⏳ 正在执行: ${task.displayName}...")
                    val startedAtMs = System.currentTimeMillis()
                    val success = try {
                        executeTask(task, extraParams)
                    } catch (e: CancellationException) {
                        Log.record(TAG, "⏹️ 手动任务 ${task.displayName} 已取消")
                        throw e
                    } catch (t: Throwable) {
                        Log.record(TAG, "❌ 执行 ${task.displayName} 出错: ${t.message}")
                        Log.printStackTrace(t)
                        false
                    }
                    val durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                    recordMetrics(task, success)
                    if (success) {
                        successCount++
                        Log.record(TAG, "✅ ${task.displayName} 完成 (${durationMs}ms)")
                    } else {
                        failCount++
                        Log.record(TAG, "❌ ${task.displayName} 未完成 (${durationMs}ms)")
                    }
                }

                val summary = if (failCount == 0) {
                    "✅ 手动任务执行完毕：成功 $successCount / 失败 0"
                } else {
                    "⚠️ 手动任务执行完毕：成功 $successCount / 失败 $failCount"
                }
                Log.record(TAG, summary)
            }
        } finally {
            manualRunning.set(false)
        }
    }

    private suspend fun executeTask(task: CustomTask, extraParams: Map<String, Any>): Boolean {
        return when (task) {
            // 森林类任务
            CustomTask.FOREST_WHACK_MOLE -> {
                val instance = getForestInstance()
                if (instance != null) {
                    instance.manualWhackMole()
                } else {
                    Log.record(TAG, "❌ 无法加载森林模块")
                    false
                }
            }

            CustomTask.FOREST_ENERGY_RAIN -> {
                val instance = getForestInstance()
                if (instance != null) {
                    val exchange = extraParams["exchangeEnergyRainCard"] as? Boolean ?: false
                    instance.manualUseEnergyRain(exchange)
                } else {
                    Log.record(TAG, "❌ 无法加载森林模块")
                    false
                }
            }

            // 庄园类任务
            CustomTask.FARM_SEND_BACK_ANIMAL -> {
                val instance = getFarmInstance()
                if (instance != null) {
                    instance.manualSendBackAnimal()
                } else {
                    Log.record(TAG, "❌ 无法加载庄园模块")
                    false
                }
            }

            CustomTask.FARM_GAME_LOGIC -> {
                val instance = getFarmInstance()
                if (instance != null) {
                    instance.manualFarmGameLogic()
                } else {
                    Log.record(TAG, "❌ 无法加载庄园模块")
                    false
                }
            }

            CustomTask.FARM_CHOUCHOULE -> {
                val instance = getFarmInstance()
                if (instance != null) {
                    instance.manualChouChouLeLogic()
                } else {
                    Log.record(TAG, "❌ 无法加载庄园模块")
                    false
                }
            }

            CustomTask.FARM_SPECIAL_FOOD -> {
                val count = extraParams["specialFoodCount"] as? Int ?: 0
                val instance = getFarmInstance()
                if (instance != null) {
                    instance.manualUseSpecialFood(count)
                } else {
                    Log.record(TAG, "❌ 无法加载庄园模块")
                    false
                }
            }

            CustomTask.FARM_USE_TOOL -> {
                val toolType = extraParams["toolType"] as? String ?: ""
                val toolCount = extraParams["toolCount"] as? Int ?: 1
                val instance = getFarmInstance()
                if (instance != null) {
                    instance.manualUseFarmTool(toolType, toolCount)
                } else {
                    Log.record(TAG, "❌ 无法加载庄园模块")
                    false
                }
            }

            // 任务模块整体手动触发：跳过自动调度门控，但保留任务生命周期管理
            CustomTask.ANT_FOREST -> runModuleTask(AntForest::class.java)
            CustomTask.ANT_FOREST_PATROL -> runModuleTask(AntForestPatrol::class.java)
            CustomTask.ANT_FARM -> runModuleTask(AntFarm::class.java)
            CustomTask.ANT_OCEAN -> runModuleTask(AntOcean::class.java)
            CustomTask.ANT_STALL -> runModuleTask(AntStall::class.java)
            CustomTask.ANT_DODO -> runModuleTask(AntDodo::class.java)
            CustomTask.ANT_COOPERATE -> runModuleTask(AntCooperate::class.java)
            CustomTask.ANT_MEMBER -> runModuleTask(AntMember::class.java)
            CustomTask.ANT_SESAME_CREDIT -> runModuleTask(AntSesameCredit::class.java)
            CustomTask.ANT_ORCHARD -> runModuleTask(AntOrchard::class.java)
            CustomTask.GOLDEN_BEAN_TREASURE -> runModuleTask(GoldenBeanTreasure::class.java)
            CustomTask.ANT_SPORTS -> runModuleTask(AntSports::class.java)
            CustomTask.YOUTH_PRIVILEGE -> runModuleTask(YouthPrivilege::class.java)
            CustomTask.ECO_PROTECTION -> runModuleTask(EcoProtection::class.java)
            CustomTask.GREEN_FINANCE -> runModuleTask(GreenFinance::class.java)
            CustomTask.MY_BANK_WELFARE -> runModuleTask(MyBankWelfare::class.java)
            CustomTask.RESERVE -> runModuleTask(Reserve::class.java)
        }
    }

    private fun recordMetrics(task: CustomTask, success: Boolean) {
        recordModelItemOutcome(task, success)
        runCatching {
            MetricStore.add(MetricStore.Keys.MANUAL_RUNS_TODAY, 1L)
            MetricStore.add(
                if (success) MetricStore.Keys.MANUAL_SUCCESS_TODAY else MetricStore.Keys.MANUAL_FAIL_TODAY,
                1L,
            )
            subtaskMetricKey(task)?.let { MetricStore.add(it, 1L) }
        }.onFailure { Log.error(TAG, "记录手动任务指标失败: ${it.message}") }
    }

    /** 模型式手动任务（ManualTaskModel）按子任务回写小项结果，避免失败项在面板被误标完成。 */
    private fun recordModelItemOutcome(task: CustomTask, success: Boolean) {
        val report = TaskExecutionReport.current() ?: return
        val outcome = if (success) TaskExecutionOutcome.SUCCESS else TaskExecutionOutcome.FAILED
        modelItemFields(task).forEach { field ->
            report.recordItemOutcome(ItemKey("ManualTaskModel", field), outcome)
        }
    }

    private fun modelItemFields(task: CustomTask): List<String> = when (task) {
        CustomTask.FOREST_WHACK_MOLE -> listOf("forestWhackMole")
        CustomTask.FOREST_ENERGY_RAIN -> listOf("forestEnergyRain", "exchangeEnergyRainCard")
        CustomTask.FARM_SEND_BACK_ANIMAL -> listOf("farmSendBackAnimal")
        CustomTask.FARM_GAME_LOGIC -> listOf("farmGameLogic")
        CustomTask.FARM_CHOUCHOULE -> listOf("farmChouChouLe")
        else -> emptyList()
    }

    private fun subtaskMetricKey(task: CustomTask): String? = when (task) {
        CustomTask.FOREST_WHACK_MOLE -> MetricStore.Keys.MANUAL_FOREST_WHACK_MOLE_TODAY
        CustomTask.FOREST_ENERGY_RAIN -> MetricStore.Keys.MANUAL_FOREST_ENERGY_RAIN_TODAY
        CustomTask.FARM_SEND_BACK_ANIMAL -> MetricStore.Keys.MANUAL_FARM_SEND_BACK_ANIMAL_TODAY
        CustomTask.FARM_GAME_LOGIC -> MetricStore.Keys.MANUAL_FARM_GAME_LOGIC_TODAY
        CustomTask.FARM_CHOUCHOULE -> MetricStore.Keys.MANUAL_FARM_CHOUCHOULE_TODAY
        CustomTask.FARM_SPECIAL_FOOD -> MetricStore.Keys.MANUAL_FARM_SPECIAL_FOOD_TODAY
        CustomTask.FARM_USE_TOOL -> MetricStore.Keys.MANUAL_FARM_USE_TOOL_TODAY
        else -> null
    }

    /**
     * 按需获取并确保蚂蚁森林实例已加载（配置重载后旧静态实例不再复用）
     */
    private fun getForestInstance(): AntForest? {
        val current = Model.getModel(AntForest::class.java) ?: return null
        AntForest.instance?.takeIf { it === current }?.let { return it }
        val loader = ApplicationHook.classLoader ?: return null
        Log.record(TAG, "⚙️ 正在按需加载森林模块...")
        current.ensureBooted(loader)
        return AntForest.instance?.takeIf { it === current }
    }

    /**
     * 按需获取并确保蚂蚁庄园实例已加载（配置重载后旧静态实例不再复用）
     */
    private fun getFarmInstance(): AntFarm? {
        val current = Model.getModel(AntFarm::class.java) ?: return null
        AntFarm.instance?.takeIf { it === current }?.let { return it }
        val loader = ApplicationHook.classLoader ?: return null
        Log.record(TAG, "⚙️ 正在按需加载庄园模块...")
        current.ensureBooted(loader)
        return AntFarm.instance?.takeIf { it === current }
    }

    /**
     * 手动触发任务模块整体执行：跳过自动调度门控，但保留任务生命周期和停止语义。
     * 适用于风控后手动重跑单个模块，无需等待自动调度。
     */
    private suspend fun <T : ModelTask> runModuleTask(clazz: Class<T>): Boolean {
        val loader = ApplicationHook.classLoader
        if (loader == null) {
            Log.record(TAG, "❌ 无法加载 ${clazz.simpleName} 模块：ClassLoader 不可用")
            return false
        }

        val instance = Model.getModel(clazz)
        if (instance == null) {
            Log.record(TAG, "❌ 无法加载 ${clazz.simpleName} 模块")
            return false
        }

        instance.ensureBooted(loader)
        val job = instance.startManualTask(rounds = 1)
        if (job == null) {
            Log.record(TAG, "⚠️ ${instance.getName()} 正在运行或等待启动，跳过本次手动执行")
            return false
        }
        return job.await() == TaskExecutionOutcome.SUCCESS
    }
}
