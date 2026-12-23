package com.tongluosao.gallerysync.ui

import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tongluosao.gallerysync.App
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.BackupMode
import com.tongluosao.gallerysync.core.Config
import com.tongluosao.gallerysync.core.Logger
import com.tongluosao.gallerysync.core.ProgressProtocol
import com.tongluosao.gallerysync.core.WebDavClient
import com.tongluosao.gallerysync.core.WebDavQuota
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.function.Consumer

/**
 * 设置界面的状态与持久化。所有写入都落到 RemotePreferences 的 gallerysync 组，
 * 类型必须与 [Config] 的读取方式一一对应，否则相册进程侧会读到默认值。
 */
class SettingsModel : CoroutineScope {

    override val coroutineContext = SupervisorJob() + Dispatchers.Main.immediate

    /** service 已绑定且 RemotePreferences 可用，此时写入才会真正落地 */
    var ready by mutableStateOf(false)
        private set

    var frameworkName by mutableStateOf("")
        private set
    var frameworkVersion by mutableStateOf("")
        private set
    var frameworkApi by mutableStateOf(0)
        private set

    var baseUrl by mutableStateOf("")
        private set
    var username by mutableStateOf("")
        private set
    var password by mutableStateOf("")
        private set
    var remoteRoot by mutableStateOf("")
        private set
    var replaceModeIndex by mutableStateOf(0)
        private set
    var wifiOnly by mutableStateOf(true)
        private set
    var uiMask by mutableStateOf(false)
        private set
    /** 远端目录分法，取值下标对应 [LAYOUT_VALUES] */
    var layoutIndex by mutableStateOf(0)
        private set
    /** 打开后 100% 即让出上传通道，落盘复核挪到后台线程 */
    var verifyAsync by mutableStateOf(Config.DEFAULT_VERIFY_ASYNC)
        private set
    /** 同名候选经内容校验后才跳过 */
    var skipExistingRemote by mutableStateOf(Config.DEFAULT_SKIP_EXISTING_REMOTE)
        private set
    /** 优化图与 HQ 下载是否保留原图元数据 */
    var preserveMetadata by mutableStateOf(Config.DEFAULT_PRESERVE_METADATA)
        private set
    /** HEIC 优化或下载是否保持原格式 */
    var preserveHeicFormat by mutableStateOf(Config.DEFAULT_PRESERVE_HEIC_FORMAT)
        private set
    /**
     * 把注册表里只有远端副本（接管登记）的行自动从 WebDAV 下回来。
     *
     * <p>默认开启：接管只登记、不下字节，登记完本地一张都没有；但真正动网络还要相册自己的
     * 原生下载事件、仅 Wi-Fi、每轮上限与失败上限这四道闸。
     */
    var autoDownload by mutableStateOf(Config.DEFAULT_AUTO_DOWNLOAD)
        private set
    /**
     * “接管”相册里已有的云端行：只往注册表补登记，一个字节都不下载。
     *
     * <p>默认关闭。接管本身已改由 [autoTakeoverOnce] 在首次进设置页时自动跑一次，
     * 这条开关只保留配置与回调（键与默认值不变），不再作为按钮的可用条件。
     */
    var webdavTakeover by mutableStateOf(false)
        private set
    /** 记录方式下标：0 = 与相册共用，1 = 按目标分开记录。对应 [FLAG_MODE_VALUES] */
    var localFlagModeIndex by mutableStateOf(0)
        private set
    /** 并行路数，取值下标 = 路数 - 1，对应 [CONCURRENCY_ITEMS] */
    var concurrencyIndex by mutableStateOf(Config.DEFAULT_UPLOAD_CONCURRENCY - 1)
        private set

    /**
     * 自动下载的并行路数，下标 = 路数 - 1，对应 [DOWNLOAD_CONCURRENCY_ITEMS]。
     *
     * <p>和上传那一条分开：上传是"把本机照片推上去"，下载是"把云端原图拉回来"，
     * 两者的瓶颈经常不是同一条线路，共用一个数字会让用户为了下载调高上传。
     */
    var downloadConcurrencyIndex by mutableStateOf(Config.DEFAULT_DOWNLOAD_CONCURRENCY - 1)
        private set
    /** 单文件体积上限的选项下标，取值见 [SIZE_CAP_VALUES]，下标 0 = 不限 */
    var maxUploadBytesIndex by mutableStateOf(SIZE_CAP_DEFAULT_INDEX)
        private set
    var themeModeIndex by mutableStateOf(THEME_SYSTEM)
        private set

    /**
     * 详细日志：模块与原生引擎把每个动作、每个失败原因写进 logcat。
     *
     * <p>默认关闭 —— 开启后每条上传/下载都会多打几十行，长期开着会拖慢相册首屏。
     * 排障时在"高级与调试"里临时打开即可，这是唯一一处"记录"类开关。
     */
    var verboseLog by mutableStateOf(false)
        private set

    /** 界面用它决定是否提示"云端功能失效"，MODE_VALUES 首位即 replace */
    val isReplaceMode: Boolean
        get() = replaceModeIndex == 0

    /**
     * "自动备份到云端"主开关：备份模式不是 off 就是开。
     *
     * <p>界面上只暴露这一个开关，双写/替换的细分挪进二级页 —— 主界面不该让人先理解
     * "替换 vs 双写"才能决定要不要备份。
     */
    val backupEnabled: Boolean
        get() = replaceModeIndex != MODE_VALUES.lastIndex

    /**
     * 主开关的写入。
     *
     * <p>关 → off；开 → 保留原来的双写设置（原来是 mirror 就还是 mirror），原来是 off 才落
     * replace。这样来回拨一次开关不会把用户的"双写"选择悄悄改成"替换"。
     */
    fun onBackupEnabledChange(enabled: Boolean) {
        if (enabled) {
            if (replaceModeIndex == MODE_VALUES.lastIndex) onReplaceModeChange(0)
        } else {
            onReplaceModeChange(MODE_VALUES.lastIndex)
        }
        // 除了界面自己的模式记忆，还要写 t2 解绑出来的模块总开关：
        // replace_mode 只决定"怎么传"，backup_enabled 才决定"后备不备份"。
        writeNow(Config.KEY_BACKUP_ENABLED, enabled)
    }

