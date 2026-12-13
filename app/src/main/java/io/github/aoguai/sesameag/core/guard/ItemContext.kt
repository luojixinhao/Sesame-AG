package io.github.aoguai.sesameag.core.guard

import io.github.aoguai.sesameag.core.catalog.ItemKey
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext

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
     * [LOCAL FEATURE] 协程上下文元素。
     *
     * `ThreadLocal` 在挂起后恢复执行时可能落到另一条线程，单纯 set/remove 会让归因丢失，
     * 甚至把帧残留在旧线程上。用 [ThreadContextElement] 在每次恢复时重新装入、切走时还原，
     * 才能让长流程（芝麻炼金/芝麻树等）内部的 RPC 始终带上正确的小项。
     */
    private class Element(
        private val itemKey: ItemKey,
    ) : ThreadContextElement<Frame?>, AbstractCoroutineContextElement(Element) {
        companion object Key : CoroutineContext.Key<Element>

        override fun updateThreadContext(context: CoroutineContext): Frame? {
            val previous = frame.get()
            frame.set(Frame(itemKey, previous))
            return previous
        }

        override fun restoreThreadContext(
            context: CoroutineContext,
            oldState: Frame?,
        ) {
            if (oldState == null) frame.remove() else frame.set(oldState)
        }
    }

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
     * 内部通过 [Element] 跟随协程线程切换，长流程中的 RPC 不会在挂起后丢掉归因。
     */
    @JvmStatic
    suspend fun <T> withSuspend(
        key: ItemKey,
        block: suspend () -> T,
    ): T = withContext(Element(key)) { block() }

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
     * 归因：优先取显式上下文，其次调用栈。
     *
     * [LOCAL FEATURE] 不再回退到 `fallbackModel` 的大项级键：风控屏蔽要求精确到小项，
     * 回退成大项会让一个功能的风控拖停整个模块。无法定位时返回 null，由调用方只记日志。
     *
     * @param fallbackModel 保留参数以兼容既有调用点
     * @param stack 调用栈，默认取当前线程
     */
    @JvmStatic
    fun resolve(
        fallbackModel: String? = null,
        stack: Array<StackTraceElement> = Thread.currentThread().stackTrace,
    ): ItemKey? {
        val explicit = current()
        if (explicit != null && !explicit.isModelLevel) return explicit
        // [LOCAL FEATURE] 大项级兜底不能压掉调用栈里的精确匹配，
        // 否则响应阶段明明能定位到小项，也会停在“未归因”。
        val fromStack = runCatching {
            io.github.aoguai.sesameag.core.catalog.ItemCatalog.matchByStack(stack)
        }.getOrNull()
        return when {
            fromStack == null -> explicit
            explicit == null -> fromStack
            fromStack.model == explicit.model -> fromStack
            else -> explicit
        }
    }

    /**
     * [LOCAL FEATURE] 在 **RPC 发起线程** 上捕获归因，随请求带到响应处理阶段。
     *
     * 响应回调通常在宿主/网络线程执行，此时再扫调用栈只剩桥接框架，
     * 共用查询接口（queryHomePage/enterFarm 等）就永远无法定位到具体小项。
     * 请求发起时业务调用栈仍在，可以先固定下来：
     *
     * 1. 显式小项上下文优先；
     * 2. 否则用调用栈在目录里反查小项（同一大项内才采用，避免误归因）；
     * 3. 都没有时保留显式大项，至少能确定模块。
     */
    @JvmStatic
    fun captureForRpc(
        stack: Array<StackTraceElement> = Thread.currentThread().stackTrace,
    ): ItemKey? {
        val explicit = current()
        if (explicit != null && !explicit.isModelLevel) return explicit
        val fromStack = runCatching {
            io.github.aoguai.sesameag.core.catalog.ItemCatalog.matchByStack(stack)
        }.getOrNull()
        return when {
            explicit == null -> fromStack
            fromStack == null || fromStack.isModelLevel -> explicit
            fromStack.model == explicit.model -> fromStack
            else -> explicit
        }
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
