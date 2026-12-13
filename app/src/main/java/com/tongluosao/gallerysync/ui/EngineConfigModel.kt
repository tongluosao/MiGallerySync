package com.tongluosao.gallerysync.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tongluosao.gallerysync.core.EngineConfig
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.NativeJsonWriter
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 引擎开关（config.json 的 events/trash/download/scan 四节）的界面状态。
 *
 * <p>与恢复设置一样"改完点保存、只走一次 root"：每次写都是"读整份 → 改四节 → 写回整份"，
 * 逐项自动保存会让两次 root 调用互相覆盖。
 *
 * <p>保存时**重新读一遍**再合并（与 [RestoreModel] 保留旧基座的做法不同）：
 * 这两组开关可能在恢复设置保存之后被改动，重读能把对方刚写进去的键带上；
 * 读失败则拒绝写 —— 拿一份没读到的文档覆盖，等于清掉 upload/webdav 配置。
 */
class EngineConfigModel(
    private val store: NativeConfigStore = NativeConfigStore(),
    private val io: CoroutineContext = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {

    sealed interface Phase {

        data object Loading : Phase

        /** [document] 为 null 表示 config.json 还不存在（第一次保存会新建） */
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

    var draft by mutableStateOf(EngineConfig())
        private set

    /** 扫描根输入框的原始文本：解析成 [EngineConfig.scanDirs] 之前先保留用户输入 */
    var scanDirsText by mutableStateOf("")
        private set

    var saveState by mutableStateOf<SaveState>(SaveState.Idle)
        private set

    /** 上次读/写成功时的配置，用来判断"有没有没存的改动" */
    private var baseline = EngineConfig()

    private var job: Job? = null

    val dirty: Boolean
        get() = phase is Phase.Ready && (draft != baseline || scanDirsText != EngineConfig.formatDirs(baseline.scanDirs))

    val canSave: Boolean
        get() = phase is Phase.Ready && saveState != SaveState.Saving && dirty

    fun load() {
        if (job?.isActive == true) return
        phase = Phase.Loading
        job = scope.launch {
            when (val read = withContext(io) { store.read() }) {
                is NativeConfigStore.Read.Present -> {
                    applyLoaded(EngineConfig.fromDocument(read.document), read.document)
                }

                NativeConfigStore.Read.Missing -> applyLoaded(EngineConfig(), null)

                is NativeConfigStore.Read.Unavailable -> phase = Phase.Unavailable(read.reason)
            }
            saveState = SaveState.Idle
        }
    }

    private fun applyLoaded(config: EngineConfig, document: Map<String, Any?>?) {
        baseline = config
        draft = config
        scanDirsText = EngineConfig.formatDirs(config.scanDirs)
        phase = Phase.Ready(document)
    }

    fun onAutoDownloadChange(enabled: Boolean) = update { it.copy(autoDownload = enabled) }

    fun onDownloadEnabledChange(enabled: Boolean) = update { it.copy(downloadEnabled = enabled) }

    fun onDownloadDryRunChange(dryRun: Boolean) = update { it.copy(downloadDryRun = dryRun) }

    fun onTrashWatchChange(enabled: Boolean) = update { it.copy(trashWatch = enabled) }

    fun onScanEnabledChange(enabled: Boolean) = update { it.copy(scanEnabled = enabled) }

    /** P2.8 空间优化：总开关与演练开关（写 slim 节，策略键由引擎侧默认值兜底） */
    fun onSlimEnabledChange(enabled: Boolean) = update { it.copy(slimEnabled = enabled) }

    fun onSlimDryRunChange(dryRun: Boolean) = update { it.copy(slimDryRun = dryRun) }

    /** 扫描根输入：每次按键都解析一份给 [draft]，原始文本单独保留（不吞掉用户的换行） */
    fun onScanDirsChange(text: String) {
        scanDirsText = text
        draft = draft.copy(scanDirs = EngineConfig.parseDirs(text))
        clearResult()
    }

    private fun update(transform: (EngineConfig) -> EngineConfig) {
        draft = transform(draft)
        clearResult()
    }

    /** 用户点"保存"：重新读一份最新文档，合并后整份写回 */
    fun save() {
        if (phase !is Phase.Ready) return
        if (saveState == SaveState.Saving) return
        val config = draft
        saveState = SaveState.Saving
        scope.launch {
            val read = withContext(io) { store.read() }
            if (read is NativeConfigStore.Read.Unavailable) {
                // 读不到就不写：宁可报错，也不能拿空文档覆盖引擎现有配置
                saveState = SaveState.Failed(read.reason)
                return@launch
            }
            val base = (read as? NativeConfigStore.Read.Present)?.document
            val merged = config.mergeInto(base)
            val result = withContext(io) { store.write(NativeJsonWriter.encode(merged)) }
            when (result) {
                NativeConfigStore.Write.Ok -> {
                    baseline = config
                    draft = config
                    scanDirsText = EngineConfig.formatDirs(config.scanDirs)
                    phase = Phase.Ready(merged)
                    saveState = SaveState.Saved
                }

                is NativeConfigStore.Write.Failed -> saveState = SaveState.Failed(result.reason)
            }
        }
    }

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
