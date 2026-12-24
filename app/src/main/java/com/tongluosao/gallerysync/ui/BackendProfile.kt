package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeStatusClient
import com.tongluosao.gallerysync.core.RootShell
import com.tongluosao.gallerysync.core.RootUnavailableException
import com.tongluosao.gallerysync.core.SuRootShell
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 当前相册进程跑在哪套引擎上。
 *
 * <p>只有两档，因为模块只有两条真实路径：OS1/OS3 的 ART + Java hook（模块本体在相册进程里
 * 跑，设置写 SharedPreferences），和 OS4（HyperOS 4）的 Dart AOT + {@code libmgsnative.so}
 * 原生引擎（设置写 {@code files/mgs/config.json}）。
 *
 * <p>判据是**运行时能力**，不是 {@code Build.VERSION.SDK_INT}：同一台 A13 机可以装两种相册
 * （旧 ART 版 / 新原生版），同一个 A17 机也可能回退到旧版相册。按系统版本号分支会在跨版本、
 * 回退装、双开这几种真实场景里选错引擎，然后写错配置文件、界面显示假的"原生引擎"卡片。
 */
enum class DeviceBackend {
    /** OS1 / OS3：模块 Java hook + SharedPreferences */
    LEGACY,

    /** OS4：原生引擎 + config.json */
    NATIVE;

    val isNative: Boolean get() = this == NATIVE
}

/**
 * 一次探测的结论与依据。[reason] 直接显示在"引擎运行状态"里，出问题时能看出是"没有 root
 * 探测不了"还是"确实是 Java 版相册"，而不是含糊的"未知"。
 */
data class BackendEvidence(val backend: DeviceBackend, val reason: String) {
    val isNative: Boolean get() = backend.isNative
}

/**
 * 后端探测器。真机实现要读相册私有目录，必须借 root（[RootBackendProbe]）；
 * 单测直接给 [BackendEvidence]，界面逻辑不依赖探测手段。
 */
fun interface BackendProbe {
    fun probe(): BackendEvidence
}

/**
 * 用 root 看相册进程的真实构成：有没有模块推入的原生库、是不是 Dart AOT 包、有没有原生引擎的配置文件。
 *
 * <p>三档证据按强弱排序，命中即返回：
 * <ol>
 *   <li>{@code lib/libmgsnative.so} —— 模块为原生引擎推入的库，只可能出现在 OS4；</li>
 *   <li>APK 的 {@code lib/<abi>/libapp.so} —— Dart AOT 产物，Java 版相册没有；</li>
 *   <li>{@code files/mgs/config.json} —— 原生引擎的配置，只有它读写；</li>
 * </ol>
 * 都没有才判 LEGACY。第三档放在最后，是因为它是"后果"而不是"构成"，正常安装时也会被我们
 * 自己的映射写出来，不能让它单独盖过前两档。
 */
