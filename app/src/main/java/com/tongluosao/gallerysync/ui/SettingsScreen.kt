package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.Config
import com.tongluosao.gallerysync.core.BackupMode
import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeStatusPhase
import com.tongluosao.gallerysync.core.NativeStatusRepository
import com.tongluosao.gallerysync.core.NativeStatusUiState
import com.tongluosao.gallerysync.core.RootSelfCheck
import com.tongluosao.gallerysync.ui.SettingsModel.ResetState
import com.tongluosao.gallerysync.ui.SettingsModel.TestState
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.icon.symbol.DigitalStatistics
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Photos
import top.yukonga.miuix.kmp.icon.symbol.Processor
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun SettingsContent(
    model: SettingsModel,
    innerPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    screen: Screen,
    repository: NativeStatusRepository,
    control: NativeControlModel,
    restore: RestoreModel,
    engine: EngineConfigModel,
    mirror: NativeMirrorModel,
    backend: DeviceBackend,
    mediaPermission: Boolean,
    onRequestMediaPermission: () -> Unit,
    onOpen: (Screen) -> Unit
) {
    if (screen == Screen.ALBUMS) {
        // 相册选择页自己管理列表与缩略图，不嵌套进通用 LazyColumn
        val direction = LocalLayoutDirection.current
        AlbumPickerContent(
            mirror = mirror,
            native = backend.isNative,
            mediaPermission = mediaPermission,
            onRequestMediaPermission = onRequestMediaPermission,
            modifier = Modifier.imePadding().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                start = innerPadding.calculateStartPadding(direction),
                end = innerPadding.calculateEndPadding(direction),
                top = innerPadding.calculateTopPadding() + SectionGap,
                bottom = innerPadding.calculateBottomPadding() + BottomSpace
            )
        )
        return
    }
    LaunchedEffect(model.ready, model.backupEnabled, BackupMode.ready(model.baseUrl)) {
        model.autoTakeoverOnce()
    }
    val direction = LocalLayoutDirection.current
    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding().overScrollVertical()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        contentPadding = PaddingValues(
            start = innerPadding.calculateStartPadding(direction),
            end = innerPadding.calculateEndPadding(direction),
            top = innerPadding.calculateTopPadding() + SectionGap,
            bottom = innerPadding.calculateBottomPadding() + BottomSpace
        ),
        verticalArrangement = Arrangement.spacedBy(BlockGap)
    ) {
        if (screen == Screen.HOME || screen.settings != null) {
            if (!model.ready) item(key = "service") {
                StatusBanner(stringResource(R.string.msg_service_unavailable))
            }
            if (model.writeFailed) item(key = "write") {
                StatusBanner(stringResource(R.string.msg_write_failed))
            }
        }
        when (screen) {
            Screen.HOME -> item(key = "home") { SettingsHome(model, mirror, backend, onOpen) }
            Screen.ADVANCED -> {
                item(key = "advanced") { AdvancedSettings(mirror, backend, repository, onOpen, model.backupEnabled) }
                item(key = "issue-log") { IssueLogCard(model, mirror, backend.isNative, repository) }
            }
            Screen.ENGINE -> item { EngineConfigCard(engine) }
            Screen.RESTORE -> item {
                RestoreCard(restore, repository.state.collectAsState().value)
                if (backend.isNative && restore.saveState == RestoreModel.SaveState.Saved) {
                    ApplySettingsButton(R.string.native_restart, mirror::restartGallery)
                }
            }
            Screen.DIAGNOSTICS -> {
                item {
                    Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
                        BasicComponent(
                            title = stringResource(R.string.framework_title),
                            summary = if (model.frameworkName.isBlank()) {
                                stringResource(R.string.framework_status_unknown)
                            } else {
                                stringResource(R.string.framework_status_connected,
                                    model.frameworkName, model.frameworkVersion, model.frameworkApi)
                            }
                        )
                    }
                }
                item {
                    Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
                        BasicComponent(
                            title = stringResource(R.string.page_advanced),
                            summary = stringResource(
                                if (backend.isNative) R.string.backend_native else R.string.backend_legacy
                            )
                        )
                    }
                }
                item(key = "selfcheck") { RootSelfCheckCard() }
            }
            Screen.QUEUE, Screen.TRANSFER_QUEUE -> item {
                NativeDownloadsCard(repository.state.collectAsState().value,
                    control.state.collectAsState().value, control::send)
            }
            Screen.NATIVE_SLIM -> item {
                NativeSlimCard(repository.state.collectAsState().value,
                    control.state.collectAsState().value, control::send) { path ->
                    control.send(NativeControlAction.RESTORE_ORIGINAL, path = path)
                }
            }
            // 服务器页有自己的骨架（连接概况卡 + 两张分组表单卡 + 整宽主按钮），
            // 不再走 PageContent 的通用分段渲染
            Screen.SERVER -> item(key = "server") {
                ServerPage(model)
                if (backend.isNative) {
                    HintLine(stringResource(R.string.native_server_hint))
                    MirrorStatusHint(mirror)
                }
            }
            Screen.SPACE -> item(key = "space") {
                Column(verticalArrangement = Arrangement.spacedBy(BlockGap)) {
                    PageContent(SettingsPage.SPACE, model)
                    // 空间优化与小米云自动备份是互斥取舍，引导就地放在这一页，
                    // 不必让用户自己摸到"高级与调试"里去找那个入口
                    CloudSyncCard()
                }
            }
            Screen.TRANSFERS, Screen.SLIM -> error("Unexpected settings destination: $screen")
            else -> item(key = screen.name) {
                val busy = screen == Screen.MAINTENANCE && backend.isNative &&
                    repository.state.collectAsState().value.uploadInProgress()
                PageContent(requireNotNull(screen.settings), model, mirror, backend, busy)
            }
        }
    }
}

