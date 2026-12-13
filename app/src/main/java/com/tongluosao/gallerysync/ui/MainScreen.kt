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
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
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
    val schemeMode = when (settings.themeModeIndex) {
        SettingsModel.THEME_LIGHT -> ColorSchemeMode.Light
        SettingsModel.THEME_DARK -> ColorSchemeMode.Dark
        else -> ColorSchemeMode.System
    }
    val controller = remember(schemeMode) { ThemeController(colorSchemeMode = schemeMode) }
    MiuixTheme(controller = controller) {
        var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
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
        // 后端识别要在 IO 上跑（要 root 看相册进程），先给 LEGACY 让界面立即可用，识别完再切
        var backend by remember { mutableStateOf(DeviceBackend.LEGACY) }
        LaunchedEffect(Unit) {
            val evidence = withContext(Dispatchers.IO) { RootBackendProbe().probe() }
            backend = evidence.backend
            Logger.i("backend_probe backend=" + evidence.backend + " reason=" + evidence.reason)
        }
        DisposableEffect(screen.observesEngine) {
            if (screen.observesEngine) repository.start()
            onDispose { repository.pause() }
        }
        // 后端确定后把 config.json 读进内存：首页那几个"只在原生引擎生效"的开关要显示真值
        LaunchedEffect(backend) {
            if (backend.isNative) mirror.load()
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
                    screen.parent?.let { screen = it }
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
                        screen.parent?.let { screen = it }
                    }
                )
            }
        }
        // 切换页签或返回上级时同时恢复列表位置和大标题的收起程度。
        states.SaveableStateProvider(screen.name) {
            val scrollBehavior = MiuixScrollBehavior()
            Scaffold(
                topBar = {
                    if (screen.parent == null) {
                        TopAppBar(title = stringResource(screen.title), scrollBehavior = scrollBehavior)
                    } else {
                        SmallTopAppBar(
                            title = stringResource(screen.title),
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
                    if (screen.parent == null) {
                        NavigationBar {
                            NavigationBarItem(
                                selected = screen == Screen.HOME,
                                onClick = { screen = Screen.HOME },
                                icon = remember { MiuixIcons.Symbol.Settings.toImageVector() },
                                label = stringResource(R.string.tab_settings)
                            )
                            NavigationBarItem(
                                selected = screen == Screen.TRANSFERS,
                                onClick = { screen = Screen.TRANSFERS },
                                icon = remember { MiuixIcons.Symbol.Refresh.toImageVector() },
                                label = stringResource(Screen.TRANSFERS.title)
                            )
                            NavigationBarItem(
                                selected = screen == Screen.SLIM,
                                onClick = { screen = Screen.SLIM },
                                icon = remember { MiuixIcons.Symbol.Photos.toImageVector() },
                                label = stringResource(Screen.SLIM.title)
                            )
                        }
                    }
                }
            ) { padding ->
                when (screen) {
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
                    Screen.SLIM -> SlimContent(
                        state = slim,
                        innerPadding = padding,
                        scrollBehavior = scrollBehavior,
                        onStart = onSlimStart,
                        onStop = onSlimStop,
                        staging = staging
                    )
                    else -> SettingsContent(
                        settings, padding, scrollBehavior, screen, repository, control, restore, engine,
                        mirror, backend, onOpen = { screen = it }
                    )
                }
            }
        }
    }
}
