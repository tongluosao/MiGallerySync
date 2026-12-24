package com.tongluosao.gallerysync.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeStatusUiState
import com.tongluosao.gallerysync.core.WebDavQuota
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

/**
 * 多久没收到帧就认为通道断了。
 *
 * 心跳是 2Hz，但队列空着时会降到 5s 一帧，所以判定阈值必须大于 5s，否则队列一空
 * 界面就开始喊"连接可能已断开"。取 12s：漏掉两帧空闲心跳才算异常。
 */
private const val STALE_MS = 12_000L

/** 行内缩略图的边长 */
private val RowThumbSize = 48.dp

/** 行内缩略图的圆角 */
private val RowThumbCorner = 6.dp

/**
 * 行内进度条的高度。
 *
 * <p>不用 Miuix 默认的 6dp：列表行里 4dp 更接近系统设置的观感，也让整行不至于被一条
 * 粗条压得头重脚轻。
 */
private val RowProgressHeight = 4.dp

/** 汇总卡里进度条的高度，跟优化页保持一致 */
private val SummaryProgressHeight = 8.dp

/**
 * 进度页：上半「上传」、下半「下载」，两块结构完全一样（与 OS1/OS3 的 ProgressScreen 对齐）。
 *
 * <p>为什么要分块：上传是"把本机照片推到 WebDAV"，下载是"把云端原图拉回平板"，
 * 两条链路各走各的队列、各占各的带宽。以前把下载挤成上传卡旁边的一栏，用户既看不出
 * 谁在动，也没地方挂其中一边的整体速度。现在两块各占约一半、各自滚动，
 * 数据不同但渲染走同一个 [ProgressBlock]，字号、进度条、间距天然一致。
 *
 * <p>OS4 起引擎是 mgs-native：{@code /status v2} 能给出逐项条目时，两块的数据都来自原生
 * 队列（文件名 + 每张图自己的进度条 + 实时速度 + 上传/下载各自的总进度条）；
 * 没有原生队列（旧引擎/引擎没起）时回退到广播帧的 [ProgressModel] 视图。
 *
 * <p>**不给任何行加变暗、模糊、退场之类的效果** —— 用户明确说不要了，普通进度条即可。
 */