/**
 * 首页 = 四块白话分区，不再有"原生 xxx"专属卡片。
 *
 * <p>为什么把引擎特有的开关留在原位而不是隐藏：同一份 APK 会被装到 OS1/OS3（Java 版相册）
 * 和 OS4（原生引擎）上。后端不同就少几行，用户会以为"我的手机功能更少"；把这些行显示成
 * 灰掉的开关 + 一句"本机由相册自带流程处理"，两种机器的设置项才对得上，也不会假装能拨。
 */
@Composable
private fun SettingsHome(
    model: SettingsModel,
    mirror: NativeMirrorModel,
    backend: DeviceBackend,
    onOpen: (Screen) -> Unit
) {
    val native = backend.isNative
    Column(verticalArrangement = Arrangement.spacedBy(SectionGap)) {
        SmallTitle(text = stringResource(R.string.group_cloud))
        Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
            ArrowPreference(
                title = stringResource(R.string.page_server),
                summary = serverSummary(model),
                startAction = { FeatureIcon(MiuixIcons.Symbol.CloudFill) },
                onClick = { onOpen(Screen.SERVER) },
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 20.dp)
            )
        }
        SettingsGroup(R.string.group_backup) {
            SwitchPreference(
                checked = model.backupEnabled,
                onCheckedChange = { enabled ->
                    model.onBackupEnabledChange(enabled)
                    if (native) mirror.sync(model.snapshot(), backupChanged = true)
                },
                title = stringResource(R.string.label_backup_enabled),
                summary = stringResource(R.string.summary_backup_enabled)
            )
            // 替换模式的后果比一般开关重（云端查看与释放空间会失效），提示贴着这个主开关
            if (model.backupEnabled && model.isReplaceMode) {
                HintLine(stringResource(R.string.warn_replace_mode), error = true)
            }
            SwitchPreference(
                checked = model.autoDownload,
                onCheckedChange = { enabled ->
                    model.onAutoDownloadChange(enabled)
                    mirrorAfterPrefs(mirror, model, backend)
                },
                title = stringResource(R.string.label_auto_fill),
                summary = stringResource(R.string.summary_auto_fill)
            )
            // t2 解绑之后这两行是模块自己的开关：写 SharedPreferences 的模块总开关
            // （OS1/OS3 与 OS4 都生效），OS4 上再镜像进 config.json，后端不再看相册的系统开关。
            SwitchPreference(
                checked = model.trashSyncEnabled,
                onCheckedChange = { enabled ->
                    model.onTrashSyncEnabledChange(enabled)
                    mirrorAfterPrefs(mirror, model, backend)
                },
                title = stringResource(R.string.label_trash_sync),
                summary = stringResource(R.string.summary_trash_sync)
            )
            MirroredSwitch(
                mirror = mirror,
                section = SettingsMirror.SECTION_RESTORE,
                key = SettingsMirror.KEY_PREVIEW_ONLY,
                title = R.string.label_preview_only,
                summary = R.string.summary_preview_only,
                enabled = native
            )
            if (native) {
                val restoring = mirror.bool(SettingsMirror.SECTION_RESTORE, SettingsMirror.KEY_ENABLED)
                val configured = BackupMode.ready(model.baseUrl)
                when {
                    restoring && model.backupEnabled -> HintLine(stringResource(R.string.native_restore_busy))
                    !configured -> HintLine(stringResource(R.string.native_setup_hint))
                    model.ready && mirror.available && model.backupEnabled &&
                        (mirror.document?.get("mode") != "upload" || !mirror.bool("scan", "enabled")) -> {
                        HintLine(stringResource(R.string.native_backup_paused), error = true)
                        ApplySettingsButton(R.string.native_apply_backup,
                            onClick = { mirror.sync(model.snapshot(), backupChanged = true) })
                    }
                }
                MirrorStatusHint(mirror)
            }
            NavRow(
                MiuixIcons.Symbol.Photos, Screen.ALBUMS,
                stringResource(R.string.nav_albums_summary), onOpen
            )
            NavRow(MiuixIcons.Symbol.Refresh, Screen.SYNC, syncSummary(model), onOpen)
            NavRow(
                MiuixIcons.Symbol.Download, Screen.TRANSFERS,
                stringResource(R.string.nav_backup_progress_summary), onOpen
            )
        }
        SettingsGroup(R.string.group_space) {
            SwitchPreference(
                checked = model.slimEnabled,
                onCheckedChange = { enabled ->
                    model.onSlimEnabledChange(enabled)
                    mirrorAfterPrefs(mirror, model, backend)
                },
                title = stringResource(R.string.label_slim_local),
                summary = stringResource(R.string.summary_slim_local)
            )
            // 与上面那个总开关贴在一起：一个决定"本机能不能换掉原图"，一个决定
            // "换掉时云端有没有留高清备份"，分开两页就会有人只开一半
            SwitchPreference(
                checked = model.slimUploadPreview,
                onCheckedChange = { enabled ->
                    model.onSlimUploadPreviewChange(enabled)
                    mirrorAfterPrefs(mirror, model, backend)
                },
                title = stringResource(R.string.label_slim_upload_preview),
                summary = stringResource(R.string.summary_slim_upload_preview)
            )
            NavRow(
                MiuixIcons.Symbol.Photos, Screen.SLIM,
                stringResource(R.string.nav_space_manage_summary), onOpen
            )
            NavRow(
                MiuixIcons.Symbol.Processor, Screen.NATIVE_SLIM,
                stringResource(R.string.nav_native_slim), onOpen
            )
            NavRow(MiuixIcons.Symbol.Tune, Screen.SPACE, spaceSummary(model), onOpen)
            NavRow(
                MiuixIcons.Symbol.Download, Screen.RESTORE,
                stringResource(R.string.nav_restore_summary), onOpen
            )
        }
        SettingsGroup(R.string.group_advanced) {
            NavRow(
                MiuixIcons.Symbol.Info, Screen.ADVANCED,
                stringResource(if (native) R.string.backend_native else R.string.backend_legacy), onOpen
            )
        }
    }
}

