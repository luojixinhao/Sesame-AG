package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemKey

/**
 * [LOCAL FEATURE] 当前执行上下文。
 *
 * 用途：把一次 RPC / 响应校验归因到具体小项，避免只靠调用栈猜测。
 *
 * 实现要点：
 * - 用 `ThreadLocal` 而不是协程上下文：现有业务大量使用阻塞式 RPC 与 `runInterruptible`，
 *   线程级追踪能覆盖协程内切换线程前的调用；
 * - 支持嵌套（大项 → 小项），出栈时恢复上一层；
 * - 未显式包裹时，[current] 返回最近一次设置的大项级键，供兜底统计。
 */
object ItemContext {
    private class Frame(
        val key: ItemKey,
        val parent: Frame?,
    )

    private val frame = ThreadLocal<Frame?>()

    /**
     * [LOCAL FEATURE] 协程上下文中的默认大项。
     *
     * `ThreadLocal` 在协程切换线程时会丢失，所以 ModelTask 在大项执行前把它写进
     * `TaskExecutionReport` 的上下文中，由 [current] 兜底读取。
     */
    @Volatile
    private var coroutineFallback: ItemKey? = null

    /** 当前小项；无上下文时返回 null。 */
    @JvmStatic
    fun current(): ItemKey? = frame.get()?.key ?: coroutineFallback

    /** 当前大项代码；无上下文时返回 null。 */
    @JvmStatic
    fun currentModel(): String? = current()?.model

    /**
     * 设置协程级默认大项（供跨线程场景兜底）。
     *
     * 只应在已知「当前线程唯一正在执行的大项」时使用，并发>1 时由调用方保证语义。
     */
    @JvmStatic
    fun setCoroutineFallback(key: ItemKey?) {
        coroutineFallback = key
    }

    /**
     * 在指定小项上下文中执行 [block]。
     *
     * 用法（框架层）：
     * ```
     * ItemContext.with(ItemKey("AntCooperate", "cooperateWater")) { coopRpc() }
     * ```
     */
    @JvmStatic
    fun <T> with(
        key: ItemKey,
        block: () -> T,
    ): T {
        val previous = frame.get()
        frame.set(Frame(key, previous))
        return try {
            block()
        } finally {
            if (previous == null) frame.remove() else frame.set(previous)
        }
    }

    /**
     * 协程友好重载：用于必须 `suspend` 的块。
     *
     * Kotlin 不允许把 suspend lambda 传给非 suspend 形参，这里单独提供一个
     * 接收 `suspend () -> T` 的版本，避免调用方被编译期阻断。
     */
    @JvmStatic
    suspend fun <T> withSuspend(
        key: ItemKey,
        block: suspend () -> T,
    ): T {
        val previous = frame.get()
        frame.set(Frame(key, previous))
        return try {
            block()
        } finally {
            if (previous == null) frame.remove() else frame.set(previous)
        }
    }

    /** 在大项上下文中执行；小项未知时使用。 */
    @JvmStatic
    fun <T> withModel(
        modelCode: String,
        block: () -> T,
    ): T = with(ItemKey.model(modelCode), block)

    @JvmStatic
    fun <T> with(
        modelCode: String,
        fieldCode: String,
        block: () -> T,
    ): T = with(ItemKey(modelCode, fieldCode), block)

    /**
     * 归因：优先取显式上下文，其次调用栈，最后返回 [fallbackModel] 的大项级键。
     *
     * @param fallbackModel 已知的大项代码（如 RPC 所属模块）
     * @param stack 调用栈，默认取当前线程
     */
    @JvmStatic
    fun resolve(
        fallbackModel: String? = null,
        stack: Array<StackTraceElement> = Thread.currentThread().stackTrace,
    ): ItemKey? {
        current()?.let { return it }
        io.github.aoguai.sesameag.core.catalog.ItemCatalog.matchByStack(stack)?.let { return it }
        return fallbackModel?.takeIf { it.isNotBlank() }?.let { ItemKey.model(it) }
    }

    /** 清理当前线程上下文（任务结束/取消时调用，避免线程复用串味）。 */
    @JvmStatic
    fun clear() {
        frame.remove()
    }

    /** 当前嵌套深度，仅用于诊断。 */
    @JvmStatic
    fun depth(): Int {
        var count = 0
        var cursor = frame.get()
        while (cursor != null) {
            count++
            cursor = cursor.parent
        }
        return count
    }
}