@Composable
fun ProgressContent(
    progress: ProgressModel,
    innerPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    onRequestMediaPermission: () -> Unit,
    /** 远端容量（RFC 4331）；null = 还没问到/服务器不答 */
    quota: WebDavQuota.Quota? = null,
    /** 是否填了服务器地址。没填时不显示"远端容量：未知"，那只是噪音 */
    quotaConfigured: Boolean = false,
    /**
     * 催一下远端容量。由页面自己按 1Hz 走时钟时调用，**节流在模型里**
     * （见 [SettingsModel.refreshQuotaIfStale]）：这里不判断 60 秒，免得把缓存规则写进渲染层。
     */
    onRefreshQuota: () -> Unit = {},
    /**
     * 原生引擎状态（/status v2）：非 null 且引擎报了队列时，两块都用原生数据画；
     * 不传就是纯广播视图，旧调用点与预览不受影响。
     */
    native: NativeStatusUiState? = null,
    /** 控制面最近一次操作的状态；只有 [native] 里有下载队列时会被画出来 */
    controlState: NativeControlModel.UiState = NativeControlModel.UiState(),
    onControl: (NativeControlAction, String?) -> Unit = { _, _ -> }
) {
    val state = progress.ui
    // 1Hz 走时钟：数据新鲜度只能在时间轴上判，而帧本身只带发送时刻；速度窗口也靠它滑动
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            now = System.currentTimeMillis()
            // 跟着进度页的时钟走：页面不在前台时不会有这一次调用，也就不会白问 PROPFIND
            onRefreshQuota()
        }
    }
    val stale = state.received && now - state.timestamp > STALE_MS

    val uploadSpeed = DownloadSpeed.bytesPerSecond(progress.uploadSpeedSamples, now)
    val downloadSpeed = DownloadSpeed.bytesPerSecond(progress.speedSamples, now)
    val uploadSection = ProgressSections.upload(state, uploadSpeed)
    val downloadSection = ProgressSections.download(state, downloadSpeed)
    val uploadRows = state.uploads
    val downloadRows = state.downloads

    // /status v2 是 OS4 的第一数据源；旧引擎（api<2）或引擎没起时回退到广播帧视图
    val nativeView = remember(native?.status) { NativeDownloads.of(native?.status) }
    val nativeActive = native != null && nativeView.available
    val uploadLane = if (nativeActive) nativeView.upload else null
    val downloadLane = if (nativeActive) nativeView.download else null

    // 折叠状态按块各存一份：展开上传不该把下载也展开。转屏后要留在原样
    var uploadExpanded by rememberSaveable { mutableStateOf(false) }
    var downloadExpanded by rememberSaveable { mutableStateOf(false) }

    // 两侧都有任务时各占可用高度的一半；没有任务的一侧收起，让另一侧借用
    // 它的高度（见 ProgressSections.blockWeights）。
    val uploadTaskCount = uploadLane?.activeRows?.size ?: uploadRows.size
    val downloadTaskCount = downloadLane?.activeRows?.size ?: downloadRows.size
    val (uploadWeight, downloadWeight) =
        ProgressSections.blockWeights(uploadTaskCount, downloadTaskCount)
    val direction = LocalLayoutDirection.current
    val currentSend by rememberUpdatedState(onControl)
    val itemActions = remember { UploadItemActions { action, key -> currentSend(action, key) } }
    BackHandler(enabled = itemActions.selected != null) { itemActions.selected = null }
    LaunchedEffect(uploadLane?.rows, controlState.busy) {
        val selected = itemActions.selected ?: return@LaunchedEffect
        if (controlState.busy != null || uploadLane?.rows?.none {
                it.pathHash == selected && NativeDownloads.canManageUpload(uploadLane.lane, it)
            } != false) itemActions.selected = null
    }
    Column(
        modifier = Modifier.fillMaxSize().dismissUploadActionsOutside(itemActions)
            .padding(
                start = innerPadding.calculateStartPadding(direction),
                end = innerPadding.calculateEndPadding(direction),
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding()
            )
            // 两条列表共用一条嵌套滚动连接：顶栏收缩只该有一套状态
            .nestedScroll(scrollBehavior.nestedScrollConnection)
    ) {
        // 页面级提示都跟"哪个方向"无关：通道没连上、数据过期、WebDAV 挂了。
        // 放进某一块的卡里会让人以为只有那个方向有问题
        if (!progress.mediaPermission) {
            PermissionBanner(onRequestMediaPermission)
        }
        if (native != null && !nativeActive) {
            // 引擎在，但没有可画的队列：说明清原因（没连上/旧版/没开），别让页面空着
            NoticeLine(
                stringResource(
                    when (NativeDownloads.hint(native.status)) {
                        NativeDownloads.Hint.OFFLINE -> R.string.native_dl_offline
                        NativeDownloads.Hint.OLD_ENGINE -> R.string.native_dl_old_engine
                        else -> R.string.native_dl_absent
                    }
                )
            )
        } else if (!nativeActive) {
            // 纯广播视图才报"没数据/过期"：有原生队列时这两句是噪音
            if (!progress.everReceived) {
                NoticeLine(stringResource(R.string.progress_no_data))
            } else if (stale) {
                NoticeLine(stringResource(R.string.progress_stale))
            }
            if (state.unhealthy) {
                NoticeLine(stringResource(R.string.progress_unhealthy), error = true)
            }
        }
        // 远端容量：与上传/下载方向无关（服务器就一个盘），所以放在页面级提示里，
        // 不塞进任何一块的汇总卡 —— 那样看起来像是"这一块的速度/剩余"的一部分
        if (quotaConfigured) {
            NoticeLine(quotaText(quota))
        }

        ProgressBlock(
            title = stringResource(R.string.progress_upload_section),
            section = uploadSection,
            rows = uploadRows,
            speeds = progress.taskSpeeds,
            nowMs = now,
            emptyText = stringResource(R.string.progress_upload_idle),
            permissionGranted = progress.mediaPermission,
            expanded = uploadExpanded,
            onToggleExpanded = { uploadExpanded = !uploadExpanded },
            footerNote = if (state.queuedHidden > 0) {
                stringResource(R.string.progress_queued_more, state.queuedHidden)
            } else {
                null
            },
            modifier = if (uploadWeight > 0f) Modifier.weight(uploadWeight) else Modifier,
            nativeLane = uploadLane,
            onUploadItem = if (controlState.busy == null) itemActions else null,
            nativeActions = if (uploadLane != null && !uploadLane.busy && uploadLane.failed > 0) {
                { UploadFailureActions(controlState, onControl) }
            } else null,
            nativeSubtitle = stringResource(R.string.progress_upload_subtitle)
        )
        ProgressBlock(
            title = stringResource(R.string.progress_download_section),
            section = downloadSection,
            rows = downloadRows,
            speeds = progress.taskSpeeds,
            nowMs = now,
            emptyText = stringResource(R.string.progress_download_idle),
            permissionGranted = progress.mediaPermission,
            expanded = downloadExpanded,
            onToggleExpanded = { downloadExpanded = !downloadExpanded },
            footerNote = null,
            modifier = if (downloadWeight > 0f) Modifier.weight(downloadWeight) else Modifier,
            nativeLane = downloadLane,
            nativeSubtitle = stringResource(R.string.progress_download_subtitle),
            // 原生下载队列的控制按钮挂在下载汇总卡里：暂停/恢复/重试失败项/立即下载
            nativeActions = if (downloadLane != null && nativeView.enabled) {
                {
                    NativeLaneActions(
                        view = nativeView,
                        controlState = controlState,
                        onControl = onControl
                    )
                }
            } else {
                null
            }
        )
    }
}

