package com.tongluosao.gallerysync.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** 一次 root 命令的结果。stderr 已并进 stdout：只在失败时用于日志，绝不进 UI */
data class ShellResult(val exitCode: Int, val output: String) {

    val ok: Boolean
        get() = exitCode == 0
}

/**
 * su 不可用（设备没 root / 用户点了拒绝）或命令超时。
 *
 * <p>与"脚本执行失败"分开：前者要提示"本功能需要 root"，后者要看退出码，
 * 混成一个错误会让用户以为 root 掉了。
 */
class RootUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * [RootUnavailableException.message] 里的超时短令牌。
 *
 * <p>超时与"没有 root"必须能区分：自检要把超时翻译成"卡住/没返回"，
 * 而不是让用户以为 root 掉了。单测与 [RootSelfCheck] 都按这个常量判断。
 */
internal const val ROOT_TIMEOUT = "shell_timeout"

/** root 命令执行器。抽成接口是为了让配置读写在 JVM 单测里能假造，不依赖真设备 */
interface RootShell {

    fun exec(script: String, stdin: String? = null): ShellResult

    /**
     * 不切挂载命名空间，直接在本进程的命名空间里跑。
     *
     * <p>只给"运行诊断"里的自检用：Android 15+/HyperOS 会把别的应用的 {@code /data/data}
     * 目录从 App 的挂载命名空间里摘掉（H4 上只剩自己和白名单），自检要把这件事显示出来，
     * 就不能用 [exec] 自动套 namespace。
     */
    fun execRaw(script: String): ShellResult = exec(script, null)
}

/**
 * 用 {@code su -c <script>} 执行一段 shell。
 *
 * <p>脚本本身由 [NativeConfigScript] 生成（路径已校验并加引号），这里只负责把
 * stdin 喂进去、把 stdout 收回来。su 通过管道把 stdin 原样交给子 shell，
 * 所以 {@code cat > file} 这种"用管道写文件"的写法可用：不需要 App 的缓存目录当
 * 中转站，也就不会在 data 分区上留一份含配置的临时文件。
 *
 * <p><b>输出必须与等待同时进行。</b>管道的缓冲只有 64 KiB（Android 的 pipe 更小），
 * 如果先 {@code waitFor} 再读 stdout，命令输出一旦超过缓冲，子进程写不进去、父进程又在
 * 等它退出，双方就会互等死锁，直到超时才被强杀。H4 的"自检卡在首行"正是这种形状
 * （su → nsenter → sh 每一层都可能带出额外输出）。这里给 stdout/stderr 各起一个排空线程，
 * 主线程只负责写 stdin 和带截止时间的 {@code waitFor}；进程退出后再给排空线程一个
 * 明确的短上限，绝不无限 join。
 */