/**
 * 高级与调试：引擎状态与能力、四个二级入口、P2.5/P2.6/P3 调试开关、小米云入口。
 *
 * <p>这里只放"排障与试跑"的东西：日常要拨的开关都在首页三块里，重复出现会让人不确定
 * 到底该信哪一处。
 */
@Composable
private fun AdvancedSettings(
    mirror: NativeMirrorModel,
    backend: DeviceBackend,
    repository: NativeStatusRepository,
    onOpen: (Screen) -> Unit,
    backupEnabled: Boolean
) {
    val native = backend.isNative
    Column(verticalArrangement = Arrangement.spacedBy(SectionGap)) {
        SettingsGroup(R.string.group_advanced) {
            NavRow(
                MiuixIcons.Symbol.Tune, Screen.MAINTENANCE,
                stringResource(if (native) R.string.maintenance_native_summary else R.string.maintenance_java_summary),
                onOpen
            )
            NavRow(MiuixIcons.Symbol.Processor, Screen.ENGINE, stringResource(R.string.nav_engine), onOpen)
            NavRow(MiuixIcons.Symbol.Download, Screen.QUEUE, stringResource(R.string.nav_queue), onOpen)
            NavRow(
                MiuixIcons.Symbol.Photos, Screen.NATIVE_SLIM,
                stringResource(R.string.nav_native_slim), onOpen
            )
            NavRow(
                MiuixIcons.Symbol.DigitalStatistics, Screen.DIAGNOSTICS,
                stringResource(R.string.nav_diagnostics), onOpen
            )
        }
        NativeEngineCard(repository)
        if (native && backupEnabled && BackupMode.restoring(repository.state.collectAsState().value.status?.mode)) {
            HintLine(stringResource(R.string.native_restore_busy), error = true)
        }
        if (native) MirrorStatusHint(mirror)
        CapabilityCard(repository.state.collectAsState().value)
        SettingsGroup(R.string.group_debug) {
            MirroredSwitch(
                mirror = mirror,
                section = SettingsMirror.SECTION_PATCH,
                key = SettingsMirror.KEY_ENABLED,
                title = R.string.label_text_rewrite,
                summary = R.string.summary_text_rewrite,
                enabled = native
            )
            MirroredSwitch(
                mirror = mirror,
                section = SettingsMirror.SECTION_PROBE,
                key = SettingsMirror.KEY_ENABLED,
                title = R.string.label_probe,
                summary = R.string.summary_probe,
                enabled = native
            )
            MirroredSwitch(
                mirror = mirror,
                section = SettingsMirror.SECTION_P31,
                key = SettingsMirror.KEY_ENABLED,
                title = R.string.label_p3_openat,
                summary = R.string.summary_p3_openat,
                enabled = native
            )
            MirroredSwitch(
                mirror = mirror,
                section = SettingsMirror.SECTION_P33,
                key = SettingsMirror.KEY_ENABLED,
                title = R.string.label_p3_video,
                summary = R.string.summary_p3_video,
                enabled = native
            )
            HintLine(
                stringResource(
                    if (native) R.string.adv_debug_hint else R.string.adv_debug_native_only
                )
            )
        }
        CloudSyncCard()
    }
}

/**
 * 直接落在 config.json 里的开关（删除同步、下载时自动优化照片、空间优化、P2.5/P2.6/P3）。
 *
 * <p>值从 [NativeMirrorModel] 的文档快照读，拨动后"读整份 → 改这个键 → 写回"。LEGACY 下
 * 不隐藏：开关灰着 + 一句本机由相册自带流程处理，比"这行凭空消失"诚实。
 */
