package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.task.TaskExecutionReport
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 协程工具类
 *
 * 提供协程相关的通用功能，用于替代传统的线程操作
 */
object CoroutineUtils {

    /** 等待切片上限：保证 stopTask 的退出窗口内至少能复查一次取消状态。 */
    private const val CANCEL_CHECK_SLICE_MS = 500L

    /**
     * 兼容性延迟方法（同步版本）
     *
     * 在当前线程中执行延迟，自动处理协程和非协程环境。
     * 保留通用暂停适配，时长和业务理由由调用方决定；runBlocking 会阻塞调用线程。
     *
     * @param millis 延迟毫秒数
     */
    @JvmStatic
    fun sleepCompat(millis: Long) {
        val report = TaskExecutionReport.current()
        report?.ensureCurrent()
        report?.recordActivity(millis)
        // 分段等待：取消信号一到达就退出，避免一次 15 秒退避把 stopTask 的 5 秒退出窗口撑爆。
        try {
            runBlocking((report?.context ?: EmptyCoroutineContext) + (report?.executionJob ?: EmptyCoroutineContext)) {
                var remaining = millis
                while (remaining > 0L) {
                    // delay 已能感知 Job 取消；主动复查覆盖线程中断等非协程路径。
                    report?.ensureCurrent()
                    val slice = minOf(remaining, CANCEL_CHECK_SLICE_MS)
                    delay(slice)
                    remaining -= slice
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 协程暂停异常时由传统线程暂停承接同一 millis 请求；正常路径不会重复执行此等待。
            Log.printStackTrace("协程延迟异常,已尝试降级到 Thread.sleep()", e)
            var remaining = millis
            while (remaining > 0L) {
                report?.ensureCurrent()
                val slice = minOf(remaining, CANCEL_CHECK_SLICE_MS)
                try {
                    Thread.sleep(slice)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ie
                }
                remaining -= slice
            }
        }
        report?.ensureCurrent()
    }

    /**
     * 同步执行协程代码块
     *
     * 警告：此方法会阻塞当前线程，仅在必要时使用
     */
    @JvmStatic
    fun <T> runBlockingSafe(
        timeout: Long = 30000, // 30秒默认超时
        block: suspend CoroutineScope.() -> T
    ): T? {
        return try {
            runBlocking {
                // 同步桥接必须有执行超时上限，防止调用线程永久阻塞；代码块完成后立即返回。
                withTimeout(timeout) {
                    block()
                }
            }
        } catch (e: TimeoutCancellationException) {
            Log.error("CoroutineUtils", "协程执行超时: ${timeout}ms")
            null
        } catch (e: Exception) {
            Log.printStackTrace("协程同步执行异常", e)
            null
        }
    }
}