class RootBackendProbe(
    private val shell: RootShell = SuRootShell(),
    /**
     * 拿不到 root 时的第二判据：原生引擎有没有在本机 loopback 上开状态端口。
     *
     * <p>为什么必须留这条后路（真机教训）：KernelSU/Magisk 默认只给 shell 授权，模块 App
     * 自己 {@code su} 会被拒，于是 H4 上探测一路回 {@code no_root}，界面把原生机型显示成
     * "相册：Java 版"，而且 {@code SettingsMirror} 因为 {@code !isNative} 一次都不镜像 —— 
     * 用户在 OS4 上拨开关，config.json 纹丝不动。引擎的 /status 端口只 bind 127.0.0.1、
     * 任何应用都能连，是"引擎真的在跑"最直接、又完全不需要 root 的证据。
     */
    private val engineListening: () -> Boolean = { LoopbackEngineProbe().listening() }
) : BackendProbe {

    override fun probe(): BackendEvidence {
        val result = try {
            shell.exec(DETECT_SCRIPT)
        } catch (unavailable: RootUnavailableException) {
            return if (engineListening()) {
                BackendEvidence(DeviceBackend.NATIVE, reason = REASON_ENGINE_PORT)
            } else {
                BackendEvidence(DeviceBackend.LEGACY, reason = REASON_NO_ROOT)
            }
        }
        if (!result.ok) {
            return if (engineListening()) {
                BackendEvidence(DeviceBackend.NATIVE, reason = REASON_ENGINE_PORT)
            } else {
                BackendEvidence(DeviceBackend.LEGACY, reason = REASON_PROBE_FAILED)
            }
        }
        val evidence = parse(result.output)
        // root 在、但三档证据都没命中（例如库已被 LSPosed 换走）：只要引擎端口通，就还是原生。
        if (!evidence.isNative && engineListening()) {
            return BackendEvidence(DeviceBackend.NATIVE, reason = REASON_ENGINE_PORT)
        }
        return evidence
    }

    companion object {

        const val MARK_NATIVE_LIB = "mgsnative_lib"
        const val MARK_DART_AOT = "dart_aot"
        const val MARK_CONFIG = "config_json"
        const val MARK_JAVA = "java_runtime"

        const val REASON_NO_ROOT = "no_root"
        const val REASON_PROBE_FAILED = "probe_failed"

        /** 判据是"引擎的状态端口通"（见 [LoopbackEngineProbe]），不需要 root */
        const val REASON_ENGINE_PORT = "engine_port"

        private const val VERDICT_NATIVE = "native"
        private const val VERDICT_LEGACY = "legacy"
        private const val MARK_PREFIX = "mark="

        /**
         * 探测脚本：只读、无副作用、不依赖 toybox 的扩展选项。
         *
         * <p>不用 {@code readlink} 跟 {@code find}：前者在部分 ROM 上被裁剪，后者在 /data/app
         * 上会很慢；这里只做几次 {@code -e} 判断，几十毫秒出结果。
         */
        val DETECT_SCRIPT: String = listOf(
            "g=/data/data/com.miui.gallery",
            "if [ -e \"\$g/lib/libmgsnative.so\" ]; then echo native; echo mark=$MARK_NATIVE_LIB; exit 0; fi",
            "for l in /data/app/*/com.miui.gallery-*/lib/*; do",
            "  [ -d \"\$l\" ] || continue",
            "  if [ -e \"\$l/libapp.so\" ]; then echo native; echo mark=$MARK_DART_AOT; exit 0; fi",
            "done",
            "if [ -e \"\$g/files/mgs/config.json\" ]; then echo native; echo mark=$MARK_CONFIG; exit 0; fi",
            "echo legacy",
            "echo mark=$MARK_JAVA",
            "exit 0"
        ).joinToString("\n")

        /** 解析探测输出（纯函数，单测直接喂字符串） */
        fun parse(output: String): BackendEvidence {
            val tokens = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val verdict = tokens.firstOrNull()
            val mark = tokens.firstOrNull { it.startsWith(MARK_PREFIX) }?.removePrefix(MARK_PREFIX)
            val backend = if (verdict == VERDICT_NATIVE) DeviceBackend.NATIVE else DeviceBackend.LEGACY
            val reason = when {
                mark != null -> mark
                verdict == null -> REASON_PROBE_FAILED
                verdict == VERDICT_NATIVE -> MARK_NATIVE_LIB
                verdict == VERDICT_LEGACY -> MARK_JAVA
                else -> REASON_PROBE_FAILED
            }
            return BackendEvidence(backend, reason)
        }
    }
}

/**
 * 原生引擎的状态端口探针：连上即"引擎在跑"，不需要 root。
 *
 * <p>端口与引擎 {@code status.port} 的约定一致（39217 起顺延 10 个，见 HANDOVER §7.5）。
 * 只做 TCP 连接，不发任何 HTTP：连接成功就说明有进程在监听，不关心它怎么回话。
 * 单次连接超时 150ms、最多 10 个端口，最坏 1.5s 且跑在 Dispatchers.IO 上。
 */
class LoopbackEngineProbe(
    private val ports: IntRange = NativeStatusClient.PORTS,
    private val timeoutMs: Int = 150
) {
    fun listening(): Boolean = ports.any { port -> canConnect(port) }

    private fun canConnect(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    } catch (t: Throwable) {
        false
    }
}


/**
 * 同一个开关在两套后端下写到哪儿 —— 界面只认这一张表，别在 Composable 里各判断一次。
 *
 * <p>为什么 LEGACY 也要写 SharedPreferences 和（NATIVE 时）config.json 两份：模块被 LSPosed
 * 加载时，SharedPreferences 是它唯一的输入；而相册换了 Dart 版之后模块根本不启动，只有
 * config.json 生效。两份都写，界面切后端时行为连续，用户不用关心自己装的是哪套。
 */
object BackendRouter {

    const val STORE_PREFS = "prefs"
    const val STORE_CONFIG = "config_json"

    fun stores(backend: DeviceBackend): List<String> =
        if (backend.isNative) listOf(STORE_PREFS, STORE_CONFIG) else listOf(STORE_PREFS)

    /** 该后端是否要把设置镜像进 config.json */
    fun needsConfigMirror(backend: DeviceBackend): Boolean = backend.isNative

    /**
     * 只有原生引擎才提供的开关（删除同步、下载时自动优化照片、空间优化开关、调试探针…）。
     *
     * <p>LEGACY 下这些行不隐藏、不假装可用，而是显示成禁用 + 一句"本机由相册自带流程处理"，
     * 否则用户在两种手机上看到的设置项数量不一样，会以为功能丢了。
     */
    fun nativeOnly(backend: DeviceBackend): Boolean = !backend.isNative
}
