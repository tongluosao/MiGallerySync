package com.tongluosao.gallerysync.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tongluosao.gallerysync.core.Logger
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.NativePreviewStager
import com.tongluosao.gallerysync.core.SuRootShell
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "一键优化"之前的自动压图步骤（P2.8 的 App 侧）。
 *
 * <p>引擎只认 {@code <原图>.mgs-preview-src}，不会自己编码；所以每次点"开始优化"，先把候选
 * 原图压成预置文件，再发开始命令。否则命令发下去也是白跑：引擎按 {@code no_staged_preview}
 * 跳过全部候选，用户看到的是"优化完成、释放 0 字节"。
 *
 * <p>这一步是**阻塞的重活**（解码 + 编码 + 逐张 root 落位），所以：
 * <ul>
 *   <li>跑在 IO 上，界面只观察 [state]；</li>
 *   <li>跑完才回调 [start] 的 {@code onReady} 去发开始命令 —— 顺序反了就等于没压；</li>
 *   <li>LEGACY 直接跳过：[Unsupported] 让界面说"本机由相册自带流程处理"，不假装压过。</li>
 * </ul>
 */
class SlimStagingModel(
    private val io: CoroutineContext = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {

    sealed interface State {

        data object Idle : State

        data object Running : State

        /** 压完了：界面报"已生成 N 张 / 跳过 M 张" */
        data class Done(
            val staged: Int,
            val skipped: Int,
            val failed: Int,
            val bytes: Long
        ) : State

        /** 整轮没能开始（候选查询失败、缓存不可写、没有 root） */
        data class Failed(val reason: String) : State

        /** 本机是相册 Java 版，没有原生引擎消费预置图 */
        data object Unsupported : State
    }

    var state: State by mutableStateOf<State>(State.Idle)
        private set

    private var job: Job? = null

    /**
     * 跑一轮预置，结束后无论成败都调用 [onReady]（让"开始优化"照常发出去：压图失败不该把
     * 优化按钮变砖，引擎仍有它自己的老化/大小判定）。
     */
    fun start(context: Context, onReady: () -> Unit) {
        // 正在压图时再点一次不能立刻发开始命令：引擎会遇到半成品预置图，
        // 用户看到的是"优化完成、跳过一半"，所以重复触发直接忽略。
        if (job?.isActive == true) {
            return
        }
        job = scope.launch {
            state = State.Running
            val appContext = context.applicationContext
            val native = withContext(io) {
                try {
                    RootBackendProbe().probe().backend.isNative
                } catch (t: Throwable) {
                    Logger.w("staging_backend_probe_failed", t)
                    false
                }
            }
            if (!native) {
                state = State.Unsupported
                onReady()
                return@launch
            }
            val request = withContext(io) {
                // 预置策略与引擎共用 config.json 的 slim 节：界面上改过 2560/85 就按那套来
                val document = when (val read = NativeConfigStore().read()) {
                    is NativeConfigStore.Read.Present -> read.document
                    else -> null
                }
                NativePreviewStager.parseRequest(document)
            }
            val result = withContext(io) {
                try {
                    NativePreviewStager(
                        env = NativePreviewStager.AndroidEnv(appContext),
                        shell = SuRootShell()
                    ).stage(request)
                } catch (t: Throwable) {
                    Logger.w("staging_failed", t)
                    NativePreviewStager.Result(0, 0, 0, 0L, t.message ?: "failed")
                }
            }
            state = if (result.ok) {
                State.Done(result.staged, result.skipped, result.failed, result.bytes)
            } else {
                State.Failed(result.reason ?: "failed")
            }
            onReady()
        }
    }

    fun reset() {
        if (job?.isActive != true) state = State.Idle
    }

    fun close() {
        job?.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    private companion object {
        const val TAG = "MgsSlimStaging"
    }
}
