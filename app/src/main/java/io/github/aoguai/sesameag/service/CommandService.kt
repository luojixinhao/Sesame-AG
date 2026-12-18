package io.github.aoguai.sesameag.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteCallbackList
import android.os.RemoteException
import androidx.core.app.NotificationCompat
import io.github.aoguai.sesameag.ICallback
import io.github.aoguai.sesameag.ICaptureSession
import io.github.aoguai.sesameag.ICommandService
import io.github.aoguai.sesameag.IStatusListener
import io.github.aoguai.sesameag.R
import io.github.aoguai.sesameag.data.Config
import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.hook.AccountSlotRegistry
import io.github.aoguai.sesameag.hook.keepalive.SystemWakeScheduler
import io.github.aoguai.sesameag.ui.MainActivity
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.PermissionUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import io.github.aoguai.sesameag.util.SerialTaskQueue
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 命令执行服务（前台服务）
 * 负责通过 ShellManager 执行底层命令
 */
class CommandService : Service() {

    companion object {
        private const val TAG = "CommandService"
        private const val NOTIFICATION_ID = 1001

        // 统一 ID 和 名称
        private const val CHANNEL_ID = "SesameCommandService"
        private const val CHANNEL_NAME = "Sesame-AG 命令服务"
        private const val NOTIFICATION_TITLE = "Sesame-AG 命令服务"
        private const val NOTIFICATION_CONTENT = "服务正在运行，等待执行命令..."

        // 设置命令执行超时时间，例如 15 秒
        private const val COMMAND_TIMEOUT_MS = 15000L
        // [LOCAL FEATURE] 主用户 FUSE 目录复制可能远超 5 秒单命令预算；给状态/配置搬运单独放宽。
        private const val PRIVILEGED_COPY_TIMEOUT_MS = 60_000L

        // [LOCAL FEATURE] 运行状态导出固定落到主用户下载目录（user 0 的 FUSE 视图），调用方不能指定任意路径。
        private const val STATUS_EXPORT_MAX_BYTES = 512 * 1024
        // [LOCAL FEATURE] 文件名与老版本隔离：新版本写 `lxself-status-<账号>.json`；
        // 仍接受旧 `status-<账号>.json`，让升级过渡期的写入不被拒绝。
        private val STATUS_EXPORT_PATH =
            Regex("^/mnt/user/0/emulated/0/Download/sesame-AG/status/(lxself-status|status)-[A-Za-z0-9._-]+\\.json$")
        // [LOCAL FEATURE] 外部配置文件固定为 status/lxself-config-<账号>.json，账号名只允许安全字符。
        private const val STATUS_EXPORT_DIR = "/mnt/user/0/emulated/0/Download/sesame-AG/status"
        private const val STATUS_CONFIG_PREFIX = "lxself-config-"
        private const val LEGACY_STATUS_CONFIG_PREFIX = "config-"
        // 内容经 ParcelFileDescriptor 传给调用方，不再受 Binder 事务 1 MB 限制；
        // 这里只做防御性上限，避免误读超大文件。
        private const val STATUS_CONFIG_MAX_BYTES = 8L * 1024 * 1024
        private val STATUS_CONFIG_USER_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
        private const val STATUS_CONFIG_MISSING = "@sesame-missing"
    }

    /**
     * 用于管理跨进程回调的列表
     */
    private val listeners = RemoteCallbackList<IStatusListener>()

    // 使用 SupervisorJob，确保单个任务崩溃不影响整个作用域
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val commandQueue = SerialTaskQueue()
    private val pendingCommandCount = AtomicInteger(0)

    // ShellManager 实例
    @Volatile
    private var shellManager: ShellManager? = null
    // [LOCAL FEATURE] onStartCommand 与 registerListener 会并发初始化；未加锁时可能创建出两个实例，
    // 导致状态推送来自一个实例、isExecutionAllowed 读到的却是另一个仍在探测中的实例（selectedName=no_executor）。
    private val shellManagerLock = Any()

    @Volatile
    private var stopWhenIdle = false

    @Volatile
    private var captureSessionProvider: ICaptureSession? = null

    // [LOCAL FEATURE] 状态导出写入复用已探测的 Root 通道，避免每次导出都重新探测 su。
    @Volatile
    private var cachedRootCommandFactory: ((String) -> java.lang.Process)? = null
    private val statusExportLock = Any()