    /**
     * 模块自己的"本地空间优化"开关。
     *
     * <p>t2 把空间优化与系统相册的开关解绑之后，判据变成 {@code slim_enabled} 这一个键，
     * 所以首页的这一行必须真的写它，否则界面上关掉、引擎照旧瘦身。OS4 上再镜像进
     * config.json 的 {@code slim.enabled}（见 [SettingsMirror]）。
     */
    var slimEnabled by mutableStateOf(Config.DEFAULT_SLIM_ENABLED)
        private set

    /** 模块自己的"删除同步到云端回收站"开关，规则同 [slimEnabled] */
    var trashSyncEnabled by mutableStateOf(Config.DEFAULT_TRASH_SYNC_ENABLED)
        private set

    /**
     * "云端同步保存高清预览图"：空间优化动手前先往云端隐藏目录留一份 2560px 预览图。
     *
     * <p>默认开：关掉之后云端只剩原图，换机恢复要把原图整份拉回来，省流量闭环就断了。
     * OS4 上镜像成 config.json 的 {@code slim.upload_preview}（见 [SettingsMirror]）。
     */
    var slimUploadPreview by mutableStateOf(DEFAULT_SLIM_UPLOAD_PREVIEW)
        private set

    fun onSlimEnabledChange(enabled: Boolean) {
        slimEnabled = enabled
        writeNow(Config.KEY_SLIM_ENABLED, enabled)
    }

    fun onSlimUploadPreviewChange(enabled: Boolean) {
        slimUploadPreview = enabled
        writeNow(KEY_SLIM_UPLOAD_PREVIEW, enabled)
    }

    fun onTrashSyncEnabledChange(enabled: Boolean) {
        trashSyncEnabled = enabled
        writeNow(Config.KEY_TRASH_SYNC_ENABLED, enabled)
    }

    /** 全平铺：所有文件直接落在根目录下，不再建任何子目录 */
    val isFlatLayout: Boolean
        get() = LAYOUT_VALUES[layoutIndex] == Config.LAYOUT_FLAT

    var testState by mutableStateOf<TestState>(TestState.Idle)
        private set

    /**
     * 远端 WebDAV 的存储容量（RFC 4331，见 [WebDavClient.quota]），null 表示"还没问到"。
     *
     * <p>放在设置模型里而不是进度模型里：凭据（地址/用户名/密码）本来就在这边，
     * 也让"配置改了就重新问一次"能跟 [applyRemote] 的其它字段放在一起处理。
     * 进度页只负责显示这一份状态、以及按时催一下 [refreshQuotaIfStale]。
     */
    var remoteQuota by mutableStateOf<WebDavQuota.Quota?>(null)
        private set

    /** 是否已经填了服务器地址：没填时不显示"远端容量：未知"，那只是噪音 */
    val quotaConfigured: Boolean get() = BackupMode.ready(baseUrl)

    /** 上一次真的发出配额请求的时刻（毫秒），节流与"失败也要等满一个周期"都靠它 */
    private var quotaRequestedAt = 0L
    private var quotaJob: Job? = null

    /** "重置已上传标记"的进行状态；见 [resetUploaded] */
    var resetState by mutableStateOf<ResetState>(ResetState.Idle)
        private set

    /**
     * "立即接管"的进行状态；见 [takeoverNow]。
     *
     * <p>形状与 [ResetState] 相同：同样是单向广播、同样拿不到相册侧回执，
     * 所以 [ResetState.Sent] 的语义也只是"命令已发出"，真实计数记在相册侧日志
     * （`event=takeover_done planned=… taken=…`）。
     */
    var takeoverState by mutableStateOf<ResetState>(ResetState.Idle)
        private set

    /** 写入失败（service 掉线或 binder 异常）时置真，下一次成功写入清零 */
    var writeFailed by mutableStateOf(false)
        private set

    internal val issueLog = IssueLogModel(this)
    private var prefs: SharedPreferences? = null
    private val pendingValues = HashMap<String, Any>()
    private var pendingJob: Job? = null

    /** 参数可空：service 死亡时框架侧回调的就是 null */
    private val serviceListener = Consumer<XposedService?> { service -> launch { applyService(service) } }

