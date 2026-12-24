package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeControlClient
import com.tongluosao.gallerysync.core.NativeControlReasons
import com.tongluosao.gallerysync.core.NativeControlResult
import com.tongluosao.gallerysync.core.NativeStatusPhase
import com.tongluosao.gallerysync.core.NativeStatusRepository
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 控制面（POST /control）的界面状态与调度。
 *
 * <p>只在 /status 已是 ACTIVE 时才发请求：引擎没起来时扫 10 个端口 × 超时是纯粹的白等，
 * 直接回 not_detected。命令成功后会立刻催一次状态轮询，让界面不用等下一个 2s 周期。
 *
 * <p>[busy] 期间忽略重复点击：同一个动词连点两次没有意义，而 pause→resume 连发会让
 * 用户看到的结果与实际状态错位。
 */
class NativeControlModel(
    private val repository: NativeStatusRepository,
    private val scope: CoroutineScope,
    private val client: NativeControlClient = NativeControlClient(),
    private val io: CoroutineContext = Dispatchers.IO
) {

    data class UiState(
        val busy: NativeControlAction? = null,
        val lastAction: NativeControlAction? = null,
        val lastResult: NativeControlResult? = null
    ) {

        /** 失败原因短令牌；成功时为 null */
        val lastReason: String?
            get() = (lastResult as? NativeControlResult.Failed)?.reason

        val succeeded: Boolean
            get() = lastResult is NativeControlResult.Ok
    }

    private val _state = MutableStateFlow(UiState())

    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * 发一条控制命令。
     *
     * <p>[pathHash] 只对 retry 有意义：给了就只重试这一项，没给就重试所有可重试项。
     * [path] 只对 restore_original 有意义：单个文件路径恢复这一张，相册目录整册恢复；
     * 形状不合法的路径在 [com.tongluosao.gallerysync.core.NativeControlRequest.body] 里被丢掉。
     */
    fun send(
        action: NativeControlAction,
        pathHash: String? = null,
        path: String? = null
    ) {
        if (_state.value.busy != null) return
        _state.value = _state.value.copy(busy = action)
        scope.launch {
            var result: NativeControlResult =
                NativeControlResult.Failed(NativeControlReasons.BAD_RESPONSE)
            try {
                val detected = repository.state.value.phase == NativeStatusPhase.ACTIVE
                result = if (!detected) {
                    NativeControlResult.Failed(NativeControlReasons.NOT_DETECTED)
                } else {
                    withContext(io) { client.send(action, pathHash, path) }
                }
            } catch (t: Throwable) {
                // 控制请求抛异常时也必须复位 busy：否则协程静默结束，按钮永久禁用，
                // 用户只能杀进程才能再点（就是“完成态按钮不复位”的现场）
                result = NativeControlResult.Failed(NativeControlReasons.BAD_RESPONSE)
            } finally {
                _state.value = UiState(busy = null, lastAction = action, lastResult = result)
            }
            if (result is NativeControlResult.Ok) repository.refresh()
        }
    }

    /** 清掉上一次的结论（打开页面/切走时用，避免旧错误留到下一次） */
    fun clearResult() {
        if (_state.value.busy == null) _state.value = UiState()
    }
}
