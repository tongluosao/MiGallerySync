package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * root 自检：每一条结论都必须来自某一步的真实输出，不能"看起来没问题就报成功"。
 *
 * <p>这里用假 shell 覆盖三种真机形态：看不见相册目录（H4 的 HyperOS）、看见但写不进去、
 * 以及一切正常。真机自检的截图与这份断言对应同一份代码。
 *
 * <p>另外覆盖 F6 的两个关键行为：每一行必须在下一步开始前就回调出去（UI 才能逐行渲染），
 * 以及 su 卡住/预算用尽时必须给出明确的"超时"行而不是让界面停在半路。
 */
class RootSelfCheckTest {

    private class FakeShell(
        private val onExec: (String, String?) -> ShellResult,
        private val onRaw: (String) -> ShellResult = { ShellResult(0, "") }
    ) : RootShell {

        val scripts = ArrayList<String>()

        override fun exec(script: String, stdin: String?): ShellResult {
            scripts += script
            return onExec(script, stdin)
        }

        override fun execRaw(script: String): ShellResult = onRaw(script)
    }

    private fun check(shell: RootShell) = RootSelfCheck(shell = shell, store = NativeConfigStore(shell = shell))

    private fun valueOf(lines: List<RootSelfCheck.Line>, label: String): String =
        requireNotNull(lines.firstOrNull { it.label == label }) { "missing line " + label }.value

    /** 一切正常的假 shell：id/目录/读配置/写探测全都给出真机上见过的输出 */
    private fun healthyShell(): FakeShell = FakeShell(
        onExec = { script, _ ->
            when {
                script == "id" -> ShellResult(0, "uid=0(root) gid=0(root)\n")
                script.contains("ls -ld") -> ShellResult(0, "drwx------ 2 u0_a274 u0_a274 4096 2026-12-13 /data/x")
                script.contains(".root_probe") -> ShellResult(0, "mgs")
                else -> ShellResult(0, NativeConfigScript.MISSING_MARKER)
            }
        },
        onRaw = { ShellResult(0, "__mgs_ns_visible__") }
    )

    @Test
    fun reportsRootIdentityFromSuOutput() {
        val shell = FakeShell(onExec = { _, _ -> ShellResult(0, "uid=0(root) gid=0(root)\n") })
        val lines = check(shell).run()
        assertEquals("uid=0(root) gid=0(root)", valueOf(lines, "root 通道"))
    }

