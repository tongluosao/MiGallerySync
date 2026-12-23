package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeEngineStatus
import com.tongluosao.gallerysync.core.NativeStatusFormat
import com.tongluosao.gallerysync.core.NativeStatusPhase
import com.tongluosao.gallerysync.core.NativeStatusRepository
import com.tongluosao.gallerysync.core.NativeStatusUiState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 原生引擎（mgs-native）的状态卡，数据来自本机 STATUS-API（v1/v2，见 docs/STATUS-API.md）。
 *
 * <p>引擎不在时只显示一段说明与"重试"，不弹错、不挡住本页其它配置 —— 现在的上传/下载
 * 走的是相册自带的通道，引擎有没有起来与它们无关。轮询由 [MainScreen] 按页面启停，这张卡只负责把状态画出来，所以滚出屏幕再滚回来不会重开一轮。
 */
@Composable
internal fun NativeEngineCard(repository: NativeStatusRepository) {
    val state by repository.state.collectAsState()
    Card(
        modifier = Modifier.padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.native_engine_title),
                    style = MiuixTheme.textStyles.body1
                )
                TextButton(
                    text = stringResource(R.string.native_engine_retry),
                    onClick = repository::refresh,
                    minWidth = 0.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            when (state.phase) {
                NativeStatusPhase.DETECTING -> EngineHint(stringResource(R.string.native_engine_detecting))
                NativeStatusPhase.UNAVAILABLE -> {
                    EngineHint(stringResource(R.string.native_engine_absent))
                    state.lastError?.let { EngineHint(stringResource(R.string.native_engine_last_error, it)) }
                }
                NativeStatusPhase.ACTIVE -> EngineRows(state)
            }
        }
    }
}

/** 锁定端口后逐行展示：运行状态 / 安全锁 / 配置 / 本地索引 / 扫描 / 队列 / WebDAV / 云端 */
@Composable
private fun EngineRows(state: NativeStatusUiState) {
    val status = state.status ?: return
    EngineRow(stringResource(R.string.native_engine_label_status), runStateText(status, state.port))
    EngineRow(stringResource(R.string.native_engine_label_safe_lock), safeLockText(status.safeLock))
    EngineRow(stringResource(R.string.native_engine_label_config), configText(status))
    EngineRow(stringResource(R.string.native_engine_label_journal), journalText(status.journal))
    EngineRow(stringResource(R.string.native_engine_label_scan), scanText(status.scan))
    val idle = status.mode == "upload" && status.scan?.state == "done"
    EngineRow(stringResource(R.string.native_engine_label_queue),
        if (idle && status.queue == null) stringResource(R.string.native_round_idle) else queueText(status.queue))
    EngineRow(stringResource(R.string.native_engine_label_webdav),
        if (status.webdav == null) stringResource(R.string.native_no_probe) else webdavText(status.webdav))
    EngineRow(stringResource(R.string.native_engine_label_patch), patchText(status.patch))
    EngineRow(stringResource(R.string.native_engine_label_restore), restoreText(status.restore))
    // 引擎保证 last_error 里没有 URL 凭据，所以原样展示，不再裁剪或改写
    status.webdav?.lastError?.takeIf { it.isNotEmpty() }?.let {
        EngineRow(
            label = stringResource(R.string.native_engine_label_last_error),
            value = it,
            valueColor = MiuixTheme.colorScheme.error
        )
    }
}

/** 运行状态：模式 · pid · 端口。模式是引擎的取值域，未知值原样显示 */
@Composable
private fun runStateText(status: NativeEngineStatus, port: Int?): String {
    val parts = ArrayList<String>(3)
    parts += engineModeText(status.mode)
    status.pid?.let { parts += stringResource(R.string.native_engine_pid, it) }
    port?.let { parts += stringResource(R.string.native_engine_endpoint, it) }
    return parts.joinToString(" · ")
}

@Composable
internal fun engineModeText(mode: String?): String = when (mode) {
    "read_only" -> stringResource(R.string.native_engine_mode_read_only)
    "upload" -> stringResource(R.string.native_engine_mode_upload)
    "restore_test" -> stringResource(R.string.native_engine_mode_restore_test)
    "restore_dcim" -> stringResource(R.string.native_engine_mode_restore_dcim)
    null -> stringResource(R.string.native_engine_value_unknown)
    else -> mode
}

/** 安全锁：v1.1 起恒定出现，旧引擎缺字段时显示破折号（不是"未启用"） */
@Composable
private fun safeLockText(value: Boolean?): String =
    when (NativeStatusFormat.flag(value)) {
        NativeStatusFormat.Flag.ENABLED -> stringResource(R.string.native_engine_safe_lock_enabled)
        NativeStatusFormat.Flag.DISABLED -> stringResource(R.string.native_engine_safe_lock_disabled)
        else -> NativeStatusFormat.UNKNOWN
    }

/**
 * 配置：true=已加载、false=未加载、值读不出=读取失败、字段缺失=破折号。
 * "未加载"与"读取失败"看起来都是没有配置，但前者是引擎的正常结论、后者说明它没读到文件，
 * 排查时要区分，所以不合并。
 */
