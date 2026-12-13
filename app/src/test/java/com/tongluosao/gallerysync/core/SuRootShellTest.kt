package com.tongluosao.gallerysync.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6 回归：su 的输出必须边跑边排空。
 *
 * <p>真机症状是「自检只出第一行就卡住 60 s」。这里的假进程复刻了最关键的两种形态：
 * 1. 输出比管道缓冲大——先 waitFor 再读会双方互等，必须由读线程并发排空；
 * 2. 进程永不退出——必须在 timeout 附近被强杀并抛出可识别的超时，而不是挂死调用线程。
 *
 * <p>假进程通过 [SuRootShell] 的 spawn 口子注入，所以不依赖宿主机器上有没有 su。
 */
class SuRootShellTest {

    /** 只实现 SuRootShell 用到的那几个方法：管道 + 退出/超时均由测试控制 */
    private class FakeProcess(
        private val stdout: InputStream,
        private val exit: Int = 0,
        private val completion: CountDownLatch? = null
    ) : Process() {

        val stdinBytes = ByteArrayOutputStream()
        var stdinClosed = false
        var destroyed = false

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                stdinBytes.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                stdinBytes.write(b, off, len)
            }

            override fun close() {
                stdinClosed = true
            }
        }

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            completion?.await()
            return exit
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
            completion?.await(timeout, unit) ?: true

        override fun exitValue(): Int = exit

        override fun destroy() {
            destroyed = true
        }

        override fun destroyForcibly(): Process {
            destroyed = true
            return this
        }
    }

    /**
     * 512 KiB 输出：远超 64 KiB 管道缓冲。
     *
     * <p>如果实现先 waitFor 再读，写线程会在缓冲写满后阻塞，waitFor 只能等到超时；
     * 并发排空时进程正常退出，输出必须一个字节不少地收回。
     */
    @Test
    fun largeOutputIsDrainedWhileTheProcessRuns() {
        val payload = ByteArray(512 * 1024) { 'x'.code.toByte() }
        val writerDone = CountDownLatch(1)
        val pipedOut = PipedOutputStream()
        val stdout = PipedInputStream(pipedOut, 64 * 1024)
        Thread({
            try {
                pipedOut.use { it.write(payload) }
            } finally {
                writerDone.countDown()
            }
        }, "fake-su-writer").apply {
            isDaemon = true
            start()
        }
        val process = FakeProcess(stdout, exit = 0, completion = writerDone)

        val result = SuRootShell(timeoutMs = 5_000, spawn = { process }).exec("cat big")

        assertEquals(0, result.exitCode)
        assertEquals(payload.size, result.output.length)
        assertTrue(process.stdinClosed)
        assertEquals(0L, writerDone.count)
    }

    /** 永不退出的 su：必须在 timeout 附近返回 shell_timeout，并强杀进程 */
    @Test
    fun processThatNeverFinishesHitsTheTimeoutAndIsKilled() {
        val never = CountDownLatch(1)
        val process = FakeProcess(ByteArrayInputStream(ByteArray(0)), completion = never)
        val startedAt = System.nanoTime()

        val failure = try {
            SuRootShell(timeoutMs = 300, spawn = { process }).execRaw("id")
            null
        } catch (unavailable: RootUnavailableException) {
            unavailable
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertNotNull("超时必须以 RootUnavailableException 结束", failure)
        assertEquals(ROOT_TIMEOUT, failure!!.message)
        assertTrue("超时后必须强杀子进程", process.destroyed)
        assertTrue("必须遵守超时上限，实际 " + elapsedMs + " ms", elapsedMs < 3_000)
    }

    /** stdin 要原样喂给 su 并关闭：写配置靠的就是这条管道 */
    @Test
    fun stdinIsForwardedAndClosed() {
        val process = FakeProcess(ByteArrayInputStream("ok".toByteArray()))
        val result = SuRootShell(timeoutMs = 5_000, spawn = { process })
            .exec("cat > config.json", stdin = "{\"mode\":\"upload\"}")

        assertEquals("ok", result.output)
        assertEquals("{\"mode\":\"upload\"}", String(process.stdinBytes.toByteArray(), Charsets.UTF_8))
        assertTrue(process.stdinClosed)
    }

    /** nsenter 缺失（127）时退回直接执行，并且记住这个决定，后面不再多起一次进程 */
    @Test
    fun nsenterIsDroppedAfterExit127() {
        val seen = ArrayList<String>()
        val shell = SuRootShell(timeoutMs = 5_000, spawn = { script ->
            seen += script
            when (seen.size) {
                1 -> FakeProcess(
                    ByteArrayInputStream("nsenter: inaccessible or not found\n".toByteArray()),
                    exit = 127
                )
                else -> FakeProcess(ByteArrayInputStream("uid=0(root)\n".toByteArray()))
            }
        })

        assertEquals(0, shell.exec("id").exitCode)
        assertEquals(2, seen.size)
        assertTrue("第一次必须先试 nsenter: " + seen[0], seen[0].startsWith("nsenter -t 1 -m -- sh -c "))
        assertEquals("id", seen[1])

        shell.exec("id")
        assertEquals(3, seen.size)
        assertEquals("id", seen[2])
    }

    /** 自检的"命名空间可见性"必须不套 nsenter，否则结论永远是被隐藏 */
    @Test
    fun execRawNeverWrapsWithNsenter() {
        val seen = ArrayList<String>()
        val shell = SuRootShell(spawn = { script ->
            seen += script
            FakeProcess(ByteArrayInputStream(ByteArray(0)))
        })

        shell.execRaw("if [ -d /data/x ]; then echo visible; fi")

        assertEquals(listOf("if [ -d /data/x ]; then echo visible; fi"), seen)
    }
}
