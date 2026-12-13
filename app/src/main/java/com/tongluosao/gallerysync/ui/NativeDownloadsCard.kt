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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeStatusFormat
import com.tongluosao.gallerysync.core.NativeStatusUiState
import top.yukonga.miuix.kmp.basic.Badge
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 汇总卡里总进度条的高度（与进度页 OS1/OS3 的汇总卡一致） */
private val LaneProgressHeight = 8.dp

/** 单张图那一行的进度条高度：行内 4dp，别把整行压得头重脚轻 */
private val LaneRowProgressHeight = 4.dp

/**
 * 进度页的单条车道卡：总进度条 + 已完成/总数 + 实时速度。
 *
 * <p>上传与下载共用这一个 composable：两块的眼睛看过去必须长得一样，
 * 差异只在 [actions]（下载车道挂暂停/恢复/重试/立即下载）与速度来源。
 */
@Composable
internal fun NativeLaneSummaryCard(
    lane: NativeDownloads.LaneView,
    speedBps: Long,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null
) {
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(
                        R.string.progress_items,
                        lane.done.coerceAtLeast(0),
                        lane.totalItems
                    ),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(R.string.progress_percent, lane.percent),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            LinearProgressIndicator(
                progress = lane.fraction,
                modifier = Modifier.fillMaxWidth(),
                height = LaneProgressHeight
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = laneSpeedText(lane, speedBps),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f)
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
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (actions != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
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
    lane: NativeDownloads.Lane,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(HintGap)
            ) {
                Text(
                    text = row.displayName,
                    style = MiuixTheme.textStyles.body1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                NativeStateBadge(row.state)
            }
            val fraction = row.fraction
            when {
                fraction != null -> LinearProgressIndicator(
                    progress = fraction,
                    modifier = Modifier.fillMaxWidth(),
                    height = LaneRowProgressHeight
                )

                row.state == "pending" || row.state == "planned" || row.state == "retry" -> Text(
                    text = stringResource(R.string.progress_task_queued),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(
                        R.string.native_dl_item_meta,
                        NativeStatusFormat.bytes(row.bytes),
                        NativeStatusFormat.bytes(row.size)
                    ),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f)
                )
                row.percent?.let {
                    Text(
                        text = stringResource(R.string.progress_percent, it),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
            NativeDownloads.reasonOf(row)?.let { reason ->
                Text(
                    text = stringResource(R.string.native_dl_reason, reason),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error
                )
            }
        }
    }
}

/** 状态徽标：Miuix Badge 自带胶囊底与 footnote2 字号，不用手搓一层背景 */
@Composable
private fun NativeStateBadge(state: String?) {
    Badge(
        containerColor = when (state) {
            "failed", "quarantined", "conflict" -> MiuixTheme.colorScheme.errorContainer
            "done", "skip" -> MiuixTheme.colorScheme.secondaryContainer
            "active", "uploading" -> MiuixTheme.colorScheme.primaryContainer
            else -> MiuixTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = when (state) {
            "failed", "quarantined", "conflict" -> MiuixTheme.colorScheme.onErrorContainer
            "active", "uploading" -> MiuixTheme.colorScheme.onPrimaryContainer
            else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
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
            val rows = view.download.rows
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
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                text = stringResource(R.string.native_dl_reason, reason),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.error
            )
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
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SectionGap)) {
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
    }
    TextButton(
        text = stringResource(R.string.native_dl_btn_now),
        onClick = { onControl(NativeControlAction.DOWNLOAD_NOW, null) },
        enabled = view.canDownloadNow && !busy,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun RowScope.ControlButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(text = text, onClick = onClick, enabled = enabled, minWidth = 0.dp,
        modifier = Modifier.weight(1f), insideMargin = PaddingValues(horizontal = 8.dp, vertical = 8.dp))
}

/** 状态 → 文案资源。未知状态原样显示，不隐藏（那是引擎新加的状态，藏起来更难排查） */
private fun stateLabel(state: String?): Int = when (state) {
    "pending" -> R.string.native_dl_state_pending
    "active", "uploading" -> R.string.native_dl_state_active
    "planned" -> R.string.native_dl_state_planned
    "done" -> R.string.native_dl_state_done
    "skip" -> R.string.native_dl_state_skip
    "conflict" -> R.string.native_dl_state_conflict
    "failed" -> R.string.native_dl_state_failed
    "quarantined" -> R.string.native_dl_state_quarantined
    "retry" -> R.string.native_dl_state_retry
    else -> R.string.native_dl_state_unknown
}

@Composable
private fun stateColor(state: String?): Color = when (state) {
    "failed", "quarantined", "conflict" -> MiuixTheme.colorScheme.error
    "done", "skip" -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    else -> Color.Unspecified
}

/** 列表最多铺这么多行：控制卡跟着整页滚动，铺满几十行会把按钮顶到屏幕外 */
private const val MAX_ROWS = 6