    private val binder = object : ICommandService.Stub() {
        override fun beginStoreTransaction(client: IBinder): io.github.aoguai.sesameag.IStoreTransaction {
            val uid = enforceTrustedCaller()
            return try {
                io.github.aoguai.sesameag.storage.StoreAccess.begin(client, uid)
            } catch (failure: IOException) {
                // Binder 不支持直接传递 IOException；原始堆栈留在服务端，错误原因传给宿主。
                android.util.Log.e(TAG, "申请存储事务失败", failure)
                throw IllegalStateException(failure.message, failure)
            }
        }
        override fun isStoreReady(): Boolean {
            enforceTrustedCaller()
            return io.github.aoguai.sesameag.storage.PrivateStorage.isReady
        }
        override fun registerStoreListener(listener: io.github.aoguai.sesameag.IStoreListener) {
            enforceTrustedCaller()
            io.github.aoguai.sesameag.storage.StoreAccess.register(listener)
        }
        override fun unregisterStoreListener(listener: io.github.aoguai.sesameag.IStoreListener) {
            enforceTrustedCaller()
            io.github.aoguai.sesameag.storage.StoreAccess.unregister(listener)
        }
        override fun openLogStream(channel: String, processName: String): android.os.ParcelFileDescriptor {
            enforceTrustedCaller()
            return io.github.aoguai.sesameag.storage.StoreLogs.open(channel, processName)
        }

        override fun readLogTail(channel: String, maxLines: Int): String {
            enforceTrustedCaller()
            return io.github.aoguai.sesameag.storage.StoreLogs.readTail(channel, maxLines)
        }

        override fun writeStatusExport(path: String?, content: String?): Boolean {
            enforceTrustedCaller()
            val target = path ?: return false
            if (!STATUS_EXPORT_PATH.matches(target)) throw SecurityException("status export path rejected")
            val body = content ?: return false
            if (body.toByteArray(Charsets.UTF_8).size > STATUS_EXPORT_MAX_BYTES) return false
            return writeStatusExportAsRoot(target, body)
        }

        override fun deleteStatusExport(path: String?): Boolean {
            enforceTrustedCaller()
            val target = path ?: return false
            if (!STATUS_EXPORT_PATH.matches(target)) throw SecurityException("status export path rejected")
            return deleteStatusExportAsRoot(target)
        }

        // [LOCAL FEATURE] 目标应用进程无法直接访问主用户下载目录，外部配置只能经 Root 通道读写。
        // 内容通过 ParcelFileDescriptor 传输：配置可过 MB，超过 Binder 事务 1 MB 上限。
        override fun readStatusConfig(userId: String?): ParcelFileDescriptor? {
            enforceTrustedCaller()
            val safeUserId = userId?.trim().orEmpty()
            if (!STATUS_CONFIG_USER_ID.matches(safeUserId)) throw SecurityException("status config user rejected")
            // [LOCAL FEATURE] 优先读新文件名；不存在时回退旧 `config-<账号>.json`，
            // 让用户在升级后第一次打开就能把老的外部配置捞回来。
            val primary = readStatusConfigAsRoot("$STATUS_EXPORT_DIR/$STATUS_CONFIG_PREFIX$safeUserId.json")
            if (primary != null) return primary
            return readStatusConfigAsRoot("$STATUS_EXPORT_DIR/$LEGACY_STATUS_CONFIG_PREFIX$safeUserId.json")
        }

        // [LOCAL FEATURE] 内部配置变更后把原样内容镜像到外部文件（同一份 JSON，不做交换包封装）。
        override fun writeStatusConfig(
            userId: String?,
            source: ParcelFileDescriptor?,
        ) {
            enforceTrustedCaller()
            val safeUserId = userId?.trim().orEmpty()
            if (!STATUS_CONFIG_USER_ID.matches(safeUserId)) throw SecurityException("status config user rejected")
            val input = source ?: throw IllegalArgumentException("status config source missing")
            val target = "$STATUS_EXPORT_DIR/$STATUS_CONFIG_PREFIX$safeUserId.json"
            ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
                writeStatusConfigAsRoot(target, stream)
            }
        }

