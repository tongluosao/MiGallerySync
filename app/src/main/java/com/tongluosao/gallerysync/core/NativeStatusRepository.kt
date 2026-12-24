package com.tongluosao.gallerysync.core

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 轮询节奏：正常 2s 一次，失败后 2s→4s→8s→… 直到 30s 封顶（STATUS-API v1 §4） */
object PollBackoff {

    const val NORMAL_MS = 2_000L

    /** 有传输在进行时更快刷新进度页（约 2 次/秒），空闲仍回到 [NORMAL_MS] 省电 */
    const val ACTIVE_MS = 500L

    const val MAX_MS = 30_000L

    /** 当前退避翻倍后的下一次等待；已到上限就停在上限 */
    fun next(current: Long): Long {
        if (current <= 0L) return NORMAL_MS
        val doubled = current * 2
        return if (doubled >= MAX_MS) MAX_MS else doubled
    }
}

enum class NativeStatusPhase {
    /** 还没拿到第一次结果 */
    DETECTING,

    /** 端口已锁定，status 可用 */
    ACTIVE,

    /** 没探测到引擎，或最近一次轮询失败 */
    UNAVAILABLE
}

/** 状态页要渲染的全部内容；lastUpdated 是本地时刻（毫秒），不是引擎时间 */
data class NativeStatusUiState(
    val phase: NativeStatusPhase = NativeStatusPhase.DETECTING,
    val status: NativeEngineStatus? = null,
    val port: Int? = null,
    val lastError: String? = null,
    val lastUpdated: Long? = null,
    /** 本次进程里已经交给相册扫描器的路径条数：让用户看到"恢复的图确实去索引了" */
    val restoredScanned: Int = 0
)

/**
 * 原生引擎状态的轮询器。
 *
 * <p>前台每 2s 拉一次；失败按 2s→4s→8s…30s 退避。页面不可见时调用 [pause] 停下，
 * 重新可见时 [start] 会立刻先探一次，不用等满一个间隔。引擎不在也只是一个状态：
 * 不抛错、不影响本模块其它页面。
 *
 * <p>HTTP 走 [io] 调度器；[loopDelay] / [clock] 可注入，单测因此不需要真实等待。
 */
class NativeStatusRepository(
    private val client: NativeStatusPoller = NativeStatusClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineContext = Dispatchers.IO,
    private val loopDelay: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** 恢复成功后触发相册索引；为 null 时只统计不扫描（单测与"没装相册"的场景） */
    private val restoredScanner: RestoredMediaScanner? = null,
    private val tracker: RestoredPathTracker = RestoredPathTracker()
) {

    private val _state = MutableStateFlow(NativeStatusUiState())

    val state: StateFlow<NativeStatusUiState> = _state.asStateFlow()

    @Volatile
    private var running = false

    private var job: Job? = null

    /** 下一次失败要等多久；成功一次立刻回到 2s */
    private var backoffMs = PollBackoff.NORMAL_MS

    /** 已交给扫描器的路径总数（跨轮询累加，只用于展示） */
    private var restoredScanned = 0

    /** 开始（或继续）轮询。已在跑时什么也不做 */
    fun start() {
        if (job?.isActive == true) return
        running = true
        job = scope.launch { loop() }
    }

    /** 页面不可见 / 退出：停下并丢掉当前这一轮，状态保留给下次显示 */
    fun pause() {
        running = false
        job?.cancel()
        job = null
    }

    /** "重试"按钮：立刻重探一次，并把退避重置回 2s */
    fun refresh() {
        pause()
        backoffMs = PollBackoff.NORMAL_MS
        start()
    }

    fun close() {
        pause()
    }

    private suspend fun loop() {
        while (running) {
            val wait = pollOnce()
            if (!running) break
            loopDelay(wait)
        }
    }

    /** 轮询一次并返回"下次最早何时再拉"。单测直接调它，不用起协程 */
    suspend fun pollOnce(): Long {
        val result = withContext(io) { client.poll() }
        val now = clock()
        return when (result) {
            is NativePollResult.Detected -> {
                backoffMs = PollBackoff.NORMAL_MS
                // 先触发索引再发状态：卡片上的"已索引 N 条"与同一次快照里的 restored 数对得上
                indexRestored(result.status)
                _state.value = NativeStatusUiState(
                    phase = NativeStatusPhase.ACTIVE,
                    status = result.status,
                    port = result.port,
                    lastError = null,
                    lastUpdated = now,
                    restoredScanned = restoredScanned
                )
                if (hasLiveTransfer(result.status)) PollBackoff.ACTIVE_MS else PollBackoff.NORMAL_MS
            }

            is NativePollResult.Unavailable -> {
                val wait = backoffMs
                backoffMs = PollBackoff.next(backoffMs)
                _state.value = NativeStatusUiState(
                    phase = NativeStatusPhase.UNAVAILABLE,
                    status = null,
                    port = client.cachedPort,
                    lastError = result.reason,
                    lastUpdated = now,
                    restoredScanned = restoredScanned
                )
                wait
            }
        }
    }

    /**
     * 任一车道有正在传输或 100% 后后台处理的任务时，进度页需要更密的状态刷新。
     * 只看聚合计数（不做字符串判断），上传与下载任一活跃即可；空闲/仅余等待或失败时不加速。
     */
    private fun hasLiveTransfer(status: NativeEngineStatus): Boolean {
        val upload = status.upload
        if ((upload?.running ?: 0L) > 0L || (upload?.postProcessing ?: 0L) > 0L) return true
        if ((status.queue?.uploading ?: 0L) > 0L) return true
        val download = status.download
        val counters = download?.counters
        return (counters?.active ?: 0L) > 0L || (counters?.postProcessing ?: 0L) > 0L
    }

    /**
     * 把"本轮新写回的原图"交给扫描器。
     *
     * <p>引擎每 2s 给出的 restore.restored[] 是滚动窗口，同一批路径会反复出现；
     * 去重交给 [tracker]，所以这里只关心"这次有没有新的"。
     * 扫描在 [io] 上做：MediaScannerConnection.scanFile 会走系统服务，别占主线程。
     */
    private suspend fun indexRestored(status: NativeEngineStatus) {
        val entries = status.restore?.restored ?: return
        if (entries.isEmpty()) return
        val fresh = tracker.newPaths(entries.map { it.path })
        if (fresh.isEmpty()) return
        val scanner = restoredScanner ?: return
        // 只在真的交给扫描器时才计数：卡片上说"已触发 N 条"就必须真触发过
        restoredScanned += fresh.size
        try {
            withContext(io) { scanner.scan(fresh) }
        } catch (ignored: Throwable) {
            // 扫描失败只该少一次相册索引，不能把状态轮询整个打断；
            // 具体原因由扫描实现（MediaScannerSink）自己记日志
        }
    }
}