class SuRootShell(
    private val binary: String = "su",
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val nsenter: String = DEFAULT_NSENTER,
    /**
     * 起进程的入口。生产代码永远走默认的 ProcessBuilder；单测塞一个假 [Process]
     * 就能复现"大输出死锁 / 永不退出"两种真机故障，而不要求宿主机器上有 su。
     */
    private val spawn: (String) -> Process = { script ->
        ProcessBuilder(binary, "-c", script)
            .redirectErrorStream(true)
            .start()
    }
) : RootShell {

    /**
     * 是否给脚本套 {@code nsenter -t 1 -m}。
     *
     * <p>Android 15+/HyperOS 的 App 挂载命名空间里看不到别的应用的 {@code /data/data/<pkg>}
     * （H4 实测只剩自己与白名单），root 也救不了：{@code su} 只是在同一个命名空间里换个 uid。
     * 相册的引擎目录因此"可见但不存在"，mkdir/写盘全失败。先套 init 的命名空间，
     * 发现 nsenter 不可用（127）就退回直接执行，并记住这个决定。
     */
    private var useNamespace = true

    override fun exec(script: String, stdin: String?): ShellResult {
        if (useNamespace) {
            val moved = start(wrap(script), stdin)
            if (moved.exitCode != EXIT_NOT_FOUND) return moved
            useNamespace = false
        }
        return start(script, stdin)
    }

    override fun execRaw(script: String): ShellResult = start(script, null)

    private fun wrap(script: String): String = nsenter + " -- sh -c " + quote(script)

    /** 单引号包裹：脚本里没有单引号，但仍然按 POSIX 规则转义，别让路径里的字符变成命令 */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun start(script: String, stdin: String?): ShellResult {
        val process = try {
            spawn(script)
        } catch (io: IOException) {
            // 没有 su 二进制就是没有 root：这是最常见的一种"不可用"，单独报
            throw RootUnavailableException(SU_MISSING, io)
        }

        val sink = TextSink()
        // 先起排空线程，再等退出：顺序反过来就是管道写满后的死锁
        val reader = thread("mgs-su-out") {
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(READ_BUFFER_BYTES)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sink.append(buffer, count)
                    }
                }
            } catch (_: IOException) {
                // 超时被强杀 / 管道被关：已经读到的部分仍然有效，不要吞掉成空结果
            }
        }

        val writer = if (stdin == null) {
            closeQuietly(process.outputStream)
            null
        } else {
            thread("mgs-su-in") {
                try {
                    process.outputStream.use { sinkStream ->
                        sinkStream.write(stdin.toByteArray(Charsets.UTF_8))
                    }
                } catch (_: IOException) {
                    // 子进程不读 stdin 就退出（例如 su 直接失败）时会 broken pipe，不算错误
                }
            }
        }

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw RootUnavailableException(SHELL_INTERRUPTED, interrupted)
        }
        if (!finished) {
            process.destroyForcibly()
            // 强杀后给排空线程一个短上限：既让已到的输出有机会落地，又绝不再陪它等第二个超时
            joinQuietly(reader, DRAIN_GRACE_MS)
            throw RootUnavailableException(ROOT_TIMEOUT)
        }
        // 进程已退出，但管道里可能还有没读完的尾巴；上限是固定的 500 ms，不会叠加出第二个超时
        joinQuietly(reader, DRAIN_GRACE_MS)
        writer?.let { joinQuietly(it, DRAIN_GRACE_MS) }
        return ShellResult(process.exitValue(), sink.text())
    }

    private fun thread(name: String, block: () -> Unit): Thread =
        Thread({ block() }, name).apply {
            isDaemon = true
            start()
        }

    /** join 的可中断版本：调用方线程被中断时保留中断标记，不让 InterruptedException 逃出接口 */
    private fun joinQuietly(thread: Thread, millis: Long) {
        try {
            thread.join(millis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun closeQuietly(stream: OutputStream) {
        try {
            stream.close()
        } catch (_: IOException) {
            // stdin 已经关了：没有可做的事
        }
    }

    /** 读线程与主线程共享的输出缓冲：读线程只在 append 时持锁，主线程取快照 */
    private class TextSink {

        private val bytes = ByteArrayOutputStream()

        fun append(buffer: ByteArray, count: Int) {
            synchronized(bytes) { bytes.write(buffer, 0, count) }
        }

        fun text(): String = synchronized(bytes) { String(bytes.toByteArray(), Charsets.UTF_8) }
    }

    private companion object {

        const val DEFAULT_TIMEOUT_MS = 15_000L

        /** 进程退出/强杀后等待管道排空的上限：只等"已在路上"的字节，不是第二次超时 */
        const val DRAIN_GRACE_MS = 500L

        const val READ_BUFFER_BYTES = 8 * 1024

        /** toybox/toybox-lite 都按这个退出码报"没有这个命令" */
        const val EXIT_NOT_FOUND = 127

        const val DEFAULT_NSENTER = "nsenter -t 1 -m"

        const val SU_MISSING = "su_missing"

        const val SHELL_INTERRUPTED = "shell_interrupted"
    }
}
