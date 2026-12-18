package io.github.aoguai.sesameag.task.EcoProtection

import android.net.Uri
import io.github.aoguai.sesameag.core.catalog.ItemKey
import io.github.aoguai.sesameag.core.guard.ItemContext
import io.github.aoguai.sesameag.core.state.MetricStore
import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.data.Status.Companion.ancientTreeToday
import io.github.aoguai.sesameag.data.Status.Companion.canAncientTreeToday
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.entity.AreaCode
import io.github.aoguai.sesameag.model.ModelFields
import io.github.aoguai.sesameag.model.ModelGroup
import io.github.aoguai.sesameag.model.withDesc
import io.github.aoguai.sesameag.model.modelFieldExt.BooleanModelField
import io.github.aoguai.sesameag.model.modelFieldExt.IntegerModelField
import io.github.aoguai.sesameag.model.modelFieldExt.SelectModelField
import io.github.aoguai.sesameag.task.ModelTask
import io.github.aoguai.sesameag.task.TaskCommon
import io.github.aoguai.sesameag.task.TaskExecutionOutcome
import io.github.aoguai.sesameag.task.TaskExecutionReport
import io.github.aoguai.sesameag.task.reserve.ReserveRpcCall
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.ResChecker
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.Calendar

class EcoProtection : ModelTask() {
    override fun getName(): String? {
        return "生态保护"
    }

    override fun getGroup(): ModelGroup {
        return ModelGroup.FOREST
    }

    override fun getIcon(): String {
        return "EcoProtection.png"
    }

    private var ancientTreeOnlyWeek: BooleanModelField? = null
    private var ancientTreeCityCodeList: SelectModelField? = null
    private var marathonEnergyLimit: IntegerModelField? = null
    override fun getFields(): ModelFields {
        val modelFields = ModelFields()
        modelFields.addField(
            BooleanModelField("ancientTreeOnlyWeek", "古树保护 | 仅周一三五", false).withDesc(
                "开启后在周一、周三、周五执行古树保护；关闭后早上 8 点后每天都会尝试执行。"
            ).also { ancientTreeOnlyWeek = it }
        )
        modelFields.addField(
            SelectModelField(
                "ancientTreeCityCodeList",
                "古树保护 | 城市区划",
                LinkedHashSet<String?>()
            ) { AreaCode.getList() }.withDesc(
                "选择需要自动保护古树的城市区划代码；只会处理列表中的城市，留空时不会执行古树保护。"
            ).also { ancientTreeCityCodeList = it })
        modelFields.addField(
            IntegerModelField("marathonEnergyLimit", "马拉松证书 | 单项能量上限（g）", 0)
                .withDesc("0 关闭；仅按活动实际成本领取首张证书，已有证书不追加助力。成本超过上限时不兑换。")
                .also { marathonEnergyLimit = it }
        )
        return modelFields
    }

    override fun check(): Boolean {
        if (!super.check()) return false
        val marathonLimit = marathonEnergyLimit?.value ?: 0
        if (marathonLimit > 0) return true

        if (!TaskCommon.IS_AFTER_8AM) {
            return false
        }
        val cityCodes = ancientTreeCityCodeList?.value?.filterNotNull().orEmpty()
        if (cityCodes.isEmpty()) {
            return false
        }
        if (ancientTreeOnlyWeek?.value == true) {
            val dayOfWeek = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
            return dayOfWeek == Calendar.MONDAY ||
                dayOfWeek == Calendar.WEDNESDAY ||
                dayOfWeek == Calendar.FRIDAY
        }
        return true
    }

