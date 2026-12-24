package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeStatusFormat
import com.tongluosao.gallerysync.core.NativeStatusUiState
import top.yukonga.miuix.kmp.basic.Badge
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 汇总卡里总进度条的高度（与进度页 OS1/OS3 的汇总卡一致） */
private val LaneProgressHeight = 8.dp

/** 单张图那一行的进度条高度：行内 4dp，别把整行压得头重脚轻 */
private val LaneRowProgressHeight = 4.dp

/**
 * 进度页的单条车道卡：带车道标题的着色卡（随活跃状态切换主题容器色）+ 总进度条
 * + 已完成/总数 + 实时速度。
 *
 * <p>[title] 非空时卡头直接写"上传"/"下载"和小字说明，替代外层 SmallTitle，
 * 让两半屏各有独立的 Miuix 分区标题；[actions] 只挂下载车道（暂停/恢复/重试/立即下载）。
 */
@Composable
internal fun NativeLaneSummaryCard(
    lane: NativeDownloads.LaneView,
    speedBps: Long,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null,
    title: String? = null,
    subtitle: String? = null
) {
    val active = lane.busy
    val scheme = MiuixTheme.colorScheme
    val container = if (active) scheme.primaryContainer else scheme.surfaceContainerHigh
    val onContainer = if (active) scheme.onPrimaryContainer else scheme.onSurface
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        colors = CardDefaults.defaultColors(color = container, contentColor = onContainer)
    ) {
        val secondary = if (active) onContainer.copy(alpha = 0.85f) else scheme.onSurfaceVariantSummary
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                // 标题与小字说明同一行；说明允许自然换行，不再用单行省略号截断。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MiuixTheme.textStyles.body1,
                        color = LocalContentColor.current
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MiuixTheme.textStyles.footnote2,
                            color = secondary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = stringResource(R.string.progress_percent, lane.percent),
                        style = MiuixTheme.textStyles.body2,
                        color = LocalContentColor.current
                    )
                }
            }
            if (lane.hasTotals) {
                LinearProgressIndicator(
                    progress = progressMotion(lane.fraction),
                    modifier = Modifier.fillMaxWidth(),
                    height = LaneProgressHeight
                )
                // 两条说明各占一行、允许换行：数字/速度不再与计数互相挤占而被省略。
                Text(
                    text = stringResource(
                        R.string.progress_items_compact,
                        lane.done.coerceAtLeast(0),
                        lane.totalItems
                    ) + " · " + laneSpeedText(lane, speedBps),
                    style = MiuixTheme.textStyles.footnote2,
                    color = secondary,
                    modifier = Modifier.fillMaxWidth()
                )
                if (lane.totalItems > 0) {
                    Text(
                        text = stringResource(
                            R.string.native_dl_counts,
                            NativeStatusFormat.count(lane.running.toLong()),
                            NativeStatusFormat.count(lane.queued.toLong()),
                            NativeStatusFormat.count(lane.done.toLong()),
                            NativeStatusFormat.count(lane.failed.toLong())
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = secondary,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (lane.postProcessing > 0) {
                    // 后处理项已从活跃列表摘掉，但仍是这一轮没干完的活：单独报个数，
                    // 否则用户只会看到“全部完成”而硬盘还在写
                    Text(
                        text = stringResource(
                            R.string.native_dl_post_processing,
                            NativeStatusFormat.count(lane.postProcessing.toLong())
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = secondary
                    )
                }
            }
            if (actions != null) {
                HorizontalDivider()
                actions()
            }
        }
    }
}

/** 左侧那一段：有活报总速度，干完了报"全部完成"，不挂一个 0 B/s */
@Composable
private fun laneSpeedText(lane: NativeDownloads.LaneView, speedBps: Long): String {
    return if (!lane.busy && lane.totalItems > 0) {
        stringResource(R.string.progress_all_done)
    } else {
        stringResource(R.string.progress_speed, DownloadSpeed.format(speedBps.coerceAtLeast(0L)))
    }
}

/**
 * 一张图片一行：文件名 + 状态徽标 + 这一张自己的进度条 + 已传/总字节 + 失败原因。
 *
 * <p>文件名只显示 basename（[NativeDownloads.Row.displayName]：旧引擎回退 hash 前 8 位），
 * 进度条按这一项的 bytes/size 算 —— 只看总条时，3 路并行里谁在拖后腿是看不见的。
 */
@Composable
internal fun NativeTransferRow(
    row: NativeDownloads.Row,
    modifier: Modifier = Modifier
) {
    // 单条任务行保持中性卡片，不再逐行铺橙/蓝底色；车道颜色只用于上方汇总卡。
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        colors = CardDefaults.defaultColors()
    ) {
        val secondary = LocalContentColor.current.copy(alpha = 0.72f)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            RowThumbnail(
                path = row.thumbnailPath,
                video = row.video,
                permissionGranted = true
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = row.displayName,
                        style = MiuixTheme.textStyles.body2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    NativeStateBadge(row.state)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val fraction = row.fraction
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = progressMotion(fraction),
                            modifier = Modifier.weight(1f),
                            height = LaneRowProgressHeight
                        )
                    } else if (row.state == "pending" || row.state == "planned" ||
                        row.state == "retry"
                    ) {
                        Text(
                            text = stringResource(R.string.progress_task_queued),
                            style = MiuixTheme.textStyles.footnote2,
                            color = secondary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.native_dl_item_meta,
                            NativeStatusFormat.bytes(row.bytes),
                            NativeStatusFormat.bytes(row.size)
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = secondary,
                        maxLines = 1
                    )
                    row.percent?.let {
                        Text(
                            text = stringResource(R.string.progress_percent, it),
                            style = MiuixTheme.textStyles.footnote2,
                            color = secondary,
                            maxLines = 1
                        )
                    }
                }
                NativeDownloads.reasonOf(row)?.let { reason ->
                    Text(
                        text = stringResource(R.string.native_dl_reason, reasonText(reason)),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

/** 状态徽标：Miuix Badge 自带胶囊底与 footnote2 字号，不用手搓一层背景 */
@Composable
private fun NativeStateBadge(state: String?) {
    val warning = state == "failed" || state == "quarantined" || state == "conflict"
    // 状态徽标只用中性底（错误态保留红），不随车道/传输态给每行上色。
    Badge(
        containerColor = if (warning) {
            MiuixTheme.colorScheme.errorContainer
        } else {
            MiuixTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (warning) {
            MiuixTheme.colorScheme.onErrorContainer
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        }
    ) {
        Text(text = stringResource(stateLabel(state)))
    }
}

/**
 * 下载车道的控制按钮组：暂停/恢复 + 重试失败项 + 立即下载。
 *
 * <p>按钮是否可点由 [NativeDownloads.View] 决定，这里不再二次判断 ——
 * 判断逻辑是纯函数，单测覆盖得到，渲染层只负责画。
 */
@Composable
internal fun NativeLaneActions(
    view: NativeDownloads.View,
    controlState: NativeControlModel.UiState,
    onControl: (NativeControlAction, String?) -> Unit
) {
    if (!view.enabled) {
        Text(
            text = stringResource(R.string.native_dl_off),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
        return
    }
    if (view.dryRun) {
        Text(
            text = stringResource(R.string.native_dl_dry_run),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }
    ControlButtons(view, controlState, onControl)
    controlState.lastReason?.let {
        Text(
            text = stringResource(R.string.native_dl_control_failed, it),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.error
        )
    }
    if (controlState.lastReason == null && controlState.succeeded) {
        controlState.lastAction?.let { action ->
            Text(
                text = stringResource(
                    R.string.native_dl_control_ok,
                    controlActionLabel(action)
                ),
                style = MiuixTheme.textStyles.footnote1,
                color = LocalContentColor.current
            )
        }
    }
}

/** 控制命令在页面上的回显名；按钮之外的命令直接显示 wire 名，避免隐藏新动作 */
@Composable
private fun controlActionLabel(action: NativeControlAction): String {
    val res = when (action) {
        NativeControlAction.PAUSE -> R.string.native_dl_btn_pause
        NativeControlAction.RESUME -> R.string.native_dl_btn_resume
        NativeControlAction.RETRY -> R.string.native_dl_btn_retry
        NativeControlAction.DOWNLOAD_NOW -> R.string.native_dl_btn_now
        else -> null
    }
    return if (res != null) stringResource(res) else action.wire
}

/**
 * 原生引擎的传输控制卡：上传/下载两条车道的计数、逐项状态与控制按钮。
 *
 * <p>数据全部来自 /status v2；按钮是否可点由 [NativeDownloads.View] 决定，
 * 这里不再二次判断 —— 判断逻辑是纯函数，单测覆盖得到，渲染层只负责画。
 */
@Composable
internal fun NativeDownloadsCard(
    state: NativeStatusUiState,
    controlState: NativeControlModel.UiState,
    onControl: (NativeControlAction, String?) -> Unit
) {
    val view = NativeDownloads.of(state.status)
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
            if (!view.available) {
                val message = when (NativeDownloads.hint(state.status)) {
                    NativeDownloads.Hint.OFFLINE -> R.string.native_dl_offline
                    NativeDownloads.Hint.OLD_ENGINE -> R.string.native_dl_old_engine
                    else -> R.string.native_dl_absent
                }
                Text(
                    text = stringResource(message),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
                return@Column
            }
            if (!view.enabled) {
                Text(
                    text = stringResource(R.string.native_dl_off),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            if (view.enabled && view.dryRun) {
                Text(
                    text = stringResource(R.string.native_dl_dry_run),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            LaneSummary(NativeDownloads.Lane.UPLOAD, view.upload, view.upload.speedBps)
            LaneSummary(NativeDownloads.Lane.DOWNLOAD, view.download, view.speedBps)
            // 活跃列表只铺还在动的项：完成/跳过/后处理中的行在状态落定的那一刻就摘掉
            val rows = view.download.activeRows
            if (rows.isEmpty()) {
                Text(
                    text = stringResource(R.string.native_dl_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            } else {
                for (row in rows.take(MAX_ROWS)) {
                    TransferRow(row)
                }
                if (rows.size > MAX_ROWS) {
                    Text(
                        text = stringResource(R.string.native_dl_more, rows.size - MAX_ROWS),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
            if (view.enabled) ControlButtons(view, controlState, onControl)
            controlState.lastReason?.let {
                Text(
                    text = stringResource(R.string.native_dl_control_failed, it),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error
                )
            }
        }
    }
}

/** 一条车道的汇总行：计数 + （下载车道的）实时速度 */
@Composable
private fun LaneSummary(lane: NativeDownloads.Lane, view: NativeDownloads.LaneView, speedBps: Long?) {
    val title = stringResource(
        if (lane == NativeDownloads.Lane.UPLOAD) R.string.native_dl_lane_upload
        else R.string.native_dl_lane_download
    )
    val counts = stringResource(
        R.string.native_dl_counts,
        NativeStatusFormat.count(view.running.toLong()),
        NativeStatusFormat.count(view.queued.toLong()),
        NativeStatusFormat.count(view.done.toLong()),
        NativeStatusFormat.count(view.failed.toLong())
    )
    val speed = speedBps?.takeIf { it > 0 }?.let {
        " · " + stringResource(R.string.native_dl_speed, DownloadSpeed.format(it))
    }.orEmpty()
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(0.24f)
        )
        Text(
            text = counts + speed,
            style = MiuixTheme.textStyles.body2,
            modifier = Modifier.weight(0.76f)
        )
    }
}

/** 一条下载项（高级设置里的一行）：文件名 · 状态 · 字节 · 尝试次数，失败项再跟一行原因 */
@Composable
private fun TransferRow(row: NativeDownloads.Row) {
    val state = stringResource(stateLabel(row.state))
    val bytes = stringResource(
        R.string.native_dl_item_meta,
        NativeStatusFormat.bytes(row.bytes),
        NativeStatusFormat.bytes(row.size)
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        RowThumbnail(
            path = row.thumbnailPath,
            video = row.video,
            permissionGranted = true
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.displayName,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(0.44f)
                )
                Text(
                    text = state,
                    style = MiuixTheme.textStyles.footnote1,
                    color = stateColor(row.state),
                    modifier = Modifier.weight(0.22f)
                )
                Text(
                    text = bytes,
                    style = MiuixTheme.textStyles.footnote2,
                    modifier = Modifier.weight(0.34f)
                )
            }
            NativeDownloads.reasonOf(row)?.let { reason ->
                Text(
                    text = stringResource(R.string.native_dl_reason, reasonText(reason)),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error
                )
            }
        }
    }
}

/** 只提供当前可用的暂停或恢复动作，避免窄屏一行塞四个按钮。 */
@Composable
private fun ControlButtons(
    view: NativeDownloads.View,
    controlState: NativeControlModel.UiState,
    onControl: (NativeControlAction, String?) -> Unit
) {
    val busy = controlState.busy != null
    // 三个动作排一行，压缩汇总卡高度，把垂直空间还给任务项。
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (view.paused) {
            ControlButton(stringResource(R.string.native_dl_btn_resume), view.canResume && !busy) {
                onControl(NativeControlAction.RESUME, null)
            }
        } else {
            ControlButton(stringResource(R.string.native_dl_btn_pause), view.canPause && !busy) {
                onControl(NativeControlAction.PAUSE, null)
            }
        }
        ControlButton(stringResource(R.string.native_dl_btn_retry), view.canRetry && !busy) {
            onControl(NativeControlAction.RETRY, null)
        }
        ControlButton(stringResource(R.string.native_dl_btn_now), view.canDownloadNow && !busy) {
            onControl(NativeControlAction.DOWNLOAD_NOW, null)
        }
    }
}

@Composable
private fun RowScope.ControlButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(text = text, onClick = onClick, enabled = enabled, minWidth = 0.dp,
        modifier = Modifier.weight(1f), insideMargin = PaddingValues(horizontal = 6.dp, vertical = 8.dp))
}

/** 状态 → 文案资源。未知状态原样显示，不隐藏（那是引擎新加的状态，藏起来更难排查） */
private fun stateLabel(state: String?): Int = when (state) {
    "pending" -> R.string.native_dl_state_pending
    "active", "uploading" -> R.string.native_dl_state_active
    "planned" -> R.string.native_dl_state_planned
    "done" -> R.string.native_dl_state_done
    "skip", "skipped" -> R.string.native_dl_state_skip
    "post_processing" -> R.string.native_dl_state_post_processing
    "conflict" -> R.string.native_dl_state_conflict
    "failed" -> R.string.native_dl_state_failed
    "quarantined" -> R.string.native_dl_state_quarantined
    "retry" -> R.string.native_dl_state_retry
    else -> R.string.native_dl_state_unknown
}

@Composable
private fun stateColor(state: String?): Color = when (state) {
    "failed", "quarantined", "conflict" -> MiuixTheme.colorScheme.error
    "done", "skip", "skipped", "post_processing" -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    else -> Color.Unspecified
}

/**
 * 失败原因中文化：日志与 /status 仍保留引擎的短令牌，只有界面翻成中文。
 * 未知令牌原样显示，方便引擎新增原因时不用先改 UI 才能排查。
 */
@Composable
private fun reasonText(reason: String): String {
    val res = when (reason) {
        "probe_missing" -> R.string.native_dl_reason_probe_missing
        "not_found" -> R.string.native_dl_reason_not_found
        "transport" -> R.string.native_dl_reason_transport
        "stalled" -> R.string.native_dl_reason_stalled
        "server" -> R.string.native_dl_reason_server
        "auth" -> R.string.native_dl_reason_auth
        "bad_request" -> R.string.native_dl_reason_bad_request
        "low_space" -> R.string.native_dl_reason_low_space
        "io" -> R.string.native_dl_reason_io
        "empty_payload" -> R.string.native_dl_reason_empty_payload
        "invalid_payload" -> R.string.native_dl_reason_invalid_payload
        "length_mismatch" -> R.string.native_dl_reason_length_mismatch
        "content_mismatch" -> R.string.native_dl_reason_content_mismatch
        "destination_conflict" -> R.string.native_dl_reason_destination_conflict
        "registry_rejected" -> R.string.native_dl_reason_registry_rejected
        "unknown" -> R.string.native_dl_reason_unknown
        else -> null
    }
    return if (res != null) stringResource(res) else reason
}

/** 列表最多铺这么多行：控制卡跟着整页滚动，铺满几十行会把按钮顶到屏幕外 */
private const val MAX_ROWS = 6