@Composable
private fun configText(status: NativeEngineStatus): String =
    when (NativeStatusFormat.flag(status.configPresent, status.configUnreadable)) {
        NativeStatusFormat.Flag.ENABLED -> stringResource(R.string.native_engine_config_loaded)
        NativeStatusFormat.Flag.DISABLED -> stringResource(R.string.native_engine_config_absent)
        NativeStatusFormat.Flag.FAILED -> stringResource(R.string.native_engine_config_failed)
        NativeStatusFormat.Flag.UNKNOWN -> NativeStatusFormat.UNKNOWN
    }

/** 本地索引：0/0 是引擎明说的"还没有 journal"，显示"暂无"；缺失/负数才显示破折号 */
@Composable
private fun journalText(journal: NativeEngineStatus.Journal?): String =
    when (val view = NativeStatusFormat.journal(journal?.records, journal?.bytes)) {
        NativeStatusFormat.JournalState.Unknown -> NativeStatusFormat.UNKNOWN
        NativeStatusFormat.JournalState.Empty -> stringResource(R.string.native_engine_journal_empty)
        is NativeStatusFormat.JournalState.Present -> stringResource(
            R.string.native_engine_journal_summary,
            NativeStatusFormat.count(view.records),
            NativeStatusFormat.bytes(view.bytes)
        )
    }

@Composable
private fun scanText(scan: NativeEngineStatus.Scan?): String {
    if (scan == null) return stringResource(R.string.native_engine_value_absent)
    return stringResource(
        R.string.native_engine_scan_summary,
        scanStateText(scan.state),
        NativeStatusFormat.count(scan.files),
        NativeStatusFormat.count(scan.queued),
        NativeStatusFormat.count(scan.dup),
        NativeStatusFormat.count(scan.errors)
    )
}

@Composable
private fun scanStateText(state: String?): String = when (state) {
    "idle" -> stringResource(R.string.native_engine_scan_idle)
    "running" -> stringResource(R.string.native_engine_scan_running)
    "done" -> stringResource(R.string.native_engine_scan_done)
    "cancelled" -> stringResource(R.string.native_engine_scan_cancelled)
    null -> stringResource(R.string.native_engine_value_unknown)
    else -> state
}

/** 队列：四档计数，后面跟已发/总字节（总量未知时只报计数） */
@Composable
private fun queueText(queue: NativeEngineStatus.Queue?): String {
    if (queue == null) return stringResource(R.string.native_engine_value_absent)
    val counts = stringResource(
        R.string.native_engine_queue_summary,
        NativeStatusFormat.count(queue.pending),
        NativeStatusFormat.count(queue.uploading),
        NativeStatusFormat.count(queue.done),
        NativeStatusFormat.count(queue.failed)
    )
    val total = queue.bytesTotal
    if (total == null || total < 0) return counts
    return counts + " · " + stringResource(
        R.string.native_engine_bytes_summary,
        NativeStatusFormat.bytes(queue.bytesSent),
        NativeStatusFormat.bytes(total)
    )
}

/** WebDAV：可达性 + 配额。配额 -1 由 [NativeStatusFormat.bytes] 显示成破折号 */
@Composable
private fun webdavText(webdav: NativeEngineStatus.WebDav?): String {
    if (webdav == null) return stringResource(R.string.native_engine_value_absent)
    val reachable = stringResource(
        if (webdav.reachable == true) {
            R.string.native_engine_webdav_reachable
        } else {
            R.string.native_engine_webdav_unreachable
        }
    )
    val quota = stringResource(
        R.string.native_engine_quota_summary,
        NativeStatusFormat.bytes(webdav.quotaUsed),
        NativeStatusFormat.bytes(webdav.quotaAvailable)
    )
    return reachable + " · " + quota
}

/**
 * 恢复：演练标记 + 本轮四档计数。
 *
 * <p>dry_run 要显式写出来：只看 "完成 0" 分不清"没在恢复"和"在演练"，
 * 而这两件事对用户的意义完全不同。
 */
@Composable
private fun restoreText(restore: NativeEngineStatus.Restore?): String {
    if (restore == null) return stringResource(R.string.native_engine_value_absent)
    val counts = stringResource(
        R.string.restore_summary_counts,
        NativeStatusFormat.count(restore.count),
        NativeStatusFormat.count(restore.skipped),
        NativeStatusFormat.count(restore.conflicts),
        NativeStatusFormat.count(restore.failed)
    )
    return if (restore.dryRun == true) {
        stringResource(R.string.native_engine_restore_dry_run) + " · " + counts
    } else {
        counts
    }
}

@Composable
private fun patchText(patch: NativeEngineStatus.Patch?): String {
    if (patch == null) return stringResource(R.string.native_engine_value_absent)
    return stringResource(
        R.string.native_engine_patch_summary,
        NativeStatusFormat.count(patch.syncedCount),
        NativeStatusFormat.bytes(patch.cloudSpaceUsed),
        NativeStatusFormat.bytes(patch.cloudSpaceTotal)
    )
}

/** 一行"标签 · 值"。值右对齐并允许折行：last_error 可能很长 */
@Composable
private fun EngineRow(
    label: String,
    value: String,
    valueColor: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(0.38f)
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = valueColor,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.62f)
        )
    }
}

/** 说明文字：比正文小一档、用副标题色，不让它看起来像可操作的项 */
@Composable
private fun EngineHint(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    )
}