    @Test
    fun missingSuIsReportedInsteadOfCrashing() {
        val shell = object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult =
                throw RootUnavailableException("su_missing")
        }
        val lines = check(shell).run()
        assertEquals("不可用：su_missing", valueOf(lines, "root 通道"))
    }

    @Test
    fun hiddenDataDirectoryIsReportedAsHidden() {
        val shell = FakeShell(
            onExec = { _, _ -> ShellResult(0, NativeConfigScript.MISSING_MARKER) },
            onRaw = { ShellResult(0, RootSelfCheckHiddenMarker()) }
        )
        val lines = check(shell).run()
        assertTrue(valueOf(lines, "数据目录命名空间").contains("被隐藏"))
    }

    @Test
    fun visibleDataDirectoryIsReportedAsVisible() {
        val shell = FakeShell(
            onExec = { _, _ -> ShellResult(0, NativeConfigScript.MISSING_MARKER) },
            onRaw = { ShellResult(0, "__mgs_ns_visible__") }
        )
        assertTrue(valueOf(check(shell).run(), "数据目录命名空间").contains("可见"))
    }

    @Test
    fun probeWriteSuccessNeedsTheEchoedBytes() {
        val shell = FakeShell(onExec = { script, _ ->
            when {
                script == "id" -> ShellResult(0, "uid=0(root)")
                script.contains(".root_probe") -> ShellResult(0, "mgs")
                else -> ShellResult(0, NativeConfigScript.MISSING_MARKER)
            }
        })
        assertTrue(valueOf(check(shell).run(), "目录写入").contains("写入成功"))
    }

    @Test
    fun probeWriteZeroExitWithoutOutputIsNotSuccess() {
        // 真机上的症状就是这样：exit=0 但内容没落地，绝不能报成功
        val shell = FakeShell(onExec = { script, _ ->
            when {
                script == "id" -> ShellResult(0, "uid=0(root)")
                script.contains(".root_probe") -> ShellResult(0, "")
                else -> ShellResult(0, NativeConfigScript.MISSING_MARKER)
            }
        })
        assertTrue(valueOf(check(shell).run(), "目录写入").contains("读回内容不符"))
    }

    @Test
    fun readFailureCarriesTheReason() {
        val shell = FakeShell(onExec = { script, _ ->
            when {
                script == "id" -> ShellResult(0, "uid=0(root)")
                script.contains("cat") -> ShellResult(NativeConfigScript.EXIT_WRITE, "")
                else -> ShellResult(0, "")
            }
        })
        assertTrue(valueOf(check(shell).run(), "config.json 读取").startsWith("读不到："))
    }

    /**
     * F6 的核心回归：不能等 5 步全跑完才更新界面。
     *
     * <p>假 shell 在每次被调用时记录"界面已经收到几行"：如果是流式回调，
     * 第 N 步开始时前面 N-1 行已经交出去了；如果攒到最后一次赋值，这个序列会全是 0。
     */
    @Test
    fun everyStepIsEmittedBeforeTheNextOneStarts() {
        val emitted = ArrayList<RootSelfCheck.Line>()
        val deliveredBeforeEachCall = ArrayList<Int>()
        val shell = object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult {
                deliveredBeforeEachCall += emitted.size
                return when {
                    script == "id" -> ShellResult(0, "uid=0(root)")
                    script.contains("ls -ld") -> ShellResult(0, "drwx------")
                    script.contains(".root_probe") -> ShellResult(0, "mgs")
                    else -> ShellResult(0, NativeConfigScript.MISSING_MARKER)
                }
            }

            override fun execRaw(script: String): ShellResult {
                deliveredBeforeEachCall += emitted.size
                return ShellResult(0, "__mgs_ns_visible__")
            }
        }

        val lines = RootSelfCheck(shell = shell, store = NativeConfigStore(shell = shell))
            .run { line -> emitted += line }

        assertEquals(
            listOf("root 通道", "数据目录命名空间", "config.json 读取", "目录与属主", "目录写入"),
            lines.map { it.label }
        )
        assertEquals(5, lines.size)
        assertEquals(lines, emitted)
        // 每一步执行时，前面的结论都已经交给 UI 了
        assertEquals(listOf(0, 1, 2, 3, 4), deliveredBeforeEachCall)
    }

    /** F6：su 超时不是"没有 root"，每一项都要明确报超时，而不是停在第一行 */
    @Test
    fun everyStepReportsTimeoutInsteadOfHanging() {
        val shell = object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult =
                throw RootUnavailableException(ROOT_TIMEOUT)

            override fun execRaw(script: String): ShellResult =
                throw RootUnavailableException(ROOT_TIMEOUT)
        }
        val lines = RootSelfCheck(shell = shell, store = NativeConfigStore(shell = shell)).run()
        assertEquals(5, lines.size)
        for (line in lines) {
            assertTrue(line.label + " -> " + line.value, line.value.startsWith("超时："))
        }
    }

    /** 预算用尽时不再逐个等满：剩下的项直接给出"未执行"的超时行 */
    @Test
    fun exhaustedBudgetSkipsRemainingStepsWithoutTouchingTheShell() {
        var calls = 0
        val shell = object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult {
                calls++
                return ShellResult(0, "")
            }

            override fun execRaw(script: String): ShellResult {
                calls++
                return ShellResult(0, "")
            }
        }
        val lines = RootSelfCheck(
            shell = shell,
            store = NativeConfigStore(shell = shell),
            totalBudgetMs = 0
        ).run()
        assertEquals(5, lines.size)
        assertEquals(0, calls)
        for (line in lines) {
            assertTrue(line.value, line.value.startsWith("超时："))
        }
    }

    /** 意外的运行时异常也只占一行，后面的检查照常执行 */
    @Test
    fun unexpectedFailureOnlyCostsOneLine() {
        val shell = object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult = when {
                script == "id" -> ShellResult(0, "uid=0(root)")
                script.contains("ls -ld") -> ShellResult(0, "drwx------")
                script.contains(".root_probe") -> ShellResult(0, "mgs")
                else -> ShellResult(0, NativeConfigScript.MISSING_MARKER)
            }

            override fun execRaw(script: String): ShellResult = throw IllegalStateException("boom")
        }
        val lines = RootSelfCheck(shell = shell, store = NativeConfigStore(shell = shell)).run()
        assertEquals(5, lines.size)
        assertEquals("异常：boom", valueOf(lines, "数据目录命名空间"))
        assertTrue(valueOf(lines, "目录写入").contains("写入成功"))
    }

    private fun RootSelfCheckHiddenMarker(): String = "__mgs_ns_hidden__"
}