@Composable
private fun MirroredSwitch(
    mirror: NativeMirrorModel,
    section: String,
    key: String,
    title: Int,
    summary: Int,
    enabled: Boolean
) {
    SwitchPreference(
        checked = mirror.bool(section, key),
        onCheckedChange = { if (enabled) mirror.setBool(section, key, it) },
        title = stringResource(title),
        summary = stringResource(if (enabled) summary else R.string.native_only_summary),
        enabled = enabled
    )
}

/**
 * 镜像失败必须露出来：读不到/写不进时开关仍会跟着手指动（Compose 的视觉状态），
 * 但 config.json 一个字都没变。这行就是"它其实没存进去"的唯一提示。
 */
@Composable
private fun MirrorStatusHint(mirror: NativeMirrorModel) {
    val state = mirror.saveState
    val reason = (state as? NativeMirrorModel.SaveState.Failed)?.reason ?: mirror.reason
    if (reason != null) {
        HintLine(stringResource(R.string.mirror_save_failed, reason), error = true)
    } else if (state == NativeMirrorModel.SaveState.Saved) {
        HintLine(stringResource(R.string.engine_cfg_saved))
        ApplySettingsButton(R.string.native_restart, mirror::restartGallery)
    }
}

/** 写 SharedPreferences 的开关改完之后，OS4 上顺手把整份设置镜像进 config.json */
private fun mirrorAfterPrefs(mirror: NativeMirrorModel, model: SettingsModel, backend: DeviceBackend) {
    if (backend.isNative) mirror.sync(model.snapshot())
}

@Composable
private fun NavRow(icon: VariableSymbol, target: Screen, summary: String, onOpen: (Screen) -> Unit) {
    ArrowPreference(
        title = stringResource(target.title),
        summary = summary,
        onClick = { onOpen(target) },
        startAction = {
            Icon(painter = rememberSymbolPainter(icon), contentDescription = null,
                tint = MiuixTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        }
    )
}

/** 只显示主机，不展示账号、密码和目录。 */
@Composable
private fun serverSummary(model: SettingsModel): String {
    val url = model.baseUrl.trim()
    if (url.isEmpty()) return stringResource(R.string.nav_value_unset)
    val state = when (model.testState) {
        TestState.Success -> R.string.nav_status_connected
        TestState.Running -> R.string.nav_status_testing
        TestState.AuthFailed, is TestState.NotWritable, is TestState.Failure -> R.string.nav_status_failed
        else -> R.string.nav_status_configured
    }
    return stringResource(R.string.nav_server_summary, Config.safeHost(url), stringResource(state))
}

@Composable
private fun syncSummary(model: SettingsModel): String {
    if (!model.backupEnabled) return stringResource(R.string.mode_off)
    // 首页已经有主开关，这里只说"怎么传"：网络条件 + 目录分法
    return stringResource(
        R.string.nav_sync_summary,
        stringResource(if (model.wifiOnly) R.string.nav_wifi_only else R.string.nav_any_network),
        stringResource(
            when (model.layoutIndex) {
                0 -> R.string.layout_album
                1 -> R.string.layout_date
                else -> R.string.layout_flat
            }
        )
    )
}

/** 空间优化摘要：保留元数据 · 保持 HEIC */
@Composable
private fun spaceSummary(model: SettingsModel): String = stringResource(
    R.string.nav_space_summary,
    stringResource(
        if (model.preserveMetadata) R.string.nav_keep_metadata else R.string.nav_drop_metadata
    ),
    stringResource(
        if (model.preserveHeicFormat) R.string.nav_keep_heic else R.string.nav_to_jpeg
    )
)

/** 外观与维护摘要：标记记录方式 · 主题 */
@Composable
private fun maintenanceSummary(model: SettingsModel): String = stringResource(
    R.string.nav_maintenance_summary,
    stringResource(
        if (model.localFlagModeIndex == 0) R.string.nav_flag_shared else R.string.nav_flag_per_target
    ),
    stringResource(
        when (model.themeModeIndex) {
            SettingsModel.THEME_LIGHT -> R.string.theme_mode_light
            SettingsModel.THEME_DARK -> R.string.theme_mode_dark
            else -> R.string.theme_mode_system
        }
    )
)

/** 长设置页按用途拆卡，仍由 SettingsPage 统一声明配置归属和顺序。 */
@Composable
private fun PageContent(
    page: SettingsPage,
    model: SettingsModel,
    mirror: NativeMirrorModel? = null,
    backend: DeviceBackend? = null,
    uploadBusy: Boolean = false
) {
    val focusManager = LocalFocusManager.current
    Column(verticalArrangement = Arrangement.spacedBy(BlockGap)) {
        val runs = runsOf(page.items)
        val visible = if (page == SettingsPage.MAINTENANCE) runs.sortedBy { it.kind != ItemKind.ACTION } else runs
        for (run in visible) {
            when (run.kind) {
                // 目前没有哪一页还留着裸输入框（服务器页自己排卡），保留这条通路只是
                // 为了让"以后往某页加一个输入框"不必再动渲染代码：照样进一张分组卡
                ItemKind.FIELD -> SettingsGroup(R.string.server_section_account) {
                    run.ids.forEach { FormField(it, model, focusManager) }
                }
                ItemKind.ACTION -> Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
                    SmallTitle(text = stringResource(R.string.section_maintenance))
                    run.ids.sortedBy { it != SettingId.RESET_UPLOADED }.forEach {
                        ActionItem(it, model, mirror?.takeIf { backend?.isNative == true }, uploadBusy)
                    }
                }
                ItemKind.PREFERENCE -> {
                    val groups = run.ids.groupBy { id ->
                        when (id) {
                            SettingId.UPLOAD_CONCURRENCY, SettingId.MAX_UPLOAD_BYTES -> R.string.group_limits
                            SettingId.REMOTE_LAYOUT, SettingId.VERIFY_ASYNC, SettingId.SKIP_EXISTING_REMOTE,
                            SettingId.WEBDAV_TAKEOVER -> R.string.group_files
                            SettingId.DOWNLOAD_CONCURRENCY -> R.string.progress_download_section
                            SettingId.UI_MASK, SettingId.THEME_MODE -> R.string.section_appearance
                            SettingId.LOCAL_FLAG_MODE, SettingId.VERBOSE_LOG -> R.string.group_records
                            SettingId.PRESERVE_METADATA, SettingId.PRESERVE_HEIC_FORMAT -> R.string.group_format
                            else -> R.string.group_backup
                        }
                    }
                    groups.forEach { (title, ids) ->
                        SettingsGroup(title) { ids.forEach { PrefItem(it, model, mirror, backend) } }
                    }
                }
            }
        }
    }
}

