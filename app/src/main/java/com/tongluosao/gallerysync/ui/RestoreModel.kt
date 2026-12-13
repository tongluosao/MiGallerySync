package com.tongluosao.gallerysync.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.RestoreConfig
import com.tongluosao.gallerysync.core.RestoreMode
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 恢复设置（config.json 的 {@code restore} 节）的界面状态。
 *
 * <p>与设置页其它项不同，这一组不能"改一下就落盘"：
 * 写 config.json 要过一次 su，而且是"读整份 → 改一节 → 写回整份"，
 * 逐项自动保存会让慢一点的设备上出现两次 root 调用互相覆盖。
 * 所以这里有明确的 [save]：用户改完点一次"保存"，只走一次 root。
 *
 * <p>读失败（没 root / 文件读不出 / 半截 JSON）时**不允许写**：
 * 这一节以外的内容我们没读到，写回去等于把引擎现有的 upload/webdav 配置清掉。
 */
class RestoreModel(
    private val store: NativeConfigStore = NativeConfigStore(),
    private val io: CoroutineContext = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {

    /** 读配置的三种结果；[Unavailable] 时保存按钮必须禁用 */
    sealed interface Phase {

        data object Loading : Phase

        /** [document] 为 null 表示 config.json 还不存在（引擎会按默认 read_only 跑） */
        data class Ready(val document: Map<String, Any?>?) : Phase

        data class Unavailable(val reason: String) : Phase
    }

    sealed interface SaveState {

        data object Idle : SaveState

        data object Saving : SaveState

        data object Saved : SaveState

        data class Failed(val reason: String) : SaveState
    }

    var phase by mutableStateOf<Phase>(Phase.Loading)
        private set

    var draft by mutableStateOf(RestoreConfig())
        private set

    var saveState by mutableStateOf<SaveState>(SaveState.Idle)
        private set

    /** 保存过一次之后重新读到的文档；下次保存以它为底，避免覆盖刚写进去的其它键 */
    private var loaded: Map<String, Any?>? = null

    /** 上次读/写成功时的配置，用来判断"有没有没存的改动" */
    private var baseline = RestoreConfig()

    private var job: Job? = null

    /** 是否有未保存的改动 */
    val dirty: Boolean
        get() = phase is Phase.Ready && draft != baseline

    val canSave: Boolean
        get() = phase is Phase.Ready && saveState != SaveState.Saving && dirty

    /** 进入页面时读一次；重复调用不会叠加 */
    fun load() {
        if (job?.isActive == true) return
        phase = Phase.Loading
        job = scope.launch {
            val read = withContext(io) { store.read() }
            when (read) {
                is NativeConfigStore.Read.Present -> {
                    loaded = read.document
                    baseline = RestoreConfig.fromDocument(read.document)
                    draft = baseline
                    phase = Phase.Ready(read.document)
                }

                NativeConfigStore.Read.Missing -> {
                    loaded = null
                    baseline = RestoreConfig()
                    draft = baseline
                    phase = Phase.Ready(null)
                }

                is NativeConfigStore.Read.Unavailable -> phase = Phase.Unavailable(read.reason)
            }
            saveState = SaveState.Idle
        }
    }

    fun onEnabledChange(enabled: Boolean) {
        draft = draft.copy(enabled = enabled)
        clearResult()
    }

    /** [index] 是 [RestoreMode.UI_ORDER] 的下标，与下拉框一致 */
    fun onModeChange(index: Int) {
        val mode = RestoreMode.UI_ORDER.getOrNull(index) ?: return
        draft = draft.copy(mode = mode)
        clearResult()
    }

    fun onAllowAlbumChange(allow: Boolean) {
        draft = draft.copy(allowAlbum = allow)
        clearResult()
    }

    fun onDryRunChange(dryRun: Boolean) {
        draft = draft.copy(dryRun = dryRun)
        clearResult()
    }

    /**
     * "自动下载原图"开关。
     *
     * <p>打开时顺手把模式推到 {@link RestoreMode#ALBUM}（仅当还停在 test 时）：
     * 这个开关的语义就是"把原图填回相册"，留在 test 等于点了没反应。
     * 但**不会**顺手替用户打开"允许写原路径" —— 那一步必须由用户自己确认，
     * 由界面代勾等于绕过确认，真出问题时也说不清是谁同意的。
     */
    fun onAutoDownloadChange(auto: Boolean) {
        val next = if (auto && draft.mode == RestoreMode.TEST) {
            draft.copy(autoDownload = true, mode = RestoreMode.ALBUM)
        } else {
            draft.copy(autoDownload = auto)
        }
        draft = next
        clearResult()
    }

    /** 用户点"保存"：合并到已读到的文档后整份写回 */
    fun save() {
        val ready = phase as? Phase.Ready ?: return
        if (saveState == SaveState.Saving) return
        val config = draft
        saveState = SaveState.Saving
        scope.launch {
            val result = withContext(io) { store.save(config, ready.document) }
            when (result) {
                NativeConfigStore.Write.Ok -> {
                    // 用"即将生效"的文档当新的基座：再点保存时其它节仍是刚读到的那份
                    loaded = config.applyTo(ready.document)
                    baseline = config
                    phase = Phase.Ready(loaded)
                    saveState = SaveState.Saved
                }

                is NativeConfigStore.Write.Failed -> saveState = SaveState.Failed(result.reason)
            }
        }
    }

    /** 关掉"已保存"提示（用户开始下一次编辑时） */
    private fun clearResult() {
        if (saveState == SaveState.Saved || saveState is SaveState.Failed) {
            saveState = SaveState.Idle
        }
    }

    fun close() {
        job?.cancel()
        job = null
    }
}