    override suspend fun runSuspend() {
        try {
            Log.forest("开始执行${getName() ?: ""}")
            val cityCodes = ancientTreeCityCodeList?.value?.filterNotNull()?.toMutableList() ?: mutableListOf()
            val day = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
            val ancientTreeScheduled = TaskCommon.IS_AFTER_8AM && cityCodes.isNotEmpty() &&
                (ancientTreeOnlyWeek?.value != true ||
                    day == Calendar.MONDAY || day == Calendar.WEDNESDAY || day == Calendar.FRIDAY)
            if (!ancientTreeScheduled) {
                reportItemOutcome(ANCIENT_TREE_LIST_KEY, TaskExecutionOutcome.SKIPPED)
                reportItemOutcome(ANCIENT_TREE_SWITCH_KEY, TaskExecutionOutcome.SKIPPED)
            } else if (Status.hasFlagToday(StatusFlags.FLAG_ECOPROTECTION_ANCIENT_TREE_DONE)) {
                reportItemOutcome(ANCIENT_TREE_LIST_KEY, TaskExecutionOutcome.SUCCESS)
                reportItemOutcome(ANCIENT_TREE_SWITCH_KEY, TaskExecutionOutcome.SUCCESS)
                Log.forest("古树保护今日已完成，跳过重复查询")
            } else {
                val ok = ancientTree(cityCodes)
                val outcome = if (ok) TaskExecutionOutcome.SUCCESS else TaskExecutionOutcome.FAILED
                reportItemOutcome(ANCIENT_TREE_LIST_KEY, outcome)
                reportItemOutcome(ANCIENT_TREE_SWITCH_KEY, outcome)
            }
            val marathonLimit = marathonEnergyLimit?.value ?: 0
            if (marathonLimit > 0) {
                if (Status.hasFlagToday(StatusFlags.FLAG_ECOPROTECTION_MARATHON_DONE)) {
                    reportItemOutcome(MARATHON_KEY, TaskExecutionOutcome.SUCCESS)
                    Log.forest("马拉松证书今日已完成，跳过重复查询")
                } else {
                    val ok = collectMarathonCertificates(marathonLimit)
                    reportItemOutcome(MARATHON_KEY, if (ok) TaskExecutionOutcome.SUCCESS else TaskExecutionOutcome.FAILED)
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException || t is InterruptedException) throw t
            reportItemOutcome(ANCIENT_TREE_LIST_KEY, TaskExecutionOutcome.FAILED)
            reportItemOutcome(ANCIENT_TREE_SWITCH_KEY, TaskExecutionOutcome.FAILED)
            reportItemOutcome(MARATHON_KEY, TaskExecutionOutcome.FAILED)
            TaskExecutionReport.current()?.recordException()
            Log.printStackTrace(TAG, "start.run err:", t)
        } finally {
            Log.forest("结束执行${getName() ?: ""}")
        }
    }

    companion object {
        private val TAG: String = EcoProtection::class.java.getSimpleName()
        private val ANCIENT_TREE_SWITCH_KEY = ItemKey("EcoProtection", "ancientTreeOnlyWeek")
        private val ANCIENT_TREE_LIST_KEY = ItemKey("EcoProtection", "ancientTreeCityCodeList")
        private val MARATHON_KEY = ItemKey("EcoProtection", "marathonEnergyLimit")

        private fun reportItemOutcome(
            key: ItemKey,
            outcome: TaskExecutionOutcome,
        ) {
            TaskExecutionReport.current()?.recordItemOutcome(key, outcome)
        }

        private fun collectMarathonCertificates(energyLimit: Int): Boolean =
            ItemContext.with(MARATHON_KEY) {
                try {
                    val catalogRaw = JSONObject(ReserveRpcCall.queryTreeItemsForExchange("AVAILABLE", "special"))
                    val catalog = catalogRaw.optJSONObject("resData") ?: catalogRaw
                    if (!ResChecker.checkRes(TAG, catalog)) {
                        Log.error(TAG, "马拉松活动目录查询失败 raw=$catalogRaw")
                        return@with false
                    }
                    val items = catalog.optJSONArray("treeItems")
                    if (items == null) {
                        Log.error(TAG, "马拉松活动目录缺少treeItems raw=$catalog")
                        return@with false
                    }
                    val activities = linkedSetOf<String>()
                    var allSucceeded = true
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        val extend = item.optJSONObject("extendInfo") ?: continue
                        if (extend.optString("activityType") != "marathon") continue
                        val actionUrl = extend.optString("actionUrl")
                        if (actionUrl.isBlank()) {
                            Log.error(TAG, "马拉松活动链接为空 raw=$extend")
                            continue
                        }
                        val link = Uri.parse(actionUrl)
                        val activityId = link.getQueryParameter("activityId")
                            ?: link.getQueryParameter("url")?.let { Uri.parse(it).getQueryParameter("activityId") }
                        if (activityId.isNullOrBlank()) {
                            Log.error(TAG, "马拉松活动链接缺少activityId raw=$extend")
                            continue
                        }
                        if (!activities.add(activityId)) continue
                        val activityName = extend.optString("activityName").ifBlank { activityId }
                        try {
                            val query = JSONObject().put("donateQueryActionParam", "marathonWater")
                            val home = JSONObject(EcoProtectionRpcCall.doRubickActivity("marathonHome", activityId, query))
                            if (!ResChecker.checkRes(TAG, home)) {
                                Log.error(TAG, "马拉松活动查询失败 activityId=$activityId raw=$home")
                                allSucceeded = false
                                continue
                            }
                            val data = home.optJSONObject("resultData")
                            if (data == null) {
                                Log.error(TAG, "马拉松活动查询缺少resultData activityId=$activityId raw=$home")
                                allSucceeded = false
                                continue
                            }
                            if (data.optBoolean("certLockStatus")) continue
                            val donateConfig = data.optJSONObject("donateConfigVO")
                            val cost = donateConfig?.optInt("donateNum", 0) ?: 0
                            val balance = data.optInt("currentEnergy", -1)
                            if (cost <= 0 || balance < 0) {
                                Log.error(TAG, "马拉松证书成本或余额无效 activityId=$activityId raw=$data")
                                allSucceeded = false
                                continue
                            }
                            if (cost > energyLimit || balance < cost) {
                                Log.forest("马拉松证书🏅[$activityName]成本${cost}g，超过预算或余额不足")
                                continue
                            }
                            val before = data.optJSONObject("activityCertVO")?.optInt("energy", 0) ?: 0
                            val exchange = JSONObject(
                                EcoProtectionRpcCall.doRubickActivity(
                                    "marathonWater", activityId, JSONObject().put("donateNum", cost).put("incrNum", cost),
                                )
                            )
                            if (!ResChecker.checkRes(TAG, exchange)) {
                                Log.error(TAG, "马拉松证书申请返回失败 activityId=$activityId raw=$exchange")
                                allSucceeded = false
                                continue
                            }
                            val refreshed = JSONObject(EcoProtectionRpcCall.doRubickActivity("marathonHome", activityId, query))
                            if (!ResChecker.checkRes(TAG, refreshed)) {
                                Log.error(TAG, "马拉松证书回查失败 activityId=$activityId raw=$refreshed")
                                allSucceeded = false
                                continue
                            }
                            val after = refreshed.optJSONObject("resultData")
                            val certificate = after?.optJSONObject("activityCertVO")
                            if (after != null && after.optBoolean("certLockStatus") &&
                                certificate != null && certificate.optInt("energy", -1) >= before + cost
                            ) {
                                MetricStore.add(MetricStore.Keys.ECO_PROTECTION_MARATHON_CERT_TODAY, 1L)
                                MetricStore.add(MetricStore.Keys.ECO_PROTECTION_MARATHON_ENERGY_TODAY, cost.toLong())
                                Log.forest("马拉松证书🏅[${certificate.optString("name", activityName)}]已确认，消耗${cost}g")
                            } else {
                                Log.error(TAG, "马拉松证书状态未确认 activityId=$activityId raw=$refreshed")
                                allSucceeded = false
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException || t is InterruptedException) throw t
                            allSucceeded = false
                            Log.printStackTrace(TAG, "马拉松活动处理异常 activityId=$activityId", t)
                        }
                    }
                    if (allSucceeded) {
                        Status.setFlagToday(StatusFlags.FLAG_ECOPROTECTION_MARATHON_DONE)
                    }
                    allSucceeded
                } catch (t: Throwable) {
                    if (t is CancellationException || t is InterruptedException) throw t
                    Log.printStackTrace(TAG, "马拉松证书处理异常", t)
                    false
                }
            }

        private fun ancientTree(cityCodes: MutableCollection<String>): Boolean {
            var allSucceeded = true
            val configured = cityCodes.toSet()
            for (cityCode in cityCodes) {
                if (!canAncientTreeToday(cityCode)) continue
                try {
                    if (!ancientTreeProtect(cityCode)) allSucceeded = false
                } catch (th: Throwable) {
                    if (th is CancellationException || th is InterruptedException) throw th
                    allSucceeded = false
                    Log.printStackTrace(TAG, "ancientTree err:", th)
                }
            }
            if (allSucceeded && configured.isNotEmpty() && configured.all { !canAncientTreeToday(it) }) {
                Status.setFlagToday(StatusFlags.FLAG_ECOPROTECTION_ANCIENT_TREE_DONE)
            }
            return allSucceeded
        }

        private fun ancientTreeProtect(cityCode: String): Boolean =
            ItemContext.with(ANCIENT_TREE_LIST_KEY) {
                try {
                    val jo = JSONObject(EcoProtectionRpcCall.homePage(cityCode))
                    if (!ResChecker.checkRes(TAG, jo)) return@with false
                    val data = jo.optJSONObject("data") ?: return@with false
                    val districtBriefInfoList = data.optJSONArray("districtBriefInfoList") ?: return@with false
                    var allDistrictsSucceeded = true
                    for (i in 0 until districtBriefInfoList.length()) {
                        val districtBriefInfo = districtBriefInfoList.optJSONObject(i) ?: continue
                        val userCanProtectTreeNum = districtBriefInfo.optInt("userCanProtectTreeNum", 0)
                        if (userCanProtectTreeNum < 1) continue
                        val districtCode = districtBriefInfo.optJSONObject("districtInfo")
                            ?.optString("districtCode").orEmpty()
                        if (districtCode.isBlank()) continue
                        if (!districtDetail(districtCode, cityCode)) allDistrictsSucceeded = false
                    }
                    if (allDistrictsSucceeded) {
                        ancientTreeToday(cityCode)
                        true
                    } else {
                        false
                    }
                } catch (th: Throwable) {
                    if (th is CancellationException || th is InterruptedException) throw th
                    Log.printStackTrace(TAG, "ancientTreeProtect err:", th)
                    false
                }
            }

        private fun districtDetail(
            districtCode: String,
            cityCode: String,
        ): Boolean {
            return try {
                val jo = JSONObject(EcoProtectionRpcCall.districtDetail(districtCode))
                if (!ResChecker.checkRes(TAG, jo)) return false
                val data = jo.optJSONObject("data") ?: return false
                val ancientTreeList = data.optJSONArray("ancientTreeList") ?: return true
                val districtInfo = data.optJSONObject("districtInfo")
                val defaultCityCode = districtInfo?.optString("cityCode").orEmpty().ifBlank { cityCode }
                val cityName = districtInfo?.optString("cityName").orEmpty()
                val districtName = districtInfo?.optString("districtName").orEmpty()
                var allSucceeded = true
                for (i in 0 until ancientTreeList.length()) {
                    val ancientTreeItem = ancientTreeList.optJSONObject(i) ?: continue
                    if (ancientTreeItem.optBoolean("hasProtected")) continue
                    val ancientTreeControlInfo = ancientTreeItem.optJSONObject("ancientTreeControlInfo") ?: continue
                    val quota = ancientTreeControlInfo.optInt("quota", 0)
                    val useQuota = ancientTreeControlInfo.optInt("useQuota", 0)
                    if (quota <= useQuota) continue
                    val itemId = ancientTreeItem.optString("projectId")
                    if (itemId.isBlank()) continue
                    val ancientTreeDetail = JSONObject(EcoProtectionRpcCall.projectDetail(itemId, defaultCityCode))
                    if (!ResChecker.checkRes(TAG, ancientTreeDetail)) {
                        allSucceeded = false
                        continue
                    }
                    val detailData = ancientTreeDetail.optJSONObject("data")
                    if (detailData == null) {
                        allSucceeded = false
                        continue
                    }
                    if (!detailData.optBoolean("canProtect")) continue
                    val currentEnergy = detailData.optInt("currentEnergy", 0)
                    val ancientTree = detailData.optJSONObject("ancientTree")
                    val ancientTreeInfo = ancientTree?.optJSONObject("ancientTreeInfo")
                    if (ancientTree == null || ancientTreeInfo == null) {
                        allSucceeded = false
                        continue
                    }
                    val activityId = ancientTree.optString("activityId")
                    val projectId = ancientTree.optString("projectId")
                    if (activityId.isBlank() || projectId.isBlank()) {
                        allSucceeded = false
                        continue
                    }
                    val name = ancientTreeInfo.optString("name")
                    val age = ancientTreeInfo.optInt("age", 0)
                    val protectExpense = ancientTreeInfo.optInt("protectExpense", 0)
                    val treeCityCode = ancientTreeInfo.optString("cityCode").ifBlank { defaultCityCode }
                    if (protectExpense <= 0) {
                        allSucceeded = false
                        continue
                    }
                    if (currentEnergy < protectExpense) {
                        Log.forest("古树保护跳过[$cityName-$districtName]：能量不足 ${currentEnergy}g < ${protectExpense}g")
                        break
                    }
                    val protectJo = JSONObject(EcoProtectionRpcCall.protect(activityId, projectId, treeCityCode))
                    if (ResChecker.checkRes(TAG, protectJo)) {
                        MetricStore.add(MetricStore.Keys.ECO_PROTECTION_ANCIENT_TREE_TODAY, 1L)
                        MetricStore.add(MetricStore.Keys.ECO_PROTECTION_ANCIENT_TREE_ENERGY_TODAY, protectExpense.toLong())
                        Log.forest("保护古树🎐[$cityName-$districtName]#${age}年$name,消耗能量${protectExpense}g")
                    } else {
                        allSucceeded = false
                        Log.forest("保护古树失败[$cityName-$districtName]#$name")
                        Log.forest(protectJo.toString())
                    }
                }
                allSucceeded
            } catch (th: Throwable) {
                if (th is CancellationException || th is InterruptedException) throw th
                Log.printStackTrace(TAG, "districtDetail err:", th)
                false
            }
        }
    }
}