/**
 * 卡片里的一个下拉框或开关。默认值、落盘键与回调全部来自 [SettingsModel]，这里只管文案。
 *
 * <p>对服务器页可见：目录结构那一行要和远端根目录同处一张卡，因此由 [ServerPage] 直接调用。
 */
@Composable
internal fun PrefItem(
    id: String,
    model: SettingsModel,
    mirror: NativeMirrorModel? = null,
    backend: DeviceBackend? = null
) {
    when (id) {
        // 备份模式不再有独立下拉：首页的"自动备份到云端"就是它（开 = replace、关 = off）。
        // 保留原有落盘值，所以历史上选过"双写"的机器仍然按双写跑。
        SettingId.WIFI_ONLY -> SwitchPreference(
            checked = model.wifiOnly,
            onCheckedChange = {
                model.onWifiOnlyChange(it)
                if (backend?.isNative == true) mirror?.sync(model.snapshot())
            },
            title = stringResource(R.string.label_wifi_only),
            summary = stringResource(R.string.summary_wifi_only)
        )

        SettingId.AUTO_DOWNLOAD -> SwitchPreference(
            checked = model.autoDownload,
            onCheckedChange = model::onAutoDownloadChange,
            title = stringResource(R.string.label_auto_download),
            summary = stringResource(R.string.summary_auto_download)
        )

        SettingId.REMOTE_LAYOUT -> OverlayDropdownPreference(
            items = listOf(
                stringResource(R.string.layout_album),
                stringResource(R.string.layout_date),
                stringResource(R.string.layout_flat)
            ),
            selectedIndex = model.layoutIndex,
            title = stringResource(R.string.label_remote_layout),
            summary = stringResource(when (model.layoutIndex) {
                0 -> R.string.layout_album_example
                1 -> R.string.layout_date_example
                else -> R.string.layout_flat_example
            }),
            onSelectedIndexChange = model::onLayoutChange
        )

        SettingId.VERIFY_ASYNC -> SwitchPreference(
            checked = model.verifyAsync,
            onCheckedChange = model::onVerifyAsyncChange,
            title = stringResource(R.string.label_verify_async),
            summary = stringResource(R.string.summary_verify_async)
        )

        SettingId.SKIP_EXISTING_REMOTE -> SwitchPreference(
            checked = model.skipExistingRemote,
            onCheckedChange = model::onSkipExistingRemoteChange,
            title = stringResource(R.string.label_skip_existing_remote),
            summary = stringResource(R.string.summary_skip_existing_remote)
        )

        SettingId.WEBDAV_TAKEOVER -> SwitchPreference(
            checked = model.webdavTakeover,
            onCheckedChange = model::onWebdavTakeoverChange,
            title = stringResource(R.string.label_webdav_takeover),
            summary = stringResource(R.string.summary_webdav_takeover)
        )

        SettingId.UPLOAD_CONCURRENCY -> ConcurrencySlider(
            index = model.concurrencyIndex,
            max = Config.MAX_UPLOAD_CONCURRENCY,
            title = stringResource(R.string.label_upload_concurrency),
            summary = stringResource(R.string.summary_upload_concurrency),
            onChange = { index ->
                model.onConcurrencyChange(index)
                if (backend?.isNative == true) mirror?.sync(model.snapshot())
            }
        )

        SettingId.DOWNLOAD_CONCURRENCY -> ConcurrencySlider(
            index = model.downloadConcurrencyIndex,
            max = Config.MAX_DOWNLOAD_CONCURRENCY,
            title = stringResource(R.string.label_download_concurrency),
            summary = stringResource(R.string.summary_download_concurrency),
            onChange = { index ->
                model.onDownloadConcurrencyChange(index)
                if (backend?.isNative == true) mirror?.sync(model.snapshot())
            }
        )

        SettingId.MAX_UPLOAD_BYTES -> OverlayDropdownPreference(
            items = listOf(
                stringResource(R.string.size_cap_unlimited),
                stringResource(R.string.size_cap_200mb),
                stringResource(R.string.size_cap_500mb),
                stringResource(R.string.size_cap_1gb),
                stringResource(R.string.size_cap_2gb)
            ),
            selectedIndex = model.maxUploadBytesIndex,
            title = stringResource(R.string.label_max_upload_bytes),
            summary = stringResource(R.string.summary_max_upload_bytes),
            onSelectedIndexChange = {
                model.onMaxUploadBytesChange(it)
                if (backend?.isNative == true) mirror?.sync(model.snapshot())
            }
        )

        SettingId.PRESERVE_METADATA -> SwitchPreference(
            checked = model.preserveMetadata,
            onCheckedChange = model::onPreserveMetadataChange,
            title = stringResource(R.string.label_preserve_metadata),
            summary = stringResource(R.string.summary_preserve_metadata)
        )

        SettingId.PRESERVE_HEIC_FORMAT -> SwitchPreference(
            checked = model.preserveHeicFormat,
            onCheckedChange = model::onPreserveHeicFormatChange,
            title = stringResource(R.string.label_preserve_heic_format),
            summary = stringResource(R.string.summary_preserve_heic_format)
        )

        SettingId.VERBOSE_LOG -> {
            val native = mirror?.takeIf { backend?.isNative == true }
            val until = maxOf(model.verboseUntil, native?.verboseUntil ?: 0L)
            var now by remember(until) { mutableStateOf(System.currentTimeMillis()) }
            LaunchedEffect(until) {
                while (Config.verboseActive(until, now)) {
                    kotlinx.coroutines.delay(minOf(15_000L, until - now))
                    now = System.currentTimeMillis()
                }
            }
            val active = Config.verboseActive(until, now)
            SwitchPreference(
                checked = active,
                onCheckedChange = { checked ->
                    val expiry = if (checked) System.currentTimeMillis() + Config.VERBOSE_WINDOW_MS else 0L
                    model.onVerboseLogChange(expiry)
                    native?.setVerboseUntil(expiry)
                },
                title = stringResource(R.string.label_verbose_log),
                summary = if (active) stringResource(R.string.verbose_remaining,
                    (until - now + 59_999L) / 60_000L) else stringResource(R.string.summary_verbose_log),
                enabled = active || (model.ready && (native == null || native.available))
            )
            if (native != null && !native.available) MirrorStatusHint(native)
        }

        SettingId.LOCAL_FLAG_MODE -> OverlayDropdownPreference(
            items = listOf(
                stringResource(R.string.flag_mode_shared),
                stringResource(R.string.flag_mode_per_target)
            ),
            selectedIndex = model.localFlagModeIndex,
            title = stringResource(R.string.label_local_flag_mode),
            summary = stringResource(if (model.localFlagModeIndex == 0) R.string.summary_local_flag_mode
                else R.string.summary_flag_per_target),
            onSelectedIndexChange = model::onLocalFlagModeChange
        )

        SettingId.UI_MASK -> SwitchPreference(
            checked = model.uiMask,
            onCheckedChange = model::onUiMaskChange,
            title = stringResource(R.string.label_ui_mask),
            summary = stringResource(R.string.summary_ui_mask)
        )

        SettingId.THEME_MODE -> OverlayDropdownPreference(
            items = listOf(
                stringResource(R.string.theme_mode_system),
                stringResource(R.string.theme_mode_light),
                stringResource(R.string.theme_mode_dark)
            ),
            selectedIndex = model.themeModeIndex,
            title = stringResource(R.string.label_theme_mode),
            summary = stringResource(R.string.summary_theme_mode),
            onSelectedIndexChange = model::onThemeModeChange
        )

        else -> error("没有为 $id 定义下拉框或开关")
    }
}