/**
 * 一个区块：标题 + 汇总卡 + 逐项列表，上传与下载共用这一个 composable。
 *
 * <p>[section] 决定广播视图的汇总数字，[rows] 决定广播视图的列表，
 * 两者来自同一个方向 —— 这里不认识"上传"或"下载"，
 * 只认识"一份汇总 + 一列任务"，所以两块的眼睛看过去必须长得一样。
 *
 * <p>[nativeLane] 非 null 时改用原生队列：汇总卡换成 [NativeLaneSummaryCard]
 * （总进度条 + 已完成/总数 + 实时速度，下载车道再带控制按钮），逐项列表换成
 * [NativeTransferRow]（文件名 + 状态徽标 + 每张图自己的进度条）。
 *
 * <p>列表里的行数超过阈值就折叠：默认只留进行中的前几项与最近完成的几项，
 * 折叠按钮放在滚动区**外面**，滚到列表底部也还能点。
 */
@Composable
private fun ProgressBlock(
    title: String,
    section: SectionProgress,
    rows: List<ProgressTask>,
    speeds: TaskSpeeds,
    nowMs: Long,
    emptyText: String,
    permissionGranted: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    footerNote: String?,
    modifier: Modifier = Modifier,
    nativeLane: NativeDownloads.LaneView? = null,
    onUploadItem: UploadItemActions? = null,
    /** 原生车道卡的小字说明（由页面传资源文案） */
    nativeSubtitle: String? = null,
    /** 汇总卡里的额外控件（下载车道的暂停/恢复/重试/立即下载） */
    nativeActions: (@Composable () -> Unit)? = null
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (nativeLane != null) {
            NativeBlock(
                lane = nativeLane,
                emptyText = emptyText,
                actions = nativeActions,
                onUploadItem = onUploadItem,
                title = title,
                subtitle = nativeSubtitle
            )
            return@Column
        }
        SmallTitle(text = title)
        val fold = ProgressSections.fold(rows, expanded)
        // 一条数据都没有时整张汇总卡都不出现：半屏一张"已完成 0 / 0 项 · 0%"的卡片
        // 就是用户说的那种无意义空态，那时只有下面那句"暂无进行中的…"
        if (section.totalItems > 0 || section.totalBytes > 0L) {
            SectionSummaryCard(section)
        }
        if (rows.isEmpty()) {
            // 空态只说一句"暂无进行中的…"，不报"0 项/0 B"这种没信息的数字。
            EmptyLine(emptyText)
            return@Column
        }
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .overScrollVertical(),
            contentPadding = PaddingValues(top = SectionGap, bottom = BottomSpace),
            verticalArrangement = Arrangement.spacedBy(BlockGap)
        ) {
            // key 用帧里带的去重键（路径+大小+时间），不是列表下标：
            // 一项传完消失时，剩下的行不该被重新绑定到别人的数据上
            items(fold.visible, key = { it.key }) { task ->
                TaskRow(
                    task = task,
                    speedBytesPerSecond = speeds.rate(task.key, nowMs),
                    permissionGranted = permissionGranted,
                    modifier = Modifier.animateItem()
                )
            }
        }
        if (footerNote != null) {
            Text(
                text = footerNote,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = HintMargin)
            )
        }
        if (fold.canExpand || fold.canCollapse) {
            // Miuix 0.9.4 没有「可展开卡片」这种容器；带箭头的 Preference 行就是这套设计里
            // "点了会展开"的标准写法，与上面的卡片同宽、同圆角，收起时也不用换一种控件
            Card(
                modifier = Modifier
                    .padding(horizontal = ScreenMargin)
                    .padding(top = SectionGap)
            ) {
                ArrowPreference(
                    title = if (fold.canExpand) {
                        stringResource(R.string.progress_expand_all, fold.hidden)
                    } else {
                        stringResource(R.string.progress_collapse)
                    },
                    onClick = onToggleExpanded
                )
            }
        }
    }
}

