package io.github.aoguai.sesameag.hook

import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.util.CommandUtil
import io.github.aoguai.sesameag.util.DataStore
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.GlobalThreadPools
import io.github.aoguai.sesameag.util.JsonUtil
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.Log.record
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * [LOCAL FEATURE] 外部配置双向镜像。
 *
 * 外部文件 `Download/sesame-AG/status/config-<账号>.json` 与内部账号配置
 * `config/<账号>/config_v2.json` 保持同一份内容（逐字镜像，不做交换包封装）：
 *
 * - 内部变更（设置页保存、风控屏蔽、任务统计等）→ 写回外部文件；
 * - 外部变更（电脑端编辑、Syncthing 同步）→ 覆盖内部配置并重载工作流。
 *
 * 两侧都用内容哈希判定“谁变了”，并用「上次同步基线」区分是本模块刚写的回声，
 * 避免内部一次写入触发外部再回灌的死循环。文件读写经模块命令服务的 Root 通道完成。
 */
internal object ExternalConfigWatcher {
    private const val TAG = ApplicationHook.TAG
    private const val POLL_INTERVAL_MS = 15_000L
    private const val BASELINE_KEY_PREFIX = "externalConfigMirrorBaseline:"
    // [LOCAL FEATURE] 跟随 Files 的新配置文件名，保证内部变更观察与读写在同一个文件上。
    private val CONFIG_FILE_NAME = io.github.aoguai.sesameag.util.Files.CONFIG_FILE_NAME

    @Volatile
    private var job: Job? = null

    @Volatile
    private var watchedUserId: String? = null

    /** 上次双方一致的内部内容哈希；用来识别“哪一侧发生了变化”。 */
    @Volatile
    private var baselineHash: String? = null

    /** 本模块刚写入外部文件的内容哈希，用于忽略同一次写入的回声。 */
    @Volatile
    private var lastMirroredHash: String? = null

    @Volatile
    private var storeObserverStop: (() -> Unit)? = null

    /** 正在把外部内容写入内部；期间的存储通知必须忽略，否则会回灌成内部变更。 */
    private val applyingExternal = java.util.concurrent.atomic.AtomicBoolean(false)

    fun start(userId: String) {
        val target = userId.trim().takeIf { it.isNotEmpty() } ?: return
        if (job?.isActive == true && watchedUserId == target) return
        synchronized(this) {
            if (job?.isActive == true && watchedUserId == target) return
            job?.cancel()
            if (watchedUserId != target) {
                baselineHash = readBaseline(target)
                lastMirroredHash = null
            }
            watchedUserId = target
            observeInternalWrites(target)
            job =
                GlobalThreadPools.execute(Dispatchers.IO + CoroutineName("ExternalConfigMirror")) {
                    record(TAG, "外部配置镜像已启动: lxself-config-$target.json")
                    while (isActive) {
                        delay(POLL_INTERVAL_MS)
                        runCatching { syncOnce(target) }.onFailure {
                            Log.printStackTrace(TAG, "外部配置同步失败", it)
                        }
                    }
                }
        }
    }

    /** 内部配置一写入就立即镜像，不必等下一轮轮询。 */
    private fun observeInternalWrites(userId: String) {
        storeObserverStop?.invoke()
        storeObserverStop =
            io.github.aoguai.sesameag.storage.StoreAccess.observe { change ->
                if (watchedUserId != userId) return@observe
                // 正在应用外部内容时的内部写入属于回声，直接忽略。
                if (applyingExternal.get()) return@observe
                // collection 2 = config/<账号>；只关心 config_v2.json 或整个账号目录的变更。
                if (change.collection != 2 || change.owner != userId) return@observe
                if (change.name.isNotEmpty() && change.name != CONFIG_FILE_NAME) return@observe
                if (BaseModel.externalConfigWatchEnabled.value != true) return@observe
                runCatching { syncOnce(userId) }.onFailure {
                    Log.printStackTrace(TAG, "内部配置变更后镜像失败", it)
                }
            }
    }

    fun stop() {
        synchronized(this) {
            job?.cancel()
            job = null
            watchedUserId = null
            baselineHash = null
            lastMirroredHash = null
            storeObserverStop?.invoke()
            storeObserverStop = null
        }
    }