/**
 * 并行路数：数值型设置，Miuix 用 [SliderPreference] —— 拖到哪一格松手就落到哪一路，
 * 右侧实时显示"几路"，不用先点开一个下拉再挑。
 *
 * <p>拖动过程中只更新本地值：Slider 每一帧都会回调，直接写配置会把 LSPosed 数据库
 * 刷成一串中间值；松手（[SliderPreference.onValueChangeFinished]）才真正落盘一次。
 * 下标与路数的换算仍走 [SettingsModel] 的既有回调（下标进、真值出）。
 */
@Composable
private fun ConcurrencySlider(
    index: Int,
    max: Int,
    title: String,
    summary: String,
    onChange: (Int) -> Unit
) {
    // index 变了（例如别处写入了新值）就重新取一次，避免滑块停在旧位置
    var pending by remember(index) { mutableFloatStateOf((index + 1).toFloat()) }
    SliderPreference(
        value = pending,
        onValueChange = { pending = it },
        onValueChangeFinished = {
            val picked = pending.roundToInt()
            if (picked - 1 == index) {
                // 拖回原位：把可能带小数尾巴的本地值也归位，别在视觉上留个 2.97
                pending = (index + 1).toFloat()
            } else {
                onChange(picked - 1)
            }
        },
        title = title,
        summary = summary,
        valueText = stringResource(R.string.concurrency_value, pending.roundToInt()),
        valueRange = 1f..max.toFloat(),
        steps = (max - 2).coerceAtLeast(0)
    )
}