        override fun executeCommand(command: String, callback: ICallback?) {
            enforceTrustedCaller()
            pendingCommandCount.incrementAndGet()
            serviceScope.launch {
                try {
                    commandQueue.submit {
                        try {
                            val manager = ensureShellManager()
                            if (manager == null) {
                                safeCallbackError(callback, "ShellManager 初始化失败")
                                return@submit
                            }

                            if (manager.selectedName == "no_executor") {
                                if (command == io.github.aoguai.sesameag.util.CommandUtil.DIAGNOSTIC_LOGCAT_COMMAND) {
                                    safeCallbackError(callback, "executor_unavailable")
                                    return@submit
                                }
                                val refreshedType = manager.refreshSelection(notifyUnavailable = false)
                                if (refreshedType == "no_executor") {
                                    dispatchStatusChange("no_executor")
                                    safeCallbackError(callback, "无 Root/Shizuku 权限")
                                    return@submit
                                }
                            }

                            // 命令执行设协程超时预算，避免无响应任务长期占用串行队列；不是执行前后的固定等待。
                            val result = withTimeout(COMMAND_TIMEOUT_MS) {
                                manager.exec(
                                    command,
                                    refreshExecutor = command != io.github.aoguai.sesameag.util.CommandUtil.DIAGNOSTIC_LOGCAT_COMMAND,
                                )
                            }

                            if (result.isSuccess) {
                                val output = if (command == io.github.aoguai.sesameag.util.CommandUtil.DIAGNOSTIC_LOGCAT_COMMAND) {
                                    val bytes = result.stdout.toByteArray(Charsets.UTF_8)
                                    if (bytes.size > 256 * 1024) {
                                        bytes.copyOf(256 * 1024 - 64).toString(Charsets.UTF_8)
                                            .substringBeforeLast('\n') + "\n[diagnostic_output_truncated]"
                                    } else result.stdout
                                } else result.stdout
                                safeCallbackSuccess(callback, output.trim())
                            } else {
                                // 优化错误信息返回，区分是 Shell 找不到还是命令执行错
                                val errorMsg = if (
                                    command == io.github.aoguai.sesameag.util.CommandUtil.DIAGNOSTIC_LOGCAT_COMMAND &&
                                    result.stderr.contains("Permission denied", ignoreCase = true)
                                ) {
                                    "permission_denied"
                                } else if (result.exitCode == -1 && result.stderr.contains("No valid")) {
                                    "无 Root/Shizuku 权限"
                                } else {
                                    "Code:${result.exitCode}, Err:${result.stderr}"
                                }
                                safeCallbackError(callback, errorMsg)
                            }
                        } catch (e: Exception) {
                            // ... 异常处理 ...
                            Log.e(TAG, "执行异常", e)
                            safeCallbackError(callback,
                                if (e is kotlinx.coroutines.TimeoutCancellationException) "timeout" else e.message ?: "Service Error")
                        }
                    }
                } finally {
                    pendingCommandCount.decrementAndGet()
                    stopSelfIfIdle()
                }
            }
        }


        /**
         * 实现注册
         */
        override fun registerListener(listener: IStatusListener?) {
            enforceTrustedCaller()
            listeners.register(listener)
            val currentType = shellManager?.selectedName
            if (currentType.isNullOrBlank() || currentType == "no_executor") {
                listener?.onStatusChanged("loading")
                serviceScope.launch {
                    try {
                        val manager = ensureShellManager() ?: return@launch
                        val refreshedType = manager.refreshSelection(notifyUnavailable = false)
                        if (refreshedType == "no_executor") {
                            listener?.onStatusChanged("no_executor")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "注册监听后刷新 Shell 状态失败", e)
                    }
                }
            } else {
                listener?.onStatusChanged(currentType)
            }
        }

        /**
         * 实现注销
         */
        override fun unregisterListener(listener: IStatusListener?) {
            enforceTrustedCaller()
            listeners.unregister(listener)
        }

