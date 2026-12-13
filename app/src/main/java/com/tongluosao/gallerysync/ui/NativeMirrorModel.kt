package com.tongluosao.gallerysync.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.NativeJsonWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * OS4 后端的设置通道：dialog 里的开关 ↔ {@code files/mgs/config.json}。
 *
 * <p>为什么是"读改写"而不是"缓存一份直接写"：config.json 同时被引擎、被 {@code /control}、
 * 被 P2.5/P2.6/P3 的调试开关修改，界面手里那份随时会过期。每次动作都重新读一遍，
 * 只覆盖自己那几个键（[SettingsMirror]），别人才不会被界面把设置冲掉。
 *
 * <p>写失败必须让用户看见（[SaveState.Failed]）：这台机器没有 root 时读不到 config.json，
 * 开关点了也存不进去，界面要显示"未保存 - no_root"，而不是乐观地翻个面就完事。
 */
class NativeMirrorModel(
    private val store: NativeConfigStore = NativeConfigStore(),
    private val io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {

    /** 文档状态：读到了（可能为 null = 引擎还没有 config.json）/ 读不到（原因）/ 正在读 */
    sealed interface Doc {
        data object Loading : Doc
        data class Ready(val document: Map<String, Any?>?) : Doc
        data class Unavailable(val reason: String) : Doc
    }

    sealed interface SaveState {
        data object Idle : SaveState
        data object Saving : SaveState
        data object Saved : SaveState
        data class Failed(val reason: String) : SaveState
    }

    var doc: Doc by mutableStateOf<Doc>(Doc.Loading)
        private set

    var saveState: SaveState by mutableStateOf<SaveState>(SaveState.Idle)
        private set

    private val mutex = Mutex()

    /** 当前文档（可能尚未读过：null 与"引擎没有 config.json"在这里语义相同，界面用默认值） */
    val document: Map<String, Any?>?
        get() = (doc as? Doc.Ready)?.document

    val available: Boolean
        get() = doc is Doc.Ready

    val reason: String?
        get() = (doc as? Doc.Unavailable)?.reason

    fun bool(section: String, key: String, fallback: Boolean = false): Boolean =
        SettingsMirror.bool(document, section, key, fallback)

    fun string(section: String, key: String): String? = SettingsMirror.string(document, section, key)

    /** 首次进入时读一遍：只为把开关的初值摆对，不写 */
    fun load() {
        scope.launch {
            val read = withContext(io) { store.read() }
            doc = when (read) {
                is NativeConfigStore.Read.Present -> Doc.Ready(read.document)
                NativeConfigStore.Read.Missing -> Doc.Ready(null)
                is NativeConfigStore.Read.Unavailable -> Doc.Unavailable(read.reason)
            }
        }
    }

    /** 备份与恢复那组开关一次落盘 */
    fun sync(snapshot: SettingsMirror.Snapshot) {
        mutate { base -> SettingsMirror.merge(base, snapshot) }
    }

    /** 单项开关（高级与调试里的 P2.5/P2.6/P3 调试开关） */
    fun setBool(section: String, key: String, value: Boolean) {
        mutate { base -> SettingsMirror.mergeBool(base, section, key, value) }
    }

    /** 单项文本（P2.5 文案改写） */
    fun setString(section: String, key: String, value: String) {
        mutate { base -> SettingsMirror.mergeString(base, section, key, value) }
    }

    fun close() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /**
     * 统一的"读 → 改 → 写"：串行化（[mutex]）避免连点两下开关时两次读改写交错，
     * 后一次把前一次的新值盖回旧值。
     */
    private fun mutate(edit: (Map<String, Any?>?) -> Map<String, Any?>) {
        scope.launch {
            saveState = SaveState.Saving
            val state = mutex.withLock {
                withContext(io) {
                    when (val read = store.read()) {
                        is NativeConfigStore.Read.Unavailable -> SaveState.Failed(read.reason)
                        is NativeConfigStore.Read.Present -> write(edit(read.document))
                        NativeConfigStore.Read.Missing -> write(edit(null))
                    }
                }
            }
            saveState = state
            if (state is SaveState.Saved) {
                val read = withContext(io) { store.read() }
                doc = when (read) {
                    is NativeConfigStore.Read.Present -> Doc.Ready(read.document)
                    NativeConfigStore.Read.Missing -> Doc.Ready(null)
                    is NativeConfigStore.Read.Unavailable -> Doc.Unavailable(read.reason)
                }
            }
        }
    }

    /** 读阶段已经成功，写失败只报原因，绝不假装成功（也更不回写半截文档） */
    private fun write(document: Map<String, Any?>): SaveState =
        when (val result = store.write(NativeJsonWriter.encode(document))) {
            NativeConfigStore.Write.Ok -> SaveState.Saved
            is NativeConfigStore.Write.Failed -> SaveState.Failed(result.reason)
        }
}