/**
 * 一个动作项：整行就是一整块可点的卡片（Miuix `BasicComponent`），
 * 与上下那些开关是同一套行高、内边距与按压反馈 —— 之前只剩一行蓝字，既看不出能点，
 * 也不像这一页的一员。
 */
@Composable
private fun ActionItem(id: String, model: SettingsModel, mirror: NativeMirrorModel?, uploadBusy: Boolean) {
    when (id) {
        SettingId.TAKEOVER_NOW -> TakeoverAction(model)
        SettingId.RESET_UPLOADED -> ResetUploadedAction(model, mirror, uploadBusy)
        else -> error("没有为 $id 定义动作项")
    }
}

/**
 * 重新扫描未接管的照片：让相册进程把已有的云端行登记进注册表，一个字节都不下载。
 *
 * <p>不做确认框：它只往注册表补记录 —— 不下载、不删除、不改照片与相册行。
 * 相册需要在运行（广播是单向的，相册不在场时会被静默丢弃）。
 */
@Composable
private fun TakeoverAction(model: SettingsModel) {
    val spec = takeoverResult(model.takeoverState)
    val dismiss = model::dismissTakeoverResult
    // 状态行挂在 bottomAction 里：它属于这一行，不该在卡片外面另起一行飘着
    val result: (@Composable () -> Unit)? = if (spec == null) {
        null
    } else {
        { InlineResultLine(spec.text, spec.color, dismiss) }
    }
    Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
        BasicComponent(
            title = stringResource(R.string.action_rescan_takeover),
            summary = stringResource(R.string.summary_rescan_takeover),
            enabled = model.ready && model.takeoverState !is ResetState.Running,
            onClick = model::takeoverNow,
            bottomAction = result
        )
    }
}

/** A fresh recheck generation would invalidate the progress of the current one. */
internal fun NativeStatusUiState.uploadInProgress(): Boolean {
    if (phase != NativeStatusPhase.ACTIVE) return false
    val current = status ?: return false
    return current.scan?.state == "running" ||
        (current.upload?.running ?: current.queue?.uploading ?: 0L) > 0 ||
        (current.upload?.queued ?: current.queue?.pending ?: 0L) > 0 ||
        (current.upload?.postProcessing ?: 0L) > 0
}

/** OS4 核对云端备份，旧版重置已上传标记。确认文案与执行的操作保持一致。 */
@Composable
private fun ResetUploadedAction(model: SettingsModel, mirror: NativeMirrorModel?, uploadBusy: Boolean) {
    val native = mirror != null
    var confirming by remember { mutableStateOf(false) }
    LaunchedEffect(uploadBusy) { if (uploadBusy) confirming = false }
    val spec = resetResult(model.resetState)
    val dismiss = model::dismissResetResult
    val result: (@Composable () -> Unit)? = if (spec == null) {
        null
    } else {
        { InlineResultLine(spec.text, spec.color, dismiss) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
        Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
            BasicComponent(
                title = stringResource(if (native) R.string.native_recheck else R.string.action_reset_uploaded),
                titleColor = BasicComponentDefaults.titleColor(
                    color = if (native) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error
                ),
                summary = stringResource(when {
                    uploadBusy -> R.string.native_recheck_busy
                    native -> R.string.native_recheck_hint
                    else -> R.string.summary_reset_uploaded
                }),
                enabled = if (mirror != null) !uploadBusy && mirror.available && mirror.saveState != NativeMirrorModel.SaveState.Saving
                    else model.ready && model.isReplaceMode && model.resetState !is ResetState.Running,
                onClick = { confirming = true },
                bottomAction = result
            )
        }
        // 替换模式下相册的"已上传"标记归模块管，重置才有意义；别的模式下相册自己
        // 还在跟小米云打交道，替它重置等于打乱它自己的账
        if (mirror != null) MirrorStatusHint(mirror)
        else if (!model.isReplaceMode) {
            HintLine(stringResource(R.string.warn_reset_needs_replace), error = true)
        }
    }

    WindowDialog(
        show = confirming && !uploadBusy,
        title = stringResource(if (native) R.string.native_recheck else R.string.dialog_reset_title),
        summary = stringResource(if (native) R.string.native_recheck_hint else R.string.dialog_reset_summary),
        onDismissRequest = { confirming = false },
        content = {
            val dismissState = LocalDismissState.current
            Row(horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dismissState?.invoke() },
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(20.dp))
                TextButton(
                    text = stringResource(if (native) R.string.native_recheck_confirm else R.string.action_reset_confirm),
                    onClick = {
                        if (mirror != null) mirror.recheck() else model.resetUploaded()
                        dismissState?.invoke()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary()
                )
            }
        }
    )
}

/** 一次动作的结果：文案 + 该用什么颜色（成功、进行中、失败各有各的色） */
private class ResultSpec(val text: String, val color: Color)

