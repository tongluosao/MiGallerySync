package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeStatusFormat
import com.tongluosao.gallerysync.core.NativeStatusUiState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 卡片里最多列几条瘦身项：再多就不是"最近动作"而是列表 */
private const val MAX_SLIM_ROWS = 5

/**
 * P2.8 空间优化卡：已释放空间、最近一次运行计数、演练提示、立即瘦身与恢复原图。
 *
 * <p>三个入口对应引擎的三个动作：开关在「引擎开关」里写 config.json（slim.enabled/
 * dry_run），这里的按钮走 POST /control（slim_now / restore_original）。
 *
 * <p>恢复原图的路径由用户填（相册目录恢复整册，文件路径恢复单张）：/status 只给
 * path_hash，App 无法从状态里反推出路径，也不该猜。
 */
@Composable
internal fun NativeSlimCard(
    state: NativeStatusUiState,
    controlState: NativeControlModel.UiState,
    onControl: (NativeControlAction, String?) -> Unit,
    onRestore: (String) -> Unit
) {
    val view = NativeSlim.of(state.status)
    var restoreText by rememberSaveable { mutableStateOf("") }
    val target = NativeSlim.restoreTarget(restoreText)
    // 引擎只消费 <原图>.mgs-preview-src，不会自己编码：点"立即瘦身"前必须先跑一轮
    // NativePreviewStager，否则全部候选都会以 no_staged_preview 跳过，看起来像没生效。
    val context = LocalContext.current
    val stagingModel = remember { SlimStagingModel() }
    DisposableEffect(Unit) { onDispose { stagingModel.close() } }
    val staging = stagingModel.state
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
            if (!view.available) {
                val message = when (NativeSlim.hint(state.status)) {
                    NativeSlim.Hint.OFFLINE -> R.string.native_slim_offline
                    NativeSlim.Hint.OLD_ENGINE -> R.string.native_slim_old_engine
                    else -> R.string.native_slim_absent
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
                    text = stringResource(R.string.native_slim_off),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            if (view.enabled && view.dryRun) {
                Text(
                    text = stringResource(R.string.native_slim_dry_run),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            Text(
                text = stringResource(
                    R.string.native_slim_state,
                    stringResource(slimStateLabel(view.state))
                ),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            if (view.hasStats) {
                Text(
                    text = stringResource(
                        R.string.native_slim_stats,
                        NativeStatusFormat.bytes(view.reclaimed),
                        NativeStatusFormat.count(view.slimmed),
                        NativeStatusFormat.count(view.restored),
                        NativeStatusFormat.count(view.skipped),
                        NativeStatusFormat.count(view.failed)
                    ),
                    style = MiuixTheme.textStyles.body2
                )
                Text(
                    text = stringResource(
                        R.string.native_slim_run_counts,
                        NativeStatusFormat.count(view.scanned),
                        NativeStatusFormat.count(view.candidates),
                        NativeStatusFormat.bytes(view.bytesBefore)
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            view.error?.takeIf { it.isNotEmpty() }?.let {
                Text(
                    text = stringResource(R.string.native_slim_error, it),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error
                )
            }
            if (view.rows.isEmpty()) {
                Text(
                    text = stringResource(R.string.native_slim_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            } else {
                for (row in view.rows.take(MAX_SLIM_ROWS)) {
                    SlimRow(row)
                }
                if (view.rows.size > MAX_SLIM_ROWS) {
                    Text(
                        text = stringResource(R.string.native_slim_more, view.rows.size - MAX_SLIM_ROWS),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    text = stringResource(R.string.native_slim_btn_now),
                    onClick = {
                        stagingModel.start(context) {
                            onControl(NativeControlAction.SLIM_NOW, null)
                        }
                    },
                    enabled = view.canSlimNow &&
                        controlState.busy == null &&
                        staging !is SlimStagingModel.State.Running,
                    minWidth = 0.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            StagingLine(staging, Modifier)
            TextField(
                value = restoreText,
                onValueChange = { restoreText = it },
                label = stringResource(R.string.native_slim_restore_label),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done
                )
            )
            Text(
                text = stringResource(R.string.native_slim_restore_hint),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    text = stringResource(R.string.native_slim_btn_restore),
                    onClick = { target?.let(onRestore) },
                    enabled = view.canRestore && controlState.busy == null && target != null,
                    minWidth = 0.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                )
            }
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

/** 一行瘦身项：短 hash + 状态 + 原图→预览的体积 */
@Composable
private fun SlimRow(row: NativeSlim.Row) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = row.shortHash,
                style = MiuixTheme.textStyles.body2,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(slimItemStateLabel(row.state)),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
        }
        val saved = row.saved ?: 0L
        Text(
            text = stringResource(
                R.string.native_slim_item_meta,
                NativeStatusFormat.bytes(row.origSize),
                NativeStatusFormat.bytes(row.previewSize),
                NativeStatusFormat.bytes(saved)
            ),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }
}

/** 引擎或单项的状态短名 → 文案；未知值不吞掉，直接显示令牌 */
private fun slimStateLabel(state: String): Int = when (state) {
    "disabled" -> R.string.native_slim_state_disabled
    "idle" -> R.string.native_slim_state_idle
    "running" -> R.string.native_slim_state_running
    "done" -> R.string.native_slim_state_done
    "cancelled" -> R.string.native_slim_state_cancelled
    "failed" -> R.string.native_slim_state_failed
    else -> R.string.native_slim_state_unknown
}

private fun slimItemStateLabel(state: String?): Int = when (state) {
    "planned" -> R.string.native_slim_item_planned
    "slimmed" -> R.string.native_slim_item_slimmed
    "skipped" -> R.string.native_slim_item_skipped
    "failed" -> R.string.native_slim_item_failed
    "restored" -> R.string.native_slim_item_restored
    "preview_restored" -> R.string.native_slim_item_preview_restored
    else -> R.string.native_slim_state_unknown
}
