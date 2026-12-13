package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.RootShell
import com.tongluosao.gallerysync.core.RootUnavailableException
import com.tongluosao.gallerysync.core.ShellResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后端识别的单测：判据是运行时能力，输出只允许两种结论。
 *
 * <p>最要紧的一条是"探测不出来就按 LEGACY"：把 OS1 误判成 OS4 会往一个没人读的
 * config.json 里写设置，用户看到开关开着、备份却根本没跑。
 */
class BackendProfileTest {

    private class FakeShell(private val result: ShellResult) : RootShell {
        override fun exec(script: String, stdin: String?): ShellResult = result
    }

    @Test
    fun nativeWhenModuleLibraryIsPresent() {
        val evidence = RootBackendProbe.parse("native\nmark=mgsnative_lib\n")
        assertEquals(DeviceBackend.NATIVE, evidence.backend)
        assertEquals(RootBackendProbe.MARK_NATIVE_LIB, evidence.reason)
        assertTrue(evidence.isNative)
    }

    @Test
    fun nativeWhenGalleryIsDartAot() {
        val evidence = RootBackendProbe.parse("native\nmark=dart_aot")
        assertEquals(DeviceBackend.NATIVE, evidence.backend)
        assertEquals(RootBackendProbe.MARK_DART_AOT, evidence.reason)
    }

    @Test
    fun legacyWhenGalleryIsJavaRuntime() {
        val evidence = RootBackendProbe.parse("legacy\nmark=java_runtime")
        assertEquals(DeviceBackend.LEGACY, evidence.backend)
        assertEquals(RootBackendProbe.MARK_JAVA, evidence.reason)
        assertFalse(evidence.isNative)
    }

    @Test
    fun garbageOutputFallsBackToLegacyWithReason() {
        assertEquals(DeviceBackend.LEGACY, RootBackendProbe.parse("").backend)
        assertEquals(RootBackendProbe.REASON_PROBE_FAILED, RootBackendProbe.parse("").reason)
        // 有结论没标记：仍然采用结论，reason 给默认标记，别让界面显示空字符串
        assertEquals(RootBackendProbe.MARK_NATIVE_LIB, RootBackendProbe.parse("native").reason)
        assertEquals(DeviceBackend.LEGACY, RootBackendProbe.parse("syntax error").backend)
    }

    @Test
    fun probeReportsMissingRootWithoutThrowing() {
        val probe = RootBackendProbe(object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult =
                throw RootUnavailableException("su_missing")
        }, engineListening = { false })
        val evidence = probe.probe()
        assertEquals(DeviceBackend.LEGACY, evidence.backend)
        assertEquals(RootBackendProbe.REASON_NO_ROOT, evidence.reason)
    }

    @Test
    fun probeReportsNonZeroExit() {
        val probe = RootBackendProbe(FakeShell(ShellResult(1, "")), engineListening = { false })
        assertEquals(RootBackendProbe.REASON_PROBE_FAILED, probe.probe().reason)
    }

    /**
     * 真机教训（H4 / KernelSU）：模块 App 自己 su 被拒，root 一路拿不到，于是原生机型被
     * 显示成"相册：Java 版"，SettingsMirror 一次都不镜像。引擎状态端口不需要 root，
     * 只要它在监听就必须判 NATIVE。
     */
    @Test
    fun enginePortRescuesNativeWhenRootIsDenied() {
        val denied = RootBackendProbe(object : RootShell {
            override fun exec(script: String, stdin: String?): ShellResult =
                throw RootUnavailableException("su_denied")
        }, engineListening = { true })
        val evidence = denied.probe()
        assertEquals(DeviceBackend.NATIVE, evidence.backend)
        assertEquals(RootBackendProbe.REASON_ENGINE_PORT, evidence.reason)
    }

    @Test
    fun enginePortRescuesNativeWhenScriptExitsNonZero() {
        val probe = RootBackendProbe(FakeShell(ShellResult(1, "")), engineListening = { true })
        assertEquals(DeviceBackend.NATIVE, probe.probe().backend)
    }

    @Test
    fun enginePortBeatsLegacyVerdict() {
        // root 在、三档证据都没命中（库被换走），但引擎端口通 → 仍是原生
        val probe = RootBackendProbe(
            FakeShell(ShellResult(0, "legacy\nmark=java_runtime")),
            engineListening = { true }
        )
        assertEquals(DeviceBackend.NATIVE, probe.probe().backend)
        assertEquals(RootBackendProbe.REASON_ENGINE_PORT, probe.probe().reason)
    }

    @Test
    fun enginePortNeverFiresWhenNothingListens() {
        // OS1 上没有引擎端口：不能因为"没 root"就误判成原生
        val probe = RootBackendProbe(
            FakeShell(ShellResult(0, "legacy\nmark=java_runtime")),
            engineListening = { false }
        )
        assertEquals(DeviceBackend.LEGACY, probe.probe().backend)
        assertEquals(RootBackendProbe.MARK_JAVA, probe.probe().reason)
    }


    @Test
    fun probeUsesTheScriptOnSuccess() {
        val probe = RootBackendProbe(
            FakeShell(ShellResult(0, "legacy\nmark=java_runtime")),
            engineListening = { false }
        )
        assertEquals(DeviceBackend.LEGACY, probe.probe().backend)
        // 脚本必须是只读的：识别后端不该顺手改相册目录
        assertTrue(RootBackendProbe.DETECT_SCRIPT.contains("[ -e "))
        assertFalse(RootBackendProbe.DETECT_SCRIPT.contains("rm -"))
        assertFalse(RootBackendProbe.DETECT_SCRIPT.contains("mkdir"))
    }

    @Test
    fun routerMirrorsConfigOnlyOnNative() {
        assertEquals(listOf(BackendRouter.STORE_PREFS), BackendRouter.stores(DeviceBackend.LEGACY))
        assertEquals(
            listOf(BackendRouter.STORE_PREFS, BackendRouter.STORE_CONFIG),
            BackendRouter.stores(DeviceBackend.NATIVE)
        )
        assertFalse(BackendRouter.needsConfigMirror(DeviceBackend.LEGACY))
        assertTrue(BackendRouter.needsConfigMirror(DeviceBackend.NATIVE))
        // 前端只用这一个谓词决定"这行灰不灰"，两种后端加起来才是完整功能集
        assertTrue(BackendRouter.nativeOnly(DeviceBackend.LEGACY))
        assertFalse(BackendRouter.nativeOnly(DeviceBackend.NATIVE))
    }
}