@Composable
internal fun TestResultText(state: TestState) {
    val text = when (state) {
        TestState.Idle -> null
        TestState.Running -> stringResource(R.string.msg_testing)
        TestState.NeedUrl -> stringResource(R.string.msg_fill_url)
        TestState.Success -> stringResource(R.string.msg_test_ok)
        TestState.AuthFailed -> stringResource(R.string.msg_test_auth)
        is TestState.NotWritable -> stringResource(R.string.msg_test_not_writable, state.detail)
        is TestState.Failure -> stringResource(R.string.msg_test_failed, state.detail)
    }
    val color = when (state) {
        TestState.Success -> MiuixTheme.colorScheme.primary
        TestState.Running -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        // 除成功与"测试中"之外都是要用户处理的问题，统一用告警色
        else -> MiuixTheme.colorScheme.error
    }
    if (text != null) {
        ResultLine(text, color)
    }
}

@Composable
private fun takeoverResult(state: ResetState): ResultSpec? {
    val text = when (state) {
        ResetState.Idle -> null
        ResetState.Running -> stringResource(R.string.msg_takeover_running)
        ResetState.Sent -> stringResource(R.string.msg_takeover_sent)
        is ResetState.Failed -> stringResource(R.string.msg_takeover_failed, state.detail)
    } ?: return null
    val color = when (state) {
        ResetState.Sent -> MiuixTheme.colorScheme.primary
        ResetState.Running -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        else -> MiuixTheme.colorScheme.error
    }
    return ResultSpec(text, color)
}

@Composable
private fun resetResult(state: ResetState): ResultSpec? {
    val text = when (state) {
        ResetState.Idle -> null
        ResetState.Running -> stringResource(R.string.msg_reset_running)
        ResetState.Sent -> stringResource(R.string.msg_reset_sent)
        is ResetState.Failed -> stringResource(R.string.msg_reset_failed, state.detail)
    } ?: return null
    val color = when (state) {
        ResetState.Sent -> MiuixTheme.colorScheme.primary
        ResetState.Running -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        else -> MiuixTheme.colorScheme.error
    }
    return ResultSpec(text, color)
}

/** 动作结果一行：点一下可以收起（不需要用户处理，只是别一直留在页面上） */
@Composable
private fun ResultLine(text: String, color: Color) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = HintMargin),
        style = MiuixTheme.textStyles.body2,
        color = color
    )
}

/** 卡片行内的结果行：左右内边距已经由 BasicComponent 的 16dp 提供，这里不再重复让位 */
@Composable
private fun InlineResultLine(text: String, color: Color, onDismiss: () -> Unit) {
    Text(
        text = text,
        modifier = Modifier
            .clickable { onDismiss() }
            .padding(vertical = HintGap),
        style = MiuixTheme.textStyles.body2,
        color = color
    )
}

/**
 * 自检卡片：点一次才跑，结果一步一行。
 *
 * <p>放在"运行诊断"里而不是首页：它要起 su、往引擎目录写探测文件，属于排障动作，
 * 不该出现在日常设置流里。
 */
@Composable
private fun RootSelfCheckCard() {
    var lines by remember { mutableStateOf<List<RootSelfCheck.Line>>(emptyList()) }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
        Column {
            BasicComponent(
                title = stringResource(R.string.diag_selfcheck_title),
                summary = stringResource(R.string.diag_selfcheck_summary)
            )
            lines.forEach { line ->
                BasicComponent(title = line.label, summary = line.value)
            }
            TextButton(
                // 运行中换掉按钮文案：自检要起 su，慢的时候用户得看到自己在等什么
                text = if (running) "自检中…" else stringResource(R.string.diag_selfcheck_run),
                onClick = {
                    if (!running) {
                        running = true
                        lines = emptyList()
                        scope.launch {
                            // root 调用是阻塞 IO，放在 IO 线程；每算出一行就推进 Channel，
                            // 主线程边收边重组——不能等整轮跑完才赋值，否则前面几步的结论永远看不到
                            val events = Channel<RootSelfCheck.Line>(Channel.UNLIMITED)
                            val worker = launch(Dispatchers.IO) {
                                try {
                                    RootSelfCheck().run { line -> events.trySend(line) }
                                } catch (failure: Exception) {
                                    events.trySend(
                                        RootSelfCheck.Line(
                                            "自检异常",
                                            failure.message ?: failure.javaClass.simpleName
                                        )
                                    )
                                } finally {
                                    events.close()
                                }
                            }
                            try {
                                for (line in events) {
                                    lines = lines + line
                                }
                            } finally {
                                worker.cancel()
                                running = false
                            }
                        }
                    }
                },
                enabled = !running,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun ApplySettingsButton(label: Int, onClick: () -> Unit) {
    TextButton(
        text = stringResource(label),
        modifier = Modifier.fillMaxWidth().padding(horizontal = ContentInset, vertical = HintGap),
        onClick = onClick
    )
}

@Composable
internal fun HintLine(text: String, error: Boolean = false, inset: Dp = ContentInset) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = inset, vertical = 4.dp),
        style = MiuixTheme.textStyles.body2,
        color = if (error) {
            MiuixTheme.colorScheme.error
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        }
    )
}

/** 框架未连接 / 写入失败时给一条错误底色的横幅，别让用户以为改过了 */
@Composable
private fun StatusBanner(text: String) {
    Card(
        modifier = Modifier.padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp),
        colors = CardDefaults.defaultColors(
            color = MiuixTheme.colorScheme.errorContainer,
            contentColor = MiuixTheme.colorScheme.onErrorContainer
        )
    ) {
        Text(text = text, style = MiuixTheme.textStyles.body2)
    }
}