/** 钉顶检查的输入：是否已在顶部、是否应钉顶、用户/程序是否正在滚动。 */
private data class TopPinSignal(val atTop: Boolean, val pinned: Boolean, val scrolling: Boolean)

/**
 * 原生队列版的一块：带标题的着色汇总卡（总进度条 + 已完成/总数 + 实时速度 + 下载控制）
 * + 逐项列表。
 *
 * <p>首屏只铺真实进行中的行和 [NativeDownloads.TRANSFER_WAITING_PEEK] 个等待/失败行；
 * 列表底部有"下滑加载更多"哨兵，滚到底才每次追加 [NativeDownloads.TRANSFER_PAGE_SIZE] 行。
 * 已完成/跳过/后处理/已隔离的行始终不出现，汇总卡仍用完整计数算总进度。
 */
@Composable
private fun ColumnScope.NativeBlock(
    lane: NativeDownloads.LaneView,
    emptyText: String,
    title: String? = null,
    subtitle: String? = null,
    actions: (@Composable () -> Unit)? = null,
    onUploadItem: UploadItemActions? = null
) {
    val rows = lane.activeRows
    var extraPages by rememberSaveable(lane.lane.name) { mutableIntStateOf(0) }
    var userScrolled by rememberSaveable(lane.lane.name) { mutableStateOf(false) }
    // 用户停在顶部时始终钉在第 0 项：活跃行/等待行重排插入到前面时，
    // LazyColumn 默认会锚定旧首项（index 变成 >0）导致顶部离开视口。
    var pinnedToTop by rememberSaveable(lane.lane.name) { mutableStateOf(true) }
    val listState = rememberLazyListState()
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    val initial = NativeDownloads.initialVisibleCount(rows)
    val visibleCount = NativeDownloads.visibleCount(rows.size, initial, extraPages)
    // 初始帧哨兵可能已经落在可视区（尾部只剩很少内容时）。必须等用户真的
    // 拖动过列表才允许懒加载，否则首屏会被自动追加一整页，又回到"几十条
    // 等待项挤在页面里"的老问题。数据重排本身不能算成用户滚动。
    LaunchedEffect(listState, dragging) {
        if (!dragging) return@LaunchedEffect
        onUploadItem?.selected = null
        snapshotFlow {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
        }.collect { moved ->
            if (moved) {
                pinnedToTop = false
                userScrolled = true
            }
        }
    }
    // 滑回顶部后重新进入"钉顶"状态。
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }.collect { atTop -> if (atTop) pinnedToTop = true }
    }
    // 数据刷新/重排后的布局调整（非滚动进行中）把钉顶列表拉回真正的顶部；
    // 用户正在拖动或已向下滚动时不抢滚动位置。
    LaunchedEffect(listState) {
        snapshotFlow {
            val top = listState.firstVisibleItemIndex == 0 &&
                listState.firstVisibleItemScrollOffset == 0
            TopPinSignal(atTop = top, pinned = pinnedToTop, scrolling = listState.isScrollInProgress)
        }.collect { signal ->
            if (signal.pinned && !signal.scrolling && !signal.atTop) {
                listState.scrollToItem(0)
            }
        }
    }
    NativeLaneSummaryCard(
        lane = lane,
        speedBps = lane.speedBps,
        actions = actions,
        title = title,
        subtitle = subtitle
    )
    if (rows.isEmpty()) {
        EmptyLine(emptyText)
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .overScrollVertical(),
        contentPadding = PaddingValues(top = SectionGap, bottom = BottomSpace),
        verticalArrangement = Arrangement.spacedBy(BlockGap)
    ) {
        items(
            rows.take(visibleCount),
            // 稳定 key：进度/状态刷新不重建行，避免列表锚点漂移与动画遮挡。
            key = { it.pathHash }
        ) { row ->
            if (onUploadItem != null && NativeDownloads.canManageUpload(lane.lane, row)) {
                UploadFailureRow(row, onUploadItem, Modifier.animateItem())
            } else {
                NativeTransferRow(row = row, modifier = Modifier.animateItem())
            }
        }
        if (visibleCount < rows.size) {
            item(key = "load_more") {
                // 哨兵进入可视区才追加一页；追加后哨兵被新行推离屏幕，滚动到底再继续。
                LaunchedEffect(visibleCount, rows.size, userScrolled) {
                    if (userScrolled) extraPages += 1
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { extraPages += 1 }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(
                            R.string.native_dl_load_more,
                            rows.size - visibleCount
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }
    }
}

/**
 * 区块的汇总卡（广播帧视图）：已完成/总数、百分比、进度条、总速度、剩余项与剩余时间。
 *
 * <p>四行信息固定在同一个顺序上（条数 → 条 → 速度 → 剩多少），上下两块因此可以
 * 直接对比着看；数字不成立时整行让位，不留一个空标签。
 */
@Composable
private fun SectionSummaryCard(section: SectionProgress) {
    Card(
        modifier = Modifier.padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        R.string.progress_items,
                        section.doneItems,
                        section.totalItems
                    ),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(R.string.progress_percent, section.percent),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            LinearProgressIndicator(
                progress = progressMotion(section.fraction),
                modifier = Modifier.fillMaxWidth(),
                height = SummaryProgressHeight
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = speedText(section),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = remainingText(section),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

/** 左侧那一段：有活时报总速度，干完了就报"全部完成"，别挂一个 0 B/s */
@Composable
private fun speedText(section: SectionProgress): String {
    return if (!section.busy && section.totalItems > 0) {
        stringResource(R.string.progress_all_done)
    } else {
        stringResource(
            R.string.progress_speed,
            ProgressSections.formatRate(section.speedBytesPerSecond)
        )
    }
}

/** 右侧那一段：剩余项数，能估出时间就把时间接在后面 */
@Composable
private fun remainingText(section: SectionProgress): String {
    if (section.remainingItems <= 0 && section.totalItems > 0) {
        return ""
    }
    val items = stringResource(R.string.progress_remaining_items, section.remainingItems)
    val seconds = section.remainingSeconds ?: return items
    return items + " · " + etaText(seconds)
}

@Composable
private fun etaText(seconds: Long): String {
    return when {
        seconds < 60L -> stringResource(R.string.progress_eta_seconds, seconds)
        seconds < 3600L -> stringResource(
            R.string.progress_eta_minutes,
            seconds / 60L,
            seconds % 60L
        )
        else -> stringResource(
            R.string.progress_eta_hours,
            seconds / 3600L,
            (seconds % 3600L) / 60L
        )
    }
}

/**
 * 一项任务占一行：缩略图 + 文件名 + 进度条，右侧是百分比与这一项自己的速度。
 *
 * <p>速度是逐项算的（见 [ProgressSections.trackTaskSpeeds]）：只显示聚合速度时，
 * 3 路并行看到 6 MB/s 却不知道是哪一项在拖后腿。
 */
@Composable
private fun TaskRow(
    task: ProgressTask,
    speedBytesPerSecond: Long,
    permissionGranted: Boolean,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlockGap)
        ) {
            RowThumbnail(task.path, task.video, permissionGranted)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = task.name,
                    style = MiuixTheme.textStyles.body1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (task.uploading || task.completed) {
                    LinearProgressIndicator(
                        progress = progressMotion(task.fraction),
                        height = RowProgressHeight,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        text = stringResource(R.string.progress_task_queued),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = trailingText(task),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
                val speed = taskSpeedText(task, speedBytesPerSecond)
                if (speed != null) {
                    Text(
                        text = speed,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }
    }
}

/** 右侧第一段：刚完成给"已完成"，在传给百分比，排队时给体积 */
@Composable
private fun trailingText(task: ProgressTask): String {
    if (task.completed) {
        return stringResource(R.string.progress_task_done)
    }
    val percent = task.percent
    if (percent == null) {
        return formatBytes(task.size)
    }
    return stringResource(R.string.progress_percent, percent)
}

/** 右侧第二段：只有真在传、且速度已经能算出来时才显示 */
@Composable
private fun taskSpeedText(task: ProgressTask, speedBytesPerSecond: Long): String? {
    if (!task.uploading || speedBytesPerSecond <= 0L) {
        return null
    }
    return ProgressSections.formatRate(speedBytesPerSecond)
}

/**
 * 行内缩略图：48dp 圆角小图 + 视频播放角标。
 *
 * <p>照片取本地小尺寸解码，视频取首帧；没有权限、本地文件还没落盘或解码失败时
 * 退回图片/视频占位图标。进度动画不依赖图片，所以读不到图不该让整行塌掉。
 */
@Composable
internal fun RowThumbnail(path: String?, video: Boolean, permissionGranted: Boolean) {
    val thumbnail = rememberThumbnail(path, video, permissionGranted)
    Box(
        modifier = Modifier
            .size(RowThumbSize)
            .clip(RoundedCornerShape(RowThumbCorner))
            .background(MiuixTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.Center
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            ThumbnailPlaceholder(video)
        }
        if (video) {
            VideoPlayBadge(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(2.dp)
            )
        }
    }
}

/** 没有本地文件时的占位：照片画山景，视频画播放三角，一眼能分出类型 */
@Composable
private fun ThumbnailPlaceholder(video: Boolean) {
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Canvas(modifier = Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        if (video) {
            val triangle = Path().apply {
                moveTo(w * 0.34f, h * 0.24f)
                lineTo(w * 0.76f, h * 0.5f)
                lineTo(w * 0.34f, h * 0.76f)
                close()
            }
            drawPath(triangle, color.copy(alpha = 0.7f))
        } else {
            drawCircle(
                color = color.copy(alpha = 0.7f),
                radius = w * 0.11f,
                center = androidx.compose.ui.geometry.Offset(w * 0.3f, h * 0.3f)
            )
            val mountain = Path().apply {
                moveTo(w * 0.1f, h * 0.78f)
                lineTo(w * 0.38f, h * 0.44f)
                lineTo(w * 0.56f, h * 0.64f)
                lineTo(w * 0.7f, h * 0.5f)
                lineTo(w * 0.9f, h * 0.78f)
                close()
            }
            drawPath(mountain, color.copy(alpha = 0.5f))
        }
    }
}

/** 视频角标：半透明黑底 + 白色播放三角，尺寸小到不遮住首帧主体 */
@Composable
private fun VideoPlayBadge(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(14.dp)) {
        drawCircle(color = Color.Black.copy(alpha = 0.55f))
        val triangle = Path().apply {
            moveTo(size.width * 0.38f, size.height * 0.3f)
            lineTo(size.width * 0.72f, size.height * 0.5f)
            lineTo(size.width * 0.38f, size.height * 0.7f)
            close()
        }
        drawPath(triangle, Color.White)
    }
}

/**
 * 缩略图。没有权限、路径为空或解码失败时返回 null，行里退回占位图标 ——
 * 进度条不依赖图片，所以读不到图不该让整页变成空白。
 */
@Composable
private fun rememberThumbnail(
    path: String?,
    video: Boolean,
    enabled: Boolean,
    targetPx: Int = ThumbnailLoader.ROW_PX
): ImageBitmap? {
    var bitmap by remember(path, targetPx) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(path, enabled, targetPx) {
        bitmap = if (enabled && path != null) {
            ThumbnailLoader.load(path, video, targetPx)
        } else {
            null
        }
    }
    return bitmap
}

@Composable
private fun PermissionBanner(onRequest: () -> Unit) {
    Card(
        modifier = Modifier
            .padding(horizontal = ScreenMargin, vertical = 4.dp),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(BlockGap)) {
            Text(
                text = stringResource(R.string.progress_permission_denied),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error
            )
            Button(onClick = onRequest, minWidth = 96.dp) {
                Text(text = stringResource(R.string.action_grant_permission))
            }
        }
    }
}

/** 页面级提示：与方向无关的通道/服务状态，一行字，不占卡片的垂直空间 */
@Composable
private fun NoticeLine(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = if (error) {
            MiuixTheme.colorScheme.error
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        },
        modifier = Modifier.padding(horizontal = HintMargin, vertical = 2.dp)
    )
}

/** 空态/提示那行字：紧贴标题，不占垂直空间，也不报"0 项/0 B"这种没信息的数字 */
@Composable
private fun EmptyLine(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = HintMargin, end = ScreenMargin, top = SectionGap)
    )
}

