package com.tongluosao.gallerysync.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.Logger
import com.tongluosao.gallerysync.core.MediaScannerSink
import com.tongluosao.gallerysync.core.NativeStatusRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Photos
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
fun MainScreen(
    settings: SettingsModel,
    progress: ProgressModel,
    slim: SlimState,
    staging: SlimStagingModel.State,
    onRequestMediaPermission: () -> Unit,
    onSlimStart: (Int) -> Unit,
    onSlimStop: () -> Unit
) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var slimParent by rememberSaveable { mutableStateOf(Screen.HOME) }
    val open: (Screen) -> Unit = { next ->
        if (next == Screen.NATIVE_SLIM) slimParent = screen
        screen = next
    }
    val parent = if (screen == Screen.NATIVE_SLIM) slimParent else screen.parent
    val states = rememberSaveableStateHolder()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val repository = remember {
        NativeStatusRepository(scope = scope, restoredScanner = MediaScannerSink(context))
    }
    val control = remember { NativeControlModel(repository, scope) }
    val restore = remember { RestoreModel() }
    val engine = remember { EngineConfigModel() }
    val mirror = remember { NativeMirrorModel() }
    LaunchedEffect(mirror.doc) {
        val loaded = mirror.doc as? NativeMirrorModel.Doc.Ready ?: return@LaunchedEffect
        MediaBackupJob.configure(context.applicationContext, loaded.document)
    }
    // 后端识别要在 IO 上跑（要 root 看相册进程），先给 LEGACY 让界面立即可用，识别完再切
    var backend by remember { mutableStateOf(DeviceBackend.LEGACY) }
    LaunchedEffect(Unit) {
        val evidence = withContext(Dispatchers.IO) { RootBackendProbe().probe() }
        backend = evidence.backend
        Logger.i("backend_probe backend=" + evidence.backend + " reason=" + evidence.reason)
    }
    // 原生引擎下底栏"空间优化"也展示引擎状态，需要同样的轮询；旧版相册继续走广播。
    val observeEngine = screen.observesEngine || (screen == Screen.SLIM && backend.isNative)
    DisposableEffect(observeEngine) {
        if (observeEngine) repository.start()
        onDispose { repository.pause() }
    }
    // 后端确定后把 config.json 读进内存：首页那几个"只在原生引擎生效"的开关要显示真值
    LaunchedEffect(backend, settings.ready, restore.saveState, engine.saveState) {
        if (backend.isNative) mirror.load(if (settings.ready) settings.snapshot() else null)
    }
    // Commit a completed form, never a partly typed hostname.
    LaunchedEffect(backend, settings.ready, screen, settings.testState, settings.serverEdited, settings.serverCommitRequested) {
        if (backend.isNative && settings.ready && settings.serverEdited &&
            (screen != Screen.SERVER || settings.serverCommitRequested || settings.testState == SettingsModel.TestState.Success)) {
            mirror.saveServer(settings.consumeServerEdit())
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            restore.close()
            engine.close()
            mirror.close()
            repository.close()
        }
    }
    // 两个编辑器共用一份文件，只在进入对应编辑页时读取最新配置。
    LaunchedEffect(screen) {
        when (screen) {
            Screen.RESTORE -> restore.load()
            Screen.ENGINE -> engine.load()
            Screen.NATIVE_SLIM, Screen.QUEUE, Screen.TRANSFER_QUEUE -> control.clearResult()
            Screen.SLIM -> if (backend.isNative) control.clearResult()
            else -> Unit
        }
    }
    var confirmExit by remember(screen) { mutableStateOf(false) }
    val saving = when (screen) {
        Screen.RESTORE -> restore.saveState == RestoreModel.SaveState.Saving
        Screen.ENGINE -> engine.saveState == EngineConfigModel.SaveState.Saving
        else -> false
    }
    val back = {
        if (!saving) {
            if ((screen == Screen.RESTORE && restore.dirty) || (screen == Screen.ENGINE && engine.dirty)) {
                confirmExit = true
            } else {
                parent?.let { screen = it }
            }
        }
    }
    BackHandler(enabled = screen.parent != null, onBack = back)
    WindowDialog(
        show = confirmExit,
        title = stringResource(R.string.discard_title),
        summary = stringResource(R.string.discard_summary),
        onDismissRequest = { confirmExit = false }
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(BlockGap)) {
            TextButton(
                text = stringResource(R.string.keep_editing), modifier = Modifier.weight(1f),
                onClick = { confirmExit = false }
            )
            TextButton(
                text = stringResource(R.string.discard_changes), modifier = Modifier.weight(1f),
                onClick = {
                    confirmExit = false
                    parent?.let { screen = it }
                }
            )
        }
    }
    // 切换页签或返回上级时同时恢复列表位置和大标题的收起程度。
    PageTransition(screen) { destination ->
        states.SaveableStateProvider(destination.name) {
            val scrollBehavior = MiuixScrollBehavior()
            Scaffold(
                topBar = {
                    if (destination.parent == null) {
                        TopAppBar(title = stringResource(destination.title), scrollBehavior = scrollBehavior)
                    } else {
                        SmallTopAppBar(
                            title = stringResource(destination.title),
                            scrollBehavior = scrollBehavior,
                            navigationIcon = {
                                IconButton(onClick = back, enabled = !saving) {
                                    Icon(
                                        painter = rememberSymbolPainter(MiuixIcons.Symbol.Back),
                                        contentDescription = stringResource(R.string.action_back)
                                    )
                                }
                            }
                        )
                    }
                },
                bottomBar = {
                    if (destination.parent == null) {
                        NavigationBar {
                            NavigationBarItem(
                                selected = destination == Screen.HOME,
                                onClick = { screen = Screen.HOME },
                                icon = remember { MiuixIcons.Symbol.Settings.toImageVector() },
                                label = stringResource(R.string.tab_settings)
                            )
                            NavigationBarItem(
                                selected = destination == Screen.TRANSFERS,
                                onClick = { screen = Screen.TRANSFERS },
                                icon = remember { MiuixIcons.Symbol.Refresh.toImageVector() },
                                label = stringResource(Screen.TRANSFERS.title)
                            )
                            NavigationBarItem(
                                selected = destination == Screen.SLIM,
                                onClick = { screen = Screen.SLIM },
                                icon = remember { MiuixIcons.Symbol.Photos.toImageVector() },
                                label = stringResource(Screen.SLIM.title)
                            )
                        }
                    }
                }
            ) { padding ->
                when (destination) {
                    Screen.TRANSFERS -> ProgressContent(
                        progress = progress,
                        innerPadding = padding,
                        scrollBehavior = scrollBehavior,
                        onRequestMediaPermission = onRequestMediaPermission,
                        quota = settings.remoteQuota,
                        quotaConfigured = settings.quotaConfigured,
                        onRefreshQuota = { settings.refreshQuotaIfStale() },
                        native = repository.state.collectAsState().value,
                        // 进度页自带下载控制：暂停/恢复/重试失败项/立即下载
                        controlState = control.state.collectAsState().value,
                        onControl = control::send
                    )
                    // 原生引擎下旧版的 CMD_SLIM_START 广播通道不再由相册接收；空间优化页直接
                    // 复用原生引擎的状态卡与控制（含压图预置 + slim_now），旧版相册保留原页面。
                    Screen.SLIM -> if (backend.isNative) {
                        SettingsContent(
                            settings, padding, scrollBehavior, Screen.NATIVE_SLIM,
                            repository, control, restore, engine, mirror, backend,
                            progress.mediaPermission, onRequestMediaPermission,
                            onOpen = open
                        )
                    } else {
                        SlimContent(
                            state = slim,
                            innerPadding = padding,
                            scrollBehavior = scrollBehavior,
                            onStart = onSlimStart,
                            onStop = onSlimStop,
                            staging = staging
                        )
                    }
                    else -> SettingsContent(
                        settings, padding, scrollBehavior, destination, repository, control, restore, engine,
                        mirror, backend, progress.mediaPermission, onRequestMediaPermission,
                        onOpen = open
                    )
                }
            }
        }
    }
}