        override fun getPersistentScheduleAlarmIntent(lane: Int): PendingIntent {
            enforceTrustedCaller()
            require(lane == SystemWakeScheduler.LANE_EXACT || lane == SystemWakeScheduler.LANE_FLEXIBLE)
            val identity = Binder.clearCallingIdentity()
            return try {
                SystemWakeScheduler.createAlarmIntent(this@CommandService, lane)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        override fun verifyRuntimeIdentity(expectedModuleUid: Int, expectedModuleSourceDir: String?): Boolean {
            val callerUid = enforceTrustedCaller()
            if (expectedModuleUid <= 0 || expectedModuleSourceDir.isNullOrBlank()) return false
            val identity = Binder.clearCallingIdentity()
            return try {
                @Suppress("DEPRECATION")
                val moduleInfo = packageManager.getApplicationInfo(General.MODULE_PACKAGE_NAME, 0)
                @Suppress("DEPRECATION")
                val targetInfo = packageManager.getApplicationInfo(General.PACKAGE_NAME, 0)
                val moduleApk = moduleInfo.sourceDir?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }
                val targetApk = targetInfo.sourceDir?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }
                val contextApk = applicationInfo.sourceDir?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }
                val accepted = packageName == General.MODULE_PACKAGE_NAME &&
                    applicationInfo.packageName == General.MODULE_PACKAGE_NAME &&
                    applicationInfo.uid == Process.myUid() &&
                    moduleApk != null && moduleApk.isFile && moduleApk == contextApk &&
                    targetApk != null && targetApk.isFile && targetApk != moduleApk &&
                    moduleInfo.uid != targetInfo.uid &&
                    moduleInfo.packageName == General.MODULE_PACKAGE_NAME &&
                    moduleInfo.uid == Process.myUid() &&
                    moduleInfo.uid == expectedModuleUid &&
                    moduleInfo.sourceDir == expectedModuleSourceDir &&
                    targetInfo.packageName == General.PACKAGE_NAME &&
                    callerUid == targetInfo.uid &&
                    !targetInfo.sourceDir.isNullOrBlank()
                if (!accepted) {
                    Log.w(TAG, "runtime_identity_rejected: callerUid=$callerUid targetUid=${targetInfo.uid} " +
                        "moduleUid=${moduleInfo.uid} expectedModuleUid=$expectedModuleUid " +
                        "moduleSource=${moduleInfo.sourceDir} expectedModuleSource=$expectedModuleSourceDir")
                }
                accepted
            } catch (e: Exception) {
                Log.e(TAG, "运行身份安装信息查询失败", e)
                false
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        override fun setCaptureSessionProvider(provider: ICaptureSession?) {
            val callerUid = enforceTrustedCaller()
            if (callerUid == Process.myUid()) throw SecurityException("Capture session must come from target")
            captureSessionProvider = provider
        }

        override fun getCaptureSession(): Bundle? {
            enforceTrustedCaller()
            val provider = captureSessionProvider ?: return null
            val identity = Binder.clearCallingIdentity()
            return try {
                if (!provider.asBinder().isBinderAlive ||
                    shellManager?.selectedName.let { it == null || it == "no_executor" } ||
                    !io.github.aoguai.sesameag.storage.PrivateStorage.isReady ||
                    !LsposedServiceManager.hasTargetScope(General.PACKAGE_NAME)
                ) return null
                val session = provider.currentSession ?: return null
                val userId = session.getString("userId")?.takeIf { it.isNotBlank() } ?: return null
                if (session.getLong("sessionEpoch") <= 0L ||
                    !AccountSlotRegistry.isExecutableUser(userId) ||
                    !Config.readLegalAcceptedForCurrentVersion(userId)
                ) return null
                if (captureSessionProvider !== provider) return null
                session
            } catch (e: Exception) {
                Log.w(TAG, "抓包实时会话不可用: ${e.message}")
                null
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        override fun isExecutionAllowed(userId: String?): Boolean {
            enforceTrustedCaller()
            val activeUserId = userId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val manager = shellManager ?: return false
            if (manager.selectedName == "no_executor") return false
            val identity = Binder.clearCallingIdentity()
            return try {
                runCatching {
                    LsposedServiceManager.refreshScope()
                    io.github.aoguai.sesameag.storage.PrivateStorage.isReady &&
                        LsposedServiceManager.hasTargetScope(General.PACKAGE_NAME) &&
                        Config.readLegalAcceptedForCurrentVersion(activeUserId)
                }.getOrDefault(false)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    /**
     * [LOCAL FEATURE] 通过 Root 通道把运行状态写入主用户下载目录。
     *
     * 内容先落到模块缓存文件，再由 Root 复制到目标路径，避免把 JSON 拼进命令行或依赖 su 的 stdin。
     * 目标位于 /mnt/user/0/emulated/0（user 0 的 FUSE 视图），写入会经过 MediaProvider，
     * 无需 chown/scan_file；直写 /data/media 反而绕过 FUSE，让 Syncthing 读到缓存旧值。
     */
    private fun writeStatusExportAsRoot(target: String, body: String): Boolean = synchronized(statusExportLock) {
        val staging = File(cacheDir, "status-export.json")
        try {
            staging.writeText(body, Charsets.UTF_8)
            if (copyInPlace(staging.absolutePath, target)) {
                // [LOCAL FEATURE] 写成功后清理 Syncthing 冲突副本
                // （`lxself-status-<账号> (N).json`）。
                // 这些副本是“写入过快导致哈希中断”的产物；即使已降低写入频率，
                // 历史上残留的副本仍会一直显示在电脑端，所以每次成功写入顺手清理。
                cleanupConflictCopies(target)
                return true
            }
            Log.w(TAG, "状态导出写入失败: target=$target")
            false
        } catch (e: Exception) {
            // Root 通道可能失效（su 被回收/撤销），下次写入重新探测。
            cachedRootCommandFactory = null
            Log.e(TAG, "状态导出写入异常", e)
            false
        } finally {
            staging.delete()
        }
    }

    private fun deleteStatusExportAsRoot(target: String): Boolean {
        val deleted = runPrivilegedCommand(
            "rm -f $target",
            timeoutMillis = PRIVILEGED_COPY_TIMEOUT_MS,
            lineDelayMs = 0L,
        )
        if (!deleted) Log.w(TAG, "删除状态导出失败: target=$target")
        return deleted
    }

    /**
     * [LOCAL FEATURE] 删除同名文件的 Syncthing 冲突副本。
     *
     * 形如 `lxself-status-2088xxx (3).json`；只删带 ` (数字)` 后缀的，不碰主文件。
     *
     * 为什么需要它：写入过快时 Syncthing 哈希会被打断，不断生成 `(N)` 副本。
     * 已经降低了写入频率，但历史残留仍会让电脑端一直显示重复卡片，
     * 所以每次成功写入后顺手清理，做到自愈。
     *
     * su 通道支持 shell 引号可直接 `ls` + `rm`；Shizuku 的 Runtime.exec 无法安全处理
     * 带空格/括号的路径，由调用方 MediaStore 清理兜底。
     */
    private fun cleanupConflictCopies(target: String) {
        val slash = target.lastIndexOf('/')
        if (slash <= 0) return
        val dir = target.substring(0, slash)
        val name = target.substring(slash + 1)
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return
        val base = name.substring(0, dot)
        val ext = name.substring(dot)

        // 先用 ls 列出目录，找出冲突副本
        val manager = ensureShellManager() ?: return
        // 文件名带空格和括号：Shizuku 的 Runtime.exec 按空格切分且不解释引号，无法安全删除，
        // 交给调用方 MediaStore 清理；su 通道走 shell，加引号后可正常删除。
        if (runCatching { manager.selectedName }.getOrNull() != "SafeRootShell") return
        val listing = runCatching {
            kotlinx.coroutines.runBlocking { manager.exec("ls $dir", true, lineDelayMs = 0L) }
        }.getOrNull()?.stdout.orEmpty()
        if (listing.isBlank()) return

        val conflicts = listing.lineSequence()
            .map { it.trim() }
            .filter { line ->
                if (!line.startsWith("$base (") || !line.endsWith(ext)) return@filter false
                val middle = line.removePrefix("$base (").removeSuffix(ext).removeSuffix(")")
                middle.isNotEmpty() && middle.all { it.isDigit() }
            }
            .toList()
        if (conflicts.isEmpty()) return

        // 一次命令删掉所有副本（多行由 ShellManager 顺序执行）
        val command = conflicts.joinToString("\n") { "rm -f ${shellQuote("$dir/$it")}" }
        if (runPrivilegedCommand(command, lineDelayMs = 0L)) {
            Log.record(TAG, "已清理状态冲突副本 ${conflicts.size} 个: ${conflicts.joinToString()}")
        }
    }

    /**
     * [LOCAL FEATURE] 原地覆盖目标文件：直接 `cp` 覆盖，保持目标 inode 不变。
     *
     * 不能用“写临时文件 + `mv` 覆盖”的原子落盘：Android 16+/FUSE 上 rename 会换掉 inode，
     * Syncthing 扫描该文件时路径与句柄两次 stat 拿到不同元数据，报
     * `hashing: file changed during hashing`，文件长期无法上传、电脑端一直是旧版本
     * （真机实测：每次 rename 后扫描必失败，原地覆盖则全部成功）。
     * 内容先落在模块缓存，再整份复制；半截内容只存在一次 `cp` 的时间，下一轮写入会自行修正。
     */
    private fun copyInPlace(sourcePath: String, target: String): Boolean {
        // 多行简单命令由 ShellManager 逐行执行：Shizuku 按空格切分且不解释引号，路径不能带引号。
        val command =
            "mkdir -p ${target.substringBeforeLast('/')}\n" +
                "cp -f $sourcePath $target"
        return runPrivilegedCommand(
            command,
            timeoutMillis = PRIVILEGED_COPY_TIMEOUT_MS,
            lineDelayMs = 0L,
        )
    }

    /**
     * [LOCAL FEATURE] 用当前可用的特权执行器运行命令，返回是否成功。
     *
     * 优先走 [ShellManager]：它同时支持 su 与 Shizuku，部分测试机只授权了 Shizuku；
     * 直连 su 的探测在那些设备上必然失败，导致状态导出与外部配置镜像双双不可用。
     *
     * 注意 Shizuku 走 `Runtime.exec(String)`，不经过 shell，引号与 `&&`/`;` 都不会被解释，
     * 因此这里只传多行简单命令（每行一条），由 [ShellManager] 逐行顺序执行。
     */
    private fun runPrivilegedCommand(
        command: String,
        timeoutMillis: Long = 5_000L,
        lineDelayMs: Long = 1_000L,
    ): Boolean {
        // 状态导出与配置镜像可能在服务尚未执行过命令时触发，这里补齐执行器初始化。
        val manager = ensureShellManager()
        if (manager != null) {
            val selected = runCatching { manager.selectedName }.getOrDefault("no_executor")
            if (selected == "no_executor") {
                runCatching { kotlinx.coroutines.runBlocking { manager.refreshSelection(notifyUnavailable = false) } }
                    .onFailure { Log.w(TAG, "刷新特权执行器失败: ${it.message}") }
            }
            if (manager.selectedName != "no_executor") {
                // 这些调用来自 Binder 线程或状态写入线程，必须有界返回，不能无限等待执行器。
                val result =
                    runCatching {
                        kotlinx.coroutines.runBlocking {
                            manager.exec(
                                command,
                                refreshExecutor = false,
                                timeoutMillis = timeoutMillis,
                                lineDelayMs = lineDelayMs,
                            )
                        }
                    }
                        .getOrElse { failure ->
                            Log.w(TAG, "特权命令执行异常: ${failure.message}")
                            null
                        }
                if (result != null && result.isSuccess) return true
                if (result != null) {
                    Log.w(
                        TAG,
                        "特权命令失败: exit=${result.exitCode} err=${result.stderr.take(200)} via=${manager.selectedName}",
                    )
                }
                return false
            }
        }
        return runRootProcess(command)
    }

    /** 直连 su 的兜底通道，仅在 ShellManager 不可用时使用；su 经 shell -c，可把多行并入一条。 */
    private fun runRootProcess(command: String): Boolean = try {
        val single = command.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" && ")
        val process = rootCommandFactory()(single)
        process.errorStream.bufferedReader().use { it.readText() }
        process.waitFor() == 0
    } catch (e: Exception) {
        // Root 通道可能失效（su 被回收/撤销或被拒绝授权），下次写入重新探测。
        cachedRootCommandFactory = null
        throw e
    }

    private fun rootCommandFactory(): (String) -> java.lang.Process =
        cachedRootCommandFactory
            ?: io.github.aoguai.sesameag.service.patch.SafeRootShell()
                .streamingCommandFactory()
                .also { cachedRootCommandFactory = it }

    /**
     * [LOCAL FEATURE] 经 Root 通道把主用户下载目录中的外部配置读回给调用方。
     *
     * 导出包可能达到数 MB，无法放进 Binder 事务，因此把内容暂存为模块缓存文件后
     * 以只读 ParcelFileDescriptor 返回：
     * - 文件不存在或读取失败：返回 null（调用方按“暂无可应用配置”处理）。
     * - 超过 [STATUS_CONFIG_MAX_BYTES]：返回 null 并记录日志，避免误读超大文件。
     */
    private fun readStatusConfigAsRoot(target: String): ParcelFileDescriptor? = synchronized(statusExportLock) {
        val staging = File(cacheDir, "status-config.json")
        try {
            staging.delete()
            // 多行简单命令：第一行用 `cp` 的失败退出码表示“文件不存在”，无需 shell 分支语法。
            // 镜像由 root 执行时 staging 属主是 root，必须放开读权限，否则本进程无法 open。
            val command =
                "cp -f $target ${staging.absolutePath}\n" +
                    "chmod 644 ${staging.absolutePath}"
            val copied =
                runCatching {
                    runPrivilegedCommand(
                        command,
                        timeoutMillis = PRIVILEGED_COPY_TIMEOUT_MS,
                        lineDelayMs = 0L,
                    )
                }.getOrElse { failure ->
                    Log.w(TAG, "读取外部配置异常: ${failure.message}")
                    false
                }
            if (!copied || !staging.isFile) {
                // 命令失败通常意味着文件不存在（exit 3）或执行器不可用；
                // 后者由调用方在下次轮询重试，这里不再刷错误日志。
                staging.delete()
                return null
            }
            if (staging.length() > STATUS_CONFIG_MAX_BYTES) {
                Log.w(TAG, "外部配置超出大小限制，已忽略: $target size=${staging.length()}")
                staging.delete()
                return null
            }
            return ParcelFileDescriptor.open(staging, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: Exception) {
            cachedRootCommandFactory = null
            Log.e(TAG, "读取外部配置异常", e)
            null
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * [LOCAL FEATURE] 把内部配置的原始 JSON 镜像到主用户下载目录。
     *
     * 内容先落到模块缓存，再由 Root 原地覆盖目标文件，避免把 JSON 拼进命令行；
     * 必须保持目标 inode 不变（见 [copyInPlace]），否则 Syncthing 无法完成哈希。
     */
    private fun writeStatusConfigAsRoot(
        target: String,
        source: java.io.InputStream,
    ): Boolean = synchronized(statusExportLock) {
        val staging = File(cacheDir, "status-config-out.json")
        try {
            FileOutputStream(staging).use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > STATUS_CONFIG_MAX_BYTES) {
                        Log.w(TAG, "内部配置超出镜像上限，已跳过: size>${STATUS_CONFIG_MAX_BYTES}")
                        return false
                    }
                    output.write(buffer, 0, read)
                }
                output.fd.sync()
            }
            val written =
                runCatching { copyInPlace(staging.absolutePath, target) }.getOrElse { failure ->
                    Log.w(TAG, "外部配置镜像写入异常: ${failure.message}")
                    false
                }
            if (!written) Log.w(TAG, "外部配置镜像写入失败: target=$target")
            written
        } catch (e: Exception) {
            cachedRootCommandFactory = null
            Log.e(TAG, "外部配置镜像写入异常", e)
            false
        } finally {
            staging.delete()
        }
    }

    /** 在切换协程或清除 Binder 身份前校验调用者，避免转借执行器权限；调用方必须与目标应用同 Android 用户。 */
    private fun enforceTrustedCaller(): Int {
        val callerUid = Binder.getCallingUid()
        if (packageName != General.MODULE_PACKAGE_NAME || applicationInfo.uid != Process.myUid()
        ) {
            throw SecurityException("Untrusted command service instance")
        }
        if (callerUid == Process.myUid()) return callerUid
        val identity = Binder.clearCallingIdentity()
        try {
            @Suppress("DEPRECATION")
            val target = packageManager.getApplicationInfo(General.PACKAGE_NAME, 0)
            if (callerUid != target.uid ||
                target.packageName != General.PACKAGE_NAME || target.sourceDir.isNullOrBlank()
            ) {
                throw SecurityException("Untrusted command service caller")
            }
            return callerUid
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            throw SecurityException("Target application is not installed", e)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun onCreate() {
        super.onCreate()

        Log.d(TAG, "CommandService onCreate")
        LsposedServiceManager.init()
        // 身份确认也会绑定此服务；执行器只在实际启动命令服务或注册监听时初始化。
    }

    /**
     * 分发状态给所有客户端
     */
    private fun dispatchStatusChange(type: String) {
        io.github.aoguai.sesameag.util.ModuleDiagnostics.event("executor_selection", "changed", "type=$type")
        val count = listeners.beginBroadcast()
        for (i in 0 until count) {
            try {
                listeners.getBroadcastItem(i).onStatusChanged(type)
            } catch (e: Exception) {
                // 客户端可能死掉了，RemoteCallbackList 会自动清理
            }
        }
        listeners.finishBroadcast()
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "CommandService onBind")
        io.github.aoguai.sesameag.util.ModuleDiagnostics.event("command_service", "bound", "action=${intent?.action}")
        stopWhenIdle = false
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopWhenIdle = true
        stopSelfIfIdle()
        return false
    }

    @SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 普通命令路径通过 startForegroundService 启动；仅身份绑定不提升为前台服务。
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification())
        if (shellManager == null) {
            serviceScope.launch {
                try {
                    ensureShellManager()?.refreshSelection(notifyUnavailable = false)
                } catch (e: Exception) {
                    Log.e(TAG, "ShellManager 初始化失败", e)
                }
            }
        }
        // TODO: 当前模块侧命令服务既承担 UI 命令执行，也会影响“用户划掉模块后台后是否仍被系统保活”。
        // 现象上，用户希望保留必要的后台能力，但在主动划掉任务时应允许真正退出。
        // 后续可增加独立配置开关，决定 CommandService 使用 START_STICKY 还是 START_NOT_STICKY，
        // 以及在 onTaskRemoved 时是否 stopSelf()。
        // 命令服务仅用于模块侧 UI / 命令执行，不需要在任务被用户划掉后持续保活。
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "CommandService onTaskRemoved, stop self")
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
//        Log.d(TAG, "CommandService onDestroy")
        stopForeground(STOP_FOREGROUND_REMOVE)
        synchronized(shellManagerLock) {
            shellManager = null
        }
        captureSessionProvider = null
        serviceScope.cancel() // 销毁时取消所有协程任务
    }

    /**
     * 确保 ShellManager 已初始化
     */
    private fun ensureShellManager(): ShellManager? {
        shellManager?.let { return it }
        synchronized(shellManagerLock) {
            shellManager?.let { return it }
            return try {
                ShellManager(applicationContext).also { manager ->
                    manager.onStateChanged = { newType ->
                        dispatchStatusChange(newType)
                    }
                    shellManager = manager
                }
            } catch (e: Exception) {
                Log.e(TAG, "ShellManager init error", e)
                null
            }
        }
    }

    /**
     * 安全回调 Success，处理 DeadObjectException
     */
    private fun safeCallbackSuccess(callback: ICallback?, result: String) {
        if (callback == null) return
        try {
            callback.onSuccess(result)
        } catch (e: RemoteException) {
            Log.w(TAG, "回调失败(客户端已死亡): ${e.message}")
        }
    }

    /**
     * 安全回调 Error，处理 DeadObjectException
     */
    private fun safeCallbackError(callback: ICallback?, error: String) {
        if (callback == null) return
        try {
            callback.onError(error)
        } catch (e: RemoteException) {
            Log.w(TAG, "回调失败(客户端已死亡): ${e.message}")
        }
    }

    /**
     * 创建通知渠道（Android 8.0+ 需要）
     */
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW // 低优先级，不发出声音
        ).apply {
            description = "用于维持模块命令执行服务的运行"
            setShowBadge(false)
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    /**
     * 创建前台服务通知
     */
    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(NOTIFICATION_TITLE)
            .setContentText(NOTIFICATION_CONTENT)
            .setSmallIcon(R.drawable.ic_notification_small)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true) // 禁止用户侧滑删除
            .build()
    }

    private fun stopSelfIfIdle() {
        if (!stopWhenIdle || pendingCommandCount.get() > 0) {
            return
        }
        stopSelf()
    }
}