/**
 * 远端容量的那一行字。
 *
 * <p>三种状态各自说清楚，不拿 0 冒充"不知道"：两个值都问到了报「远端可用 X / 总量 Y」、
 * 只有可用报「远端可用 X」、只有已用报「远端已用 X」、一个都没有报「远端容量：未知」。
 * **绝不编一个数字**。
 */
@Composable
private fun quotaText(quota: WebDavQuota.Quota?): String {
    if (quota == null) {
        return stringResource(R.string.progress_remote_quota_unknown)
    }
    val available = quota.availableBytes
    val total = quota.totalBytes()
    return when {
        available >= 0L && total > 0L -> stringResource(
            R.string.progress_remote_quota,
            formatBytes(available),
            formatBytes(total)
        )
        available >= 0L -> stringResource(
            R.string.progress_remote_quota_available,
            formatBytes(available)
        )
        quota.hasUsed() -> stringResource(
            R.string.progress_remote_quota_used,
            formatBytes(quota.usedBytes)
        )
        else -> stringResource(R.string.progress_remote_quota_unknown)
    }
}

/**
 * 人类可读的字节数。进度页上"12345678 字节"没有意义，用户只关心 11.8 MB 还是 1.2 GB。
 * 用 1024 进制并保留一位小数；小于 1KB 时直接给整数，避免出现 "0.0 KB"。
 */
internal fun formatBytes(bytes: Long): String {
    if (bytes < 0L) {
        return "0 B"
    }
    if (bytes < 1024L) {
        return "$bytes B"
    }
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format("%.1f %s", value, units[unit])
}

