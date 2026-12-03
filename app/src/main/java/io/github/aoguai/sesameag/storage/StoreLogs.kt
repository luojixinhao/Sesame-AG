package io.github.aoguai.sesameag.storage

import android.os.ParcelFileDescriptor
import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.util.Logback
import io.github.aoguai.sesameag.util.LogCatalog
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

object StoreLogs {
    private const val MAX_TAIL_LINES = 500
    private const val MAX_TAIL_BYTES = 256 * 1024

    fun open(channel: String, processName: String): ParcelFileDescriptor {
        PrivateStorage.requireReady()
        require(channel in LogCatalog.loggerNames() + listOf("other", "captcha"))
        val suffix = if (processName == General.PACKAGE_NAME) null else processName.removePrefix("${General.PACKAGE_NAME}:").also {
            require(it.startsWith("lite") && it.length > 4 && it.drop(4).all(Char::isDigit))
        }
        var logger = Logback.remoteLogger(channel, suffix)
        val pipe = ParcelFileDescriptor.createReliablePipe()
        // 日志流会随宿主长驻，阻塞读取不能占用首页和导出共用的 IO 线程池。
        try {
            thread(isDaemon = true, name = "SesameStoreLog-$channel") {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader(Charsets.UTF_8).use { reader ->
                        reader.forEachLine { line ->
                            if (!logger.iteratorForAppenders().hasNext()) logger = Logback.remoteLogger(channel, suffix)
                            logger.info("{}", line)
                        }
                    }
                } catch (failure: Exception) {
                    android.util.Log.e("StoreLogs", "Log stream closed", failure)
                }
            }
        } catch (failure: Throwable) {
            pipe.forEach { runCatching { it.close() } }
            throw failure
        }
        return pipe[1]
    }

    /** [LOCAL FEATURE] 读取日志通道当前文件的末尾若干行，供宿主状态导出与 dashboard 使用。 */
    fun readTail(channel: String, maxLines: Int): String {
        PrivateStorage.requireReady()
        require(channel in LogCatalog.loggerNames() + listOf("other", "captcha"))
        val lines = maxLines.coerceIn(1, MAX_TAIL_LINES)
        val file = File(File(PrivateStorage.root, "log"), LogCatalog.fileName(channel))
        if (!file.isFile) return ""
        return runCatching { readLastLines(file, lines) }.getOrDefault("")
    }

    private fun readLastLines(file: File, maxLines: Int): String =
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length <= 0L) return ""
            val start = (length - MAX_TAIL_BYTES).coerceAtLeast(0L)
            raf.seek(start)
            val buffer = ByteArray((length - start).toInt())
            raf.readFully(buffer)
            var text = String(buffer, Charsets.UTF_8)
            // 从文件中间开始读取时丢弃可能被截断的首行。
            if (start > 0L) text = text.substringAfter('\n', "")
            text.lineSequence()
                .filter { it.isNotBlank() }
                .toList()
                .takeLast(maxLines)
                .joinToString("\n")
        }
}
