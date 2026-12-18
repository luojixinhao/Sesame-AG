package io.github.aoguai.sesameag.service

import android.content.Context
import android.content.pm.PackageManager
import com.niki.cmd.Shell
import com.niki.cmd.ShizukuShell
import com.niki.cmd.model.bean.ShellResult
import io.github.aoguai.sesameag.service.patch.SafeRootShell
import io.github.aoguai.sesameag.util.Log
import kotlinx.coroutines.CancellationException
import io.github.aoguai.sesameag.util.SerialTaskQueue
import rikka.shizuku.Shizuku

class ShellManager(context: Context) {

    companion object {
        private const val TAG = "ShellManager"
        private const val DEFAULT_TIMEOUT_MS = 5_000L
        private const val DEFAULT_LINE_DELAY_MS = 1_000L
    }

    var onStateChanged: ((String) -> Unit)? = null

    // 1. 移除 UserShell，只保留特权 Shell
    private val rootShell = SafeRootShell()
    private val shizukuShell = ShizukuShell(context)

    // 使用 Volatile 确保多线程下的可见性
    @Volatile
    private var selectedShell: Shell? = null
    @Volatile
    private var lastNotifiedType: String? = null
    private val selectionQueue = SerialTaskQueue()

    /**
     * 获取当前使用的 Shell 名称
     */
    val selectedName: String
        get() = selectedShell?.javaClass?.simpleName ?: "no_executor"


    private fun notifyChange(force: Boolean = false) {
        val currentType = selectedName // 获取当前类型 (SafeRootShell/Shizuku/no_executor)
        if (!force && currentType == lastNotifiedType) {
            return
        }
        lastNotifiedType = currentType
        Log.d(TAG, "Shell状态变更 -> $currentType")
        onStateChanged?.invoke(currentType)
    }

    private suspend fun selectExecutor(notifyUnavailable: Boolean = true) {
        selectionQueue.submit {
            val current = selectedShell
            if (current?.isAvailable() == true) return@submit
            selectedShell = null

            Log.d(TAG, "正在寻找可用的 Root 或 Shizuku Shell...")

            val shizukuReady = isShizukuReady()
            val executors = if (shizukuReady) {
                listOf<Shell>(shizukuShell, rootShell)
            } else {
                listOf<Shell>(rootShell, shizukuShell)
            }

            for (shell in executors) {
                try {
                    if (shell is ShizukuShell) {
                        if (!shizukuReady) {
                            Log.d(TAG, "跳过 ShizukuShell: 未授权或服务未运行")
                            continue
                        }
                    }

                    if (isRootExecutorAvailable(shell)) {
                        selectedShell = shell
                        notifyChange() // 🔥 通知：选中了新 Shell
                        Log.i(TAG, "✅ 成功选中 Shell: ${shell.javaClass.simpleName}")
                        return@submit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Shell ${shell.javaClass.simpleName} 检测失败: ${e.message}")
                }
            }

            // 如果都失败了，置空
            selectedShell = null
            if (notifyUnavailable) {
                notifyChange() // 🔥 通知：变成 None 了
            }
        }
    }

    private suspend fun isRootExecutorAvailable(shell: Shell): Boolean = try {
        if (shell is ShizukuShell) {
            if (!isShizukuReady() || !shell.isAvailable()) {
                false
            } else {
                val result = shell.exec("/system/bin/id -u", 5_000L)
                result.isSuccess && result.stdout.trim() == "0"
            }
        } else {
            shell.isAvailable()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Root 执行身份确认失败: ${e.message}")
        false
    }

    suspend fun refreshSelection(notifyUnavailable: Boolean = true): String {
        selectExecutor(notifyUnavailable)
        return selectedName
    }

    /**
     * 检查 Shizuku 是否就绪
     */
    fun isShizukuReady(): Boolean {
        return try {
            val isBinderAlive = Shizuku.pingBinder()
            val hasPermission = if (isBinderAlive) Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED else false
            Log.d(TAG, "ShizukuCheck: isBinderAlive: $isBinderAlive, hasPermission: $hasPermission, PID: ${android.os.Process.myPid()}")
            return isBinderAlive && hasPermission
        } catch (e: Exception) {
            Log.e(TAG, "isShizukuReady", e)
            false
        }
    }

    /**
     * 执行命令
     *
     * [timeoutMillis] 是每条命令的超时预算；复制主用户 FUSE 目录的大文件时需要放宽。
     * [lineDelayMs] 只用于多行动作之间留间隔；连续的纯文件操作可传 0 跳过等待。
     */
    suspend fun exec(
        command: String,
        refreshExecutor: Boolean = true,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        lineDelayMs: Long = DEFAULT_LINE_DELAY_MS,
    ): ShellResult {
        if (refreshExecutor) selectExecutor()
        val shell = selectedShell ?: return ShellResult( "", "No valid Root/Shizuku shell found.",-1)
        val lines = command.split('\n').map(String::trim).filter(String::isNotEmpty)
        if (lines.size <= 1) {
            Log.d(TAG, "执行命令: $command (via $selectedName)")
            return shell.exec(command, timeoutMillis)
        }
        // [LOCAL FEATURE] Shizuku 执行器使用 Runtime.exec(String)，不解释 ; / && / sleep 等 shell 语法；
        // 多行命令改为逐行顺序执行，保证“先 force-stop 再 am start”真正生效。
        val stdout = StringBuilder()
        var lastError = ""
        var lastExit = 0
        lines.forEachIndexed { index, line ->
            if (index > 0 && lineDelayMs > 0) kotlinx.coroutines.delay(lineDelayMs)
            Log.d(TAG, "执行命令[$index]: $line (via $selectedName)")
            val result = shell.exec(line, timeoutMillis)
            stdout.append(result.stdout)
            lastError = result.stderr
            lastExit = result.exitCode
            if (!result.isSuccess) return ShellResult(stdout.toString(), lastError, lastExit)
        }
        return ShellResult(stdout.toString(), lastError, lastExit)
    }
}