    private val remoteListener = SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
        launch { applyRemote(source, key) }
    }

    init {
        App.addServiceListener(serviceListener)
    }

    // region 界面回调

    var serverEdited by mutableStateOf(false)
        private set

    var serverCommitRequested by mutableStateOf(false)
        private set

    fun requestServerCommit() {
        if (serverEdited) serverCommitRequested = true
    }

    private fun serverChanged() {
        resetQuota()
        serverCommitRequested = false
        serverEdited = true
        testState = TestState.Idle
    }

    fun consumeServerEdit(): SettingsMirror.Snapshot {
        flushPending()
        serverEdited = false
        serverCommitRequested = false
        return snapshot()
    }

    fun onBaseUrlChange(value: String) {
        serverChanged()
        if (!ServerSafety.sameServer(baseUrl, value)) {
            username = ""
            password = ""
            scheduleWrite(Config.KEY_USERNAME, "")
            scheduleWrite(Config.KEY_PASSWORD, "")
        }
        baseUrl = value
        scheduleWrite(Config.KEY_BASE_URL, value.trim())
    }

    fun onUsernameChange(value: String) {
        serverChanged()
        if (username.trim() != value.trim() && password.isNotEmpty()) {
            password = ""
            scheduleWrite(Config.KEY_PASSWORD, "")
        }
        username = value
        scheduleWrite(Config.KEY_USERNAME, value.trim())
    }

    /** 密码不 trim：空格可能是口令的一部分 */
    fun onPasswordChange(value: String) {
        serverChanged()
        password = value
        scheduleWrite(Config.KEY_PASSWORD, value)
    }

    fun onRemoteRootChange(value: String) {
        serverChanged()
        remoteRoot = value
        scheduleWrite(Config.KEY_REMOTE_ROOT, value.trim().ifEmpty { Config.DEFAULT_REMOTE_ROOT })
    }

    fun onReplaceModeChange(index: Int) {
        replaceModeIndex = index.coerceIn(0, MODE_VALUES.lastIndex)
        writeNow(Config.KEY_REPLACE_MODE, MODE_VALUES[replaceModeIndex])
    }

    fun onWifiOnlyChange(checked: Boolean) {
        wifiOnly = checked
        writeNow(Config.KEY_WIFI_ONLY, checked)
    }

    fun onUiMaskChange(checked: Boolean) {
        uiMask = checked
        writeNow(Config.KEY_UI_MASK, checked)
    }

    fun onVerboseLogChange(checked: Boolean) {
        verboseLog = checked
        writeNow(KEY_VERBOSE_LOG, checked)
    }

    /**
     * 把当前设置打包给 OS4 的 config.json 映射（[SettingsMirror]）。
     *
     * <p>只带"引擎也认"的字段：界面自有键（主题、UI 遮蔽、记录方式）不进去，
     * 免得引擎 schema 里凭空长出一堆没人读的键。
     */
    fun snapshot(): SettingsMirror.Snapshot = SettingsMirror.Snapshot(
        baseUrl = baseUrl.trim(),
        username = username.trim(),
        password = password,
        remoteRoot = remoteRoot.trim().ifEmpty { Config.DEFAULT_REMOTE_ROOT },
        wifiOnly = wifiOnly,
        uploadConcurrency = concurrencyIndex + 1,
        downloadConcurrency = downloadConcurrencyIndex + 1,
        maxUploadBytes = SIZE_CAP_VALUES[maxUploadBytesIndex.coerceIn(0, SIZE_CAP_VALUES.lastIndex)],
        autoDownload = autoDownload,
        trashSync = trashSyncEnabled,
        // preview_only 只有 config.json 里有，界面这一侧拿不到（那是 OS4 专属的镜像开关），
        // 传 null 表示"这次别动它"，否则每次同步都会把它抹成 false。
        previewOnly = null,
        slimEnabled = slimEnabled,
        uploadPreview = slimUploadPreview,
        backupEnabled = backupEnabled
    )

    fun onLayoutChange(index: Int) {
        layoutIndex = index.coerceIn(0, LAYOUT_VALUES.lastIndex)
        writeNow(Config.KEY_REMOTE_LAYOUT, LAYOUT_VALUES[layoutIndex])
    }

    fun onVerifyAsyncChange(checked: Boolean) {
        verifyAsync = checked
        writeNow(Config.KEY_VERIFY_ASYNC, checked)
    }

    fun onSkipExistingRemoteChange(checked: Boolean) {
        skipExistingRemote = checked
        writeNow(Config.KEY_SKIP_EXISTING_REMOTE, checked)
    }

    fun onPreserveMetadataChange(checked: Boolean) {
        preserveMetadata = checked
        writeNow(Config.KEY_PRESERVE_METADATA, checked)
    }

    fun onPreserveHeicFormatChange(checked: Boolean) {
        preserveHeicFormat = checked
        writeNow(Config.KEY_PRESERVE_HEIC_FORMAT, checked)
    }

    fun onAutoDownloadChange(checked: Boolean) {
        autoDownload = checked
        writeNow(Config.KEY_AUTO_DOWNLOAD, checked)
    }

    fun onWebdavTakeoverChange(checked: Boolean) {
        webdavTakeover = checked
        writeNow(KEY_WEBDAV_TAKEOVER, checked)
    }

    /** 落盘的是字符串（shared / per_target），不是下标 —— 详见 Config.KEY_LOCAL_FLAG_MODE */
    fun onLocalFlagModeChange(index: Int) {
        localFlagModeIndex = index.coerceIn(0, FLAG_MODE_VALUES.lastIndex)
        writeNow(Config.KEY_LOCAL_FLAG_MODE, FLAG_MODE_VALUES[localFlagModeIndex])
    }

    /** 下拉给的是下标，落盘的是真实的并行路数（1..MAX），落盘值与界面顺序必须一致 */
    fun onConcurrencyChange(index: Int) {
        concurrencyIndex = index.coerceIn(0, CONCURRENCY_ITEMS.lastIndex)
        writeNow(Config.KEY_UPLOAD_CONCURRENCY, concurrencyIndex + 1)
    }

    /** 自动下载的路数，与上传那一条同构：下标进、真值出 */
    fun onDownloadConcurrencyChange(index: Int) {
        downloadConcurrencyIndex = index.coerceIn(0, DOWNLOAD_CONCURRENCY_ITEMS.lastIndex)
        writeNow(Config.KEY_DOWNLOAD_CONCURRENCY, downloadConcurrencyIndex + 1)
    }

    /**
     * 单文件体积上限。落盘的是**字节数**（0 = 不限），与 [SIZE_CAP_VALUES] 一一对应，
     * 与并行路数那一项同一个套路：界面用下标，配置里存真值。
     */
    fun onMaxUploadBytesChange(index: Int) {
        maxUploadBytesIndex = index.coerceIn(0, SIZE_CAP_VALUES.lastIndex)
        writeNow(Config.KEY_MAX_UPLOAD_BYTES, SIZE_CAP_VALUES[maxUploadBytesIndex])
    }

    fun onThemeModeChange(index: Int) {
        themeModeIndex = index.coerceIn(0, 2)
        writeNow(KEY_THEME_MODE, themeModeIndex)
    }

    /**
     * 重置"已上传标记"并让这批照片重新完整上传一遍。
     *
     * <p>只在**相册进程**里能做：要改的是相册自己的 cloud 表（`localFlag`），
     * 而模块 App 没有那个 provider 的写权限。所以这里发一条定向广播过去，
     * 相册进程里的接收器（`GalleryHooks.installCommandReceiver`）用相册的 UID 执行。
     *
     * <p>相册没在跑时广播被静默丢弃 —— 界面据此提示"需要相册在运行"，
     * 而不是假装成功（用户会以为传完了却什么都没有）。
     */
    fun resetUploaded() {
        if (resetState is ResetState.Running) {
            return
        }
        val app = App.application()
        if (app == null) {
            resetState = ResetState.Failed(text(R.string.msg_app_not_ready))
            return
        }
        resetState = ResetState.Running
        val intent = Intent(ProgressProtocol.ACTION_COMMAND)
            // 定向到**相册**而不是本模块：接收器注册在相册进程里，写成本模块就永远送不到
            .setPackage(ProgressProtocol.TARGET_PACKAGE)
            .putExtra(ProgressProtocol.EXTRA_COMMAND, ProgressProtocol.CMD_RESET_UPLOADED)
        try {
            app.sendBroadcast(intent)
            // 广播是异步的，相册不在场时我们收不到任何回执（也不该把相册拉起来）。
            // 所以只能给一个"已发出"的乐观结果，真正的行数由相册侧记进日志。
            resetState = ResetState.Sent
        } catch (t: Throwable) {
            Logger.w("event=ui_reset_failed", t)
            resetState = ResetState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    fun dismissResetResult() {
        resetState = ResetState.Idle
    }

    /**
     * 首次进入设置页时在后台补跑一次接管，同一进程只跑一次。
     *
     * <p>“立即接管”按钮已经去掉，改由这里兜底：进设置页时顺手把注册表补齐，不必再点。
     * 三条纪律：
     * <ul>
     *   <li>只跑一次 —— [autoTakeoverAttempted] 是进程级标志，失败也不重试，免得每次
     *       进设置页都往相册发一条广播；</li>
     *   <li>不看开关 —— 接管只补注册表记录（不下载、不删除、不改照片与相册行），
     *       相册不在场时广播被静默丢弃，所以没有“必须先打开某个开关”的前置条件；</li>
     *   <li>不因未就绪而消耗掉这一次机会 —— 框架还没连上时直接返回，等 ready 后再来。</li>
     * </ul>
     */
    fun autoTakeoverOnce() {
        if (autoTakeoverAttempted) {
            return
        }
        if (!ready) {
            return
        }
        autoTakeoverAttempted = true
        Logger.i("event=ui_takeover_auto_start")
        takeoverNow()
    }

    /**
     * 让相册进程把已有的云端行登记进注册表（一个字节都不下载）。
     *
     * <p>与 [resetUploaded] 同一条通道（定向广播给相册进程），因为只有相册能读自己的
     * cloud 表。维护页里的“重新扫描未接管的照片”与首次进页的自动接管都走这里 ——
     * 后者只跑一次（见 [autoTakeoverOnce]），前者是用户显式再点一次。
     */
    fun takeoverNow() {
        if (takeoverState is ResetState.Running) {
            return
        }
        val app = App.application()
        if (app == null) {
            takeoverState = ResetState.Failed(text(R.string.msg_app_not_ready))
            return
        }
        takeoverState = ResetState.Running
        val intent = Intent(ProgressProtocol.ACTION_COMMAND)
            // 定向到相册：接收器注册在相册进程里，写成本模块就永远送不到
            .setPackage(ProgressProtocol.TARGET_PACKAGE)
            .putExtra(ProgressProtocol.EXTRA_COMMAND, ProgressProtocol.CMD_TAKEOVER)
        try {
            app.sendBroadcast(intent)
            takeoverState = ResetState.Sent
        } catch (t: Throwable) {
            Logger.w("event=ui_takeover_failed", t)
            takeoverState = ResetState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    fun dismissTakeoverResult() {
        takeoverState = ResetState.Idle
    }

    // endregion

    fun testConnection() {
        val url = baseUrl.trim()
        if (!BackupMode.ready(url)) {
            testState = TestState.NeedUrl
            return
        }
        if (testState is TestState.Running) {
            return
        }
        testState = TestState.Running
        val user = username.trim()
        val secret = password
        val root = remoteRoot.trim().ifEmpty { Config.DEFAULT_REMOTE_ROOT }
        val client = WebDavClient(url, user, secret)
        launch(Dispatchers.IO) {
            val result = try {
                val code = client.probe("/")
                if (code == 401 || code == 403) {
                    TestState.AuthFailed
                } else {
                    // http 目标在两个进程里都能通：客户端对明文走原生 socket，
                    // 不经平台 HTTP 栈，也就不受相册那份 network_security_config 的明文拦截
                    writeProbe(client, root)
                }
            } catch (t: Throwable) {
                // 详情进日志，界面只给一句话，避免把堆栈或类名甩给用户
                Logger.w("event=ui_test_failed target=" + Config.safeHost(url), t)
                TestState.Failure(t.message ?: t.javaClass.simpleName)
            } finally {
                client.close()
            }
            if (url == baseUrl.trim() && user == username.trim() && secret == password &&
                root == remoteRoot.trim().ifEmpty { Config.DEFAULT_REMOTE_ROOT }) testState = result
        }
    }

    /**
     * 需要时刷新远端容量。进度页每秒调一次，真正的节流在这里。
     *
     * <p>三条纪律：
     * <ul>
     *   <li>**失败也等满一个 [WebDavQuota.CACHE_TTL_MS]**：先记账再发请求，
     *       否则服务器不实现配额（或者地址填错）时，进度页每秒都会打一次 PROPFIND；</li>
     *   <li>**不并发**：[quotaJob] 还活着就不再发第二个；</li>
     *   <li>**不阻塞界面**：请求跑在 IO 线程，结果通过 Compose 状态回传；
     *       异常在这里吞掉，只留一行日志 —— 容量只是参考信息。</li>
     * </ul>
     */
    fun refreshQuotaIfStale(nowMs: Long = System.currentTimeMillis()) {
        if (!ready) {
            return
        }
        val url = baseUrl.trim()
        if (!BackupMode.ready(url)) {
            remoteQuota = null
            return
        }
        if (nowMs - quotaRequestedAt < WebDavQuota.CACHE_TTL_MS) {
            return
        }
        if (quotaJob?.isActive == true) {
            return
        }
        // 先记账再发：见上面的第一条，失败路径同样要落到节流里
        quotaRequestedAt = nowMs
        val user = username.trim()
        val secret = password
        quotaJob = launch(Dispatchers.IO) {
            val client = WebDavClient(url, user, secret)
            val quota = try {
                client.quota().orElse(null)
            } catch (t: Throwable) {
                Logger.w("event=ui_quota_failed target=" + Config.safeHost(url), t)
                null
            } finally {
                try {
                    client.close()
                } catch (t: Throwable) {
                    // 关不掉只是留了一条空闲连接，不影响这次结果
                    Logger.d("event=ui_quota_close_failed detail=" + t.message)
                }
            }
            if (url == baseUrl.trim() && user == username.trim() && secret == password) remoteQuota = quota
        }
    }

    /** 凭据变了：旧数字不再属于这台服务器，清掉并允许下一次调用立刻重问 */
    private fun resetQuota() {
        quotaRequestedAt = 0L
        quotaJob?.cancel()
        quotaJob = null
        remoteQuota = null
    }

    /**
     * 真实写入探测。只探可达性会误报"连接成功"：OpenList 挂的夸克能列目录也能建目录，
     * 但 PUT 文件一律 500（Direct put not supported in stateless environment），
     * 于是界面一片绿、相册一个文件都没传上去。按上传时同一条路径写一个文件再删掉，
     * 才是"这里到底收不收文件"的答案。
     */
    private fun writeProbe(client: WebDavClient, root: String): TestState {
        // 探的就是真正要写的那个目录：扁平模式是根目录，其余两种都是"根目录 + 两级子目录"
        // （按相册是 DCIM/Camera 这类，按时间是 年/月），深度一样，建目录那一步都能验到 ——
        // 只探根目录会漏掉"子目录建不出来"这类服务器。
        // 与上传共用 putBytes 的补建逻辑：写不进去时才在 404/409 之后 MKCOL 一次，绝不预先建。
        val dir = if (isFlatLayout) {
            WebDavClient.joinPath(root, "")
        } else {
            WebDavClient.joinPath(root, WebDavClient.monthDir(System.currentTimeMillis()))
        }
        return try {
            ServerSafety.probe(dir, { path, bytes -> client.putBytes(path, bytes) }) { path ->
                try {
                    client.delete(path)
                } catch (t: Throwable) {
                    Logger.w("event=ui_probe_cleanup_failed", t)
                }
            }
            TestState.Success
        } catch (t: Throwable) {
            Logger.w("event=ui_write_probe_failed", t)
            TestState.NotWritable(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 界面文案一律走字符串资源（中文字面量不进代码）；application 未就绪时给空串 */
    private fun text(resId: Int): String = App.application()?.getString(resId).orEmpty()

    /** 离开界面前把防抖中的输入全部落盘，避免最后一次编辑被吞掉 */
    fun flushPending() {
        if (pendingValues.isEmpty()) {
            return
        }
        val snapshot = HashMap(pendingValues)
        pendingValues.clear()
        pendingJob?.cancel()
        pendingJob = null
        // Publish endpoint and credentials in one edit, including when leaving mid-debounce.
        writeBatch(snapshot)
    }

    fun dispose() {
        flushPending()
        App.removeServiceListener(serviceListener)
        try {
            prefs?.unregisterOnSharedPreferenceChangeListener(remoteListener)
        } catch (t: Throwable) {
            Logger.w("event=remote_listener_unregister_failed", t)
        }
        prefs = null
        cancel()
    }

    // region 与框架的往返

    private fun applyService(service: XposedService?) {
        prefs?.let { old ->
            try {
                old.unregisterOnSharedPreferenceChangeListener(remoteListener)
            } catch (t: Throwable) {
                Logger.w("event=remote_listener_unregister_failed", t)
            }
        }
        prefs = null
        if (service == null) {
            ready = false
            frameworkName = ""
            return
        }
        frameworkName = service.frameworkName
        frameworkVersion = service.frameworkVersion
        frameworkApi = service.apiVersion
        val loaded = try {
            service.getRemotePreferences(Config.PREF_GROUP)
        } catch (t: Throwable) {
            Logger.w("event=remote_prefs_failed", t)
            null
        }
        if (loaded == null) {
            ready = false
            return
        }
        prefs = loaded
        // listener 必须是字段强引用，否则会被 GC 掉收不到远端变更
        loaded.registerOnSharedPreferenceChangeListener(remoteListener)
        ready = true
        loadAll(loaded)
    }

    private fun loadAll(source: SharedPreferences) {
        baseUrl = source.getString(Config.KEY_BASE_URL, "") ?: ""
        username = source.getString(Config.KEY_USERNAME, "") ?: ""
        password = source.getString(Config.KEY_PASSWORD, "") ?: ""
        remoteRoot = source.getString(Config.KEY_REMOTE_ROOT, Config.DEFAULT_REMOTE_ROOT) ?: ""
        wifiOnly = source.getBoolean(Config.KEY_WIFI_ONLY, true)
        uiMask = source.getBoolean(Config.KEY_UI_MASK, false)
        layoutIndex = layoutIndexOf(readLayout(source))
        verifyAsync = source.getBoolean(Config.KEY_VERIFY_ASYNC, Config.DEFAULT_VERIFY_ASYNC)
        skipExistingRemote = source.getBoolean(
            Config.KEY_SKIP_EXISTING_REMOTE, Config.DEFAULT_SKIP_EXISTING_REMOTE
        )
        preserveMetadata = source.getBoolean(
            Config.KEY_PRESERVE_METADATA, Config.DEFAULT_PRESERVE_METADATA
        )
        preserveHeicFormat = source.getBoolean(
            Config.KEY_PRESERVE_HEIC_FORMAT, Config.DEFAULT_PRESERVE_HEIC_FORMAT
        )
        autoDownload = source.getBoolean(Config.KEY_AUTO_DOWNLOAD, Config.DEFAULT_AUTO_DOWNLOAD)
        webdavTakeover = source.getBoolean(KEY_WEBDAV_TAKEOVER, false)
        localFlagModeIndex = flagModeIndexOf(
            source.getString(Config.KEY_LOCAL_FLAG_MODE, Config.DEFAULT_LOCAL_FLAG_MODE)
        )
        concurrencyIndex = concurrencyIndexOf(
            source.getInt(Config.KEY_UPLOAD_CONCURRENCY, Config.DEFAULT_UPLOAD_CONCURRENCY)
        )
        downloadConcurrencyIndex = downloadConcurrencyIndexOf(
            source.getInt(Config.KEY_DOWNLOAD_CONCURRENCY, Config.DEFAULT_DOWNLOAD_CONCURRENCY)
        )
        maxUploadBytesIndex = sizeCapIndexOf(
            readLong(source, Config.KEY_MAX_UPLOAD_BYTES, Config.DEFAULT_MAX_UPLOAD_BYTES)
        )
        replaceModeIndex = modeIndexOf(source.getString(Config.KEY_REPLACE_MODE, Config.DEFAULT_REPLACE_MODE))
        slimEnabled = source.getBoolean(Config.KEY_SLIM_ENABLED, Config.DEFAULT_SLIM_ENABLED)
        slimUploadPreview = source.getBoolean(KEY_SLIM_UPLOAD_PREVIEW, DEFAULT_SLIM_UPLOAD_PREVIEW)
        trashSyncEnabled = source.getBoolean(
            Config.KEY_TRASH_SYNC_ENABLED, Config.DEFAULT_TRASH_SYNC_ENABLED
        )
        // 从老版本升上来时 backup_enabled 还不存在（默认 true，行为不变）；一旦它被关掉，
        // 界面必须显示"关"，否则会出现"主页说在备份、引擎一个字节都不传"。
        if (!source.getBoolean(Config.KEY_BACKUP_ENABLED, Config.DEFAULT_BACKUP_ENABLED)) {
            replaceModeIndex = MODE_VALUES.lastIndex
        }
        themeModeIndex = source.getInt(KEY_THEME_MODE, THEME_SYSTEM).coerceIn(0, 2)
        verboseLog = source.getBoolean(KEY_VERBOSE_LOG, false)
        // 连上框架（或重连）时凭据可能整批换过：旧配额不再代表这台服务器
        resetQuota()
    }

    /** 外部（例如 LSPosed 里手改）变更时同步界面，但不覆盖正在输入中的项 */
    private fun applyRemote(source: SharedPreferences, key: String?) {
        if (key == null) {
            loadAll(source)
            return
        }
        if (pendingValues.containsKey(key)) {
            return
        }
        when (key) {
            Config.KEY_BASE_URL -> {
                baseUrl = source.getString(key, "") ?: ""
                resetQuota()
            }

            Config.KEY_USERNAME -> {
                username = source.getString(key, "") ?: ""
                resetQuota()
            }

            Config.KEY_PASSWORD -> {
                password = source.getString(key, "") ?: ""
                resetQuota()
            }
            Config.KEY_REMOTE_ROOT -> remoteRoot = source.getString(key, Config.DEFAULT_REMOTE_ROOT) ?: ""
            Config.KEY_WIFI_ONLY -> wifiOnly = source.getBoolean(key, true)
            Config.KEY_UI_MASK -> uiMask = source.getBoolean(key, false)
            KEY_VERBOSE_LOG -> verboseLog = source.getBoolean(key, false)
            Config.KEY_REMOTE_LAYOUT -> layoutIndex = layoutIndexOf(readLayout(source))
            Config.KEY_VERIFY_ASYNC -> verifyAsync =
                source.getBoolean(key, Config.DEFAULT_VERIFY_ASYNC)

            Config.KEY_SKIP_EXISTING_REMOTE -> skipExistingRemote =
                source.getBoolean(key, Config.DEFAULT_SKIP_EXISTING_REMOTE)

            Config.KEY_PRESERVE_METADATA -> preserveMetadata =
                source.getBoolean(key, Config.DEFAULT_PRESERVE_METADATA)

            Config.KEY_PRESERVE_HEIC_FORMAT -> preserveHeicFormat =
                source.getBoolean(key, Config.DEFAULT_PRESERVE_HEIC_FORMAT)

            Config.KEY_AUTO_DOWNLOAD -> autoDownload =
                source.getBoolean(key, Config.DEFAULT_AUTO_DOWNLOAD)

            KEY_WEBDAV_TAKEOVER -> webdavTakeover = source.getBoolean(key, false)

            Config.KEY_LOCAL_FLAG_MODE -> localFlagModeIndex = flagModeIndexOf(
                source.getString(key, Config.DEFAULT_LOCAL_FLAG_MODE)
            )

            Config.KEY_UPLOAD_CONCURRENCY -> concurrencyIndex = concurrencyIndexOf(
                source.getInt(key, Config.DEFAULT_UPLOAD_CONCURRENCY)
            )

            Config.KEY_DOWNLOAD_CONCURRENCY -> downloadConcurrencyIndex = downloadConcurrencyIndexOf(
                source.getInt(key, Config.DEFAULT_DOWNLOAD_CONCURRENCY)
            )

            Config.KEY_MAX_UPLOAD_BYTES -> maxUploadBytesIndex = sizeCapIndexOf(
                readLong(source, key, Config.DEFAULT_MAX_UPLOAD_BYTES)
            )

            Config.KEY_REPLACE_MODE -> replaceModeIndex =
                modeIndexOf(source.getString(key, Config.DEFAULT_REPLACE_MODE))

            Config.KEY_SLIM_ENABLED ->
                slimEnabled = source.getBoolean(key, Config.DEFAULT_SLIM_ENABLED)

            KEY_SLIM_UPLOAD_PREVIEW ->
                slimUploadPreview = source.getBoolean(key, DEFAULT_SLIM_UPLOAD_PREVIEW)

            Config.KEY_TRASH_SYNC_ENABLED ->
                trashSyncEnabled = source.getBoolean(key, Config.DEFAULT_TRASH_SYNC_ENABLED)

            Config.KEY_BACKUP_ENABLED -> {
                if (!source.getBoolean(key, Config.DEFAULT_BACKUP_ENABLED)) {
                    replaceModeIndex = MODE_VALUES.lastIndex
                }
            }

            KEY_THEME_MODE -> themeModeIndex = source.getInt(key, THEME_SYSTEM).coerceIn(0, 2)
        }
    }

    private fun scheduleWrite(key: String, value: Any) {
        pendingValues[key] = value
        pendingJob?.cancel()
        pendingJob = launch {
            delay(DEBOUNCE_MS)
            pendingJob = null
            flushPending()
        }
    }

    private fun writeNow(key: String, value: Any) = writeBatch(mapOf(key to value))

    private fun writeBatch(values: Map<String, Any>) {
        val target = prefs
        if (target == null) {
            writeFailed = true
            return
        }
        try {
            val editor = target.edit()
            for ((key, value) in values) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                }
            }
            editor.apply()
            writeFailed = false
        } catch (t: Throwable) {
            writeFailed = true
            Logger.w("event=ui_write_failed keys=${values.keys}", t)
        }
    }

    // endregion

    sealed interface TestState {
        data object Idle : TestState
        data object Running : TestState
        data object NeedUrl : TestState
        data object Success : TestState
        data object AuthFailed : TestState
        /** 连得上、认证过，但这个远端目录不接受写入（夸克这类挂载就是这种） */
        data class NotWritable(val detail: String) : TestState
        data class Failure(val detail: String) : TestState
    }

    /**
     * "重置已上传标记"的结果。
     *
     * <p>因为走的是一条单向广播，界面拿不到相册侧的返回值 —— 相册不在场时广播被静默丢弃，
     * 而我们**刻意**不因此把相册拉起来（那会让模块 App 反过来主宰相册进程的生命周期）。
     * 所以 [Sent] 的语义是"命令已发出"，不是"已完成"；真实改动行数记在相册侧日志里
     * （`event=reset_uploaded rows=N`）。
     */
    sealed interface ResetState {
        data object Idle : ResetState
        data object Running : ResetState
        data object Sent : ResetState
        data class Failed(val detail: String) : ResetState
    }

    companion object {
        /**
         * 设置页每一个可交互项的稳定 id（= 落盘键，顺序即界面顺序）。
         *
         * <p>这里只列**已有**的键：用来核对分组没漏项也没重项（见 SettingsSectionsTest），
         * 不新增任何存储语义，也不改变读写方式。测试连接与重置上传标记是纯界面按钮、
         * 没有配置可写，故不在本表内 —— 它们列在 [UI_ONLY_IDS] 里。
         */
        val ALL_SETTING_KEYS: List<String> = listOf(
            Config.KEY_BASE_URL,
            Config.KEY_USERNAME,
            Config.KEY_PASSWORD,
            Config.KEY_REMOTE_ROOT,
            Config.KEY_REPLACE_MODE,
            Config.KEY_WIFI_ONLY,
            Config.KEY_AUTO_DOWNLOAD,
            Config.KEY_REMOTE_LAYOUT,
            Config.KEY_VERIFY_ASYNC,
            Config.KEY_SKIP_EXISTING_REMOTE,
            KEY_WEBDAV_TAKEOVER,
            Config.KEY_UPLOAD_CONCURRENCY,
            Config.KEY_DOWNLOAD_CONCURRENCY,
            Config.KEY_MAX_UPLOAD_BYTES,
            Config.KEY_PRESERVE_METADATA,
            Config.KEY_PRESERVE_HEIC_FORMAT,
            Config.KEY_LOCAL_FLAG_MODE,
            Config.KEY_BACKUP_ENABLED,
            Config.KEY_SLIM_ENABLED,
            KEY_SLIM_UPLOAD_PREVIEW,
            Config.KEY_TRASH_SYNC_ENABLED,
            Config.KEY_UI_MASK,
            KEY_THEME_MODE,
            KEY_VERBOSE_LOG
        )

        /** 备份模式的落盘值，顺序必须与界面选项一致 */
        val MODE_VALUES = listOf(Config.MODE_REPLACE, Config.MODE_MIRROR, Config.MODE_OFF)

        /** 远端目录分法的落盘值，顺序必须与界面选项一致 */
        val LAYOUT_VALUES = listOf(Config.LAYOUT_ALBUM, Config.LAYOUT_DATE, Config.LAYOUT_FLAT)

        /**
         * 记录方式的落盘值，顺序必须与界面选项一致。
         *
         * <p>与别的下拉框不同，这里落盘的不是下标而是字符串 —— 认不出来的值在
         * [Config.readFlagMode] 里会退回默认（共用相册那条记录），那是安全的一侧。
         */
        val FLAG_MODE_VALUES = listOf(Config.FLAG_MODE_SHARED, Config.FLAG_MODE_PER_TARGET)

        /** 并行路数的选项文案，下标 = 路数 - 1 */
        val CONCURRENCY_ITEMS = (1..Config.MAX_UPLOAD_CONCURRENCY).map { it.toString() }

        /** 自动下载并行的选项文案，下标 = 路数 - 1；上限与上传分开配，故另立一份 */
        val DOWNLOAD_CONCURRENCY_ITEMS =
            (1..Config.MAX_DOWNLOAD_CONCURRENCY).map { it.toString() }

        /**
         * 单文件体积上限的落盘值（字节），顺序必须与界面下拉的文案一致：
         * 不限（默认）/ 200MB / 500MB / 1GB / 2GB。
         *
         * <p>这里**不能**引用 [Config.DEFAULT_MAX_UPLOAD_BYTES]：那个默认值是"不限"（0），
         * 而中间那几档是给用户手动收窄用的具体阈值，两者含义不同，混着写会撞出两个 0。
         * 文案在 [SettingsScreen] 里用字符串资源拼，这里只管真值 —— 与并行路数同一个套路。
         */
        val SIZE_CAP_VALUES = listOf(
            0L,
            200L * 1024 * 1024,
            500L * 1024 * 1024,
            1024L * 1024 * 1024,
            2L * 1024 * 1024 * 1024
        )
        val SIZE_CAP_DEFAULT_INDEX = SIZE_CAP_VALUES.indexOf(Config.DEFAULT_MAX_UPLOAD_BYTES).coerceAtLeast(0)

        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        /** 仅界面读取的键，[Config] 不认识它，Hook 侧收到变更事件只会重解析一次 */
        private const val KEY_THEME_MODE = "ui_theme_mode"

        /**
         * “云端同步保存高清预览图”的落盘键。
         *
         * <p>[Config] 不认识它（core 包不在本模块的改动范围），OS4 由 [SettingsMirror] 实时
         * 镜像成 config.json 的 {@code slim.upload_preview}，引擎读的是那一份。
         */
        const val KEY_SLIM_UPLOAD_PREVIEW = "slim_upload_preview"

        /** 默认开：关掉就没有云端高清预览图，换机恢复只能整份拉原图 */
        const val DEFAULT_SLIM_UPLOAD_PREVIEW = true

        /** 详细日志开关：仅界面与模块日志读取，[Config] 不认识它（引擎侧用 config.json 的日志级别） */
        const val KEY_VERBOSE_LOG = "verbose_log"

        /**
         * “接管相册已有照片”的开关。同样是仅界面/相册侧读的键：[Config] 不认识它，
         * 相册进程（`MetadataRestoreJob`）只在收到“接管”命令时才动手。
         *
         * <p>首次进设置页的自动接管不再读它（见 [autoTakeoverOnce]），保留键与回调
         * 只为不改动已有配置。
         */
        const val KEY_WEBDAV_TAKEOVER = "webdavTakeover"

        /**
         * 自动接管是否已经试过（进程级，不是配置）。
         *
         * <p>只在内存里记：App 进程重启后允许再试一次，与“同一进程只跑一次、失败不重试”
         * 的约定一致。
         */
        private var autoTakeoverAttempted = false

        private const val DEBOUNCE_MS = 500L

        private fun modeIndexOf(value: String?): Int {
            val index = MODE_VALUES.indexOf(value)
            return if (index >= 0) index else 0
        }

        private fun layoutIndexOf(value: String?): Int {
            val index = LAYOUT_VALUES.indexOf(value)
            return if (index >= 0) index else 0
        }

        private fun flagModeIndexOf(value: String?): Int {
            val index = FLAG_MODE_VALUES.indexOf(value)
            return if (index >= 0) index else 0
        }

        /**
         * 路数换算成下标，读进来时同样夹一次。
         *
         * <p>与 [Config.clampConcurrency] 同源：老版本或手改的 XML 里可能是 0 或 99，
         * 界面必须显示成真正会生效的那个值，不能让用户以为自己设的是 99。
         */
        private fun concurrencyIndexOf(value: Int): Int {
            return Config.clampConcurrency(value) - 1
        }

        /** 自动下载路数换算成下标，夹取口径与 [Config.clampDownloadConcurrency] 同源 */
        private fun downloadConcurrencyIndexOf(value: Int): Int {
            return Config.clampDownloadConcurrency(value) - 1
        }

        /**
         * 读单文件体积上限。共享偏好里的类型不由我们保证（旧版本没有这个键，手改的 XML
         * 也可能写成 int），所以读不出来就退回默认值 —— 与 [Config] 的读法保持一致。
         */
        private fun readLong(source: SharedPreferences, key: String, fallback: Long): Long {
            return try {
                source.getLong(key, fallback)
            } catch (t: Throwable) {
                fallback
            }
        }

        /**
         * 体积上限的落盘值 -> 下拉下标。
         *
         * <p>认不出来的一律落在**默认档**（500MB），而不是"不限"：这个值的另一侧是
         * "每半小时白烧一个完整请求体"，宁可保守。手改的 XML 写了 300MB 这类中间值也会
         * 显示成 500MB —— 真正生效的仍是那个 300MB（Config 读的是真值），
         * 这里只影响下拉框显示的那一格。
         */
        private fun sizeCapIndexOf(value: Long): Int {
            val index = SIZE_CAP_VALUES.indexOf(value)
            return if (index >= 0) index else SIZE_CAP_DEFAULT_INDEX
        }

        /**
         * 读分目录方式，与 [Config] 的兼容规则保持一致：老配置里只有 flat_path 布尔，
         * 它当初是 true 就说明用户要的是全平铺，别在升级后悄悄改成按相册分。
         */
        private fun readLayout(source: SharedPreferences): String {
            val layout = source.getString(Config.KEY_REMOTE_LAYOUT, null)
            if (!layout.isNullOrBlank()) {
                return layout
            }
            if (source.contains(Config.KEY_FLAT_PATH) && source.getBoolean(Config.KEY_FLAT_PATH, false)) {
                return Config.LAYOUT_FLAT
            }
            return Config.DEFAULT_REMOTE_LAYOUT
        }
    }
}