    private fun syncOnce(userId: String) {
        if (BaseModel.externalConfigWatchEnabled.value != true) return
        if (!Config.isLoadedFor(userId)) return
        if (!ApplicationHook.isReadyForExec()) return

        val internalText = readInternalConfig(userId) ?: return
        val internalHash = sha256(internalText)
        val baseline = baselineHash
        val externalText = CommandUtil.readStatusConfig(userId)

        // 首次启动没有基线：以内部配置为准，把外部文件拉齐。
        if (baseline == null) {
            if (externalText != null) {
                val externalHash = sha256(externalText)
                if (externalHash != internalHash) {
                    mirrorOut(userId, internalText, internalHash)
                    return
                }
                setBaseline(userId, internalHash)
                return
            }
            mirrorOut(userId, internalText, internalHash)
            return
        }

        val internalChanged = internalHash != baseline
        val externalChanged = externalText != null && sha256(externalText) != baseline

        // 两侧内容其实一致（只是基线落后一步）：只补基线，不写文件也不重启任务。
        if (externalText != null && sha256(externalText) == internalHash) {
            setBaseline(userId, internalHash)
            return
        }

        when {
            // 外部文件被删除：按内部配置重新生成，保证镜像始终存在。
            externalText == null -> mirrorOut(userId, internalText, internalHash)

            // 只有内部变了：写回外部。
            internalChanged && !externalChanged -> mirrorOut(userId, internalText, internalHash)

            // 只有外部变了：覆盖内部并重载。
            !internalChanged && externalChanged -> applyExternal(userId, externalText, sha256(externalText))

            // 两侧都变：以外部文件为准（外部是人工编辑入口），内部作为待丢弃的旧值。
            internalChanged && externalChanged -> applyExternal(userId, externalText, sha256(externalText))
        }
    }

    /** 内部 → 外部：把 config_v2.json 原文写到外部文件。 */
    private fun mirrorOut(
        userId: String,
        internalText: String,
        internalHash: String,
    ) {
        if (internalHash == lastMirroredHash) {
            setBaseline(userId, internalHash)
            return
        }
        val written = CommandUtil.writeStatusConfig(userId, internalText)
        if (!written) {
            record(TAG, "外部配置镜像写入失败，稍后重试: lxself-config-$userId.json")
            return
        }
        lastMirroredHash = internalHash
        setBaseline(userId, internalHash)
    }

    /** 外部 → 内部：外部内容覆盖 config_v2.json，然后重载工作流。 */
    private fun applyExternal(
        userId: String,
        externalText: String,
        externalHash: String,
    ) {
        if (!JsonUtil.toNode(externalText)?.isObject.orFalse()) {
            // 内容不合法时只记录一次，且不更新基线，避免反复重试刷日志。
            setBaseline(userId, externalHash)
            record(TAG, "外部配置不是有效 JSON 对象，已忽略: lxself-config-$userId.json")
            return
        }
        // 写入内部配置会触发存储通知，期间必须抑制观察器，否则会把它当成“内部变更”再次回灌。
        if (!applyingExternal.compareAndSet(false, true)) return
        ApplicationHookConstants.submitEntry("external_config_apply") {
            try {
                val currentUserId = AccountSessionCoordinator.currentUserId()
                if (currentUserId != userId) {
                    record(TAG, "外部配置已跳过：账号已切换 target=$userId current=$currentUserId")
                    return@submitEntry
                }
                val applied =
                    runCatching {
                        // 与设置页保存走同一把账号锁，避免和内存配置的写回交错。
                        Files.withAccountLock(userId) {
                            Files.writeAtomically(externalText, Files.getConfigV2File(userId))
                        }
                    }.getOrElse { failure ->
                        Log.printStackTrace(TAG, "写入外部配置到内部失败", failure)
                        false
                    }
                if (!applied) {
                    record(TAG, "外部配置写入内部失败，稍后重试: lxself-config-$userId.json")
                    return@submitEntry
                }
                lastMirroredHash = externalHash
                setBaseline(userId, externalHash)
                record(TAG, "外部配置已同步到内部，重载工作流: lxself-config-$userId.json")
                ApplicationHook.restartWorkflow("external_config_reload") { completed ->
                    record(TAG, "外部配置重载完成 completed=$completed")
                }
            } finally {
                applyingExternal.set(false)
            }
        }
    }

    private fun readInternalConfig(userId: String): String? =
        runCatching {
            val file = Files.getConfigV2File(userId)
            if (!file.exists()) null else Files.readText(file)
        }.getOrNull()

    private fun readBaseline(userId: String): String? =
        runCatching { DataStore.get(BASELINE_KEY_PREFIX + userId, String::class.java) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    private fun setBaseline(
        userId: String,
        hash: String,
    ) {
        baselineHash = hash
        runCatching { DataStore.put(BASELINE_KEY_PREFIX + userId, hash) }
            .onFailure { Log.printStackTrace(TAG, "记录外部配置同步基线失败", it) }
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    private fun sha256(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
