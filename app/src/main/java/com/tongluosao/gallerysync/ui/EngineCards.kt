package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.NativeStatusUiState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 引擎开关卡（P2）：把 config.json 里 events/trash/download/scan/slim 五节做成可改的界面。
 *
 * <p>改完点"保存"才落盘（与恢复设置同一套约定）：写一次要过一次 su，
 * 逐项自动保存会让慢设备上两次 root 调用互相覆盖。
 */
@Composable
internal fun EngineConfigCard(model: EngineConfigModel) {
    val phase = model.phase
    if (phase !is EngineConfigModel.Phase.Ready) {
        Card(modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
            insideMargin = PaddingValues(16.dp)) {
            if (phase is EngineConfigModel.Phase.Unavailable) {
                EngineHintLine(stringResource(R.string.engine_cfg_unavailable, phase.reason), error = true)
            } else {
                EngineHintLine(stringResource(R.string.engine_cfg_loading))
            }
        }
        return
    }
    val draft = model.draft
    Column(verticalArrangement = Arrangement.spacedBy(SectionGap)) {
        SettingsGroup(R.string.progress_download_section) {
            SwitchPreference(
                checked = draft.autoDownload,
                onCheckedChange = model::onAutoDownloadChange,
                title = stringResource(R.string.engine_cfg_auto_download),
                summary = stringResource(R.string.engine_cfg_auto_download_summary)
            )
            SwitchPreference(
                checked = draft.downloadEnabled,
                onCheckedChange = model::onDownloadEnabledChange,
                title = stringResource(R.string.engine_cfg_download),
                summary = stringResource(R.string.engine_cfg_download_summary)
            )
            SwitchPreference(
                checked = draft.downloadDryRun,
                onCheckedChange = model::onDownloadDryRunChange,
                title = stringResource(R.string.engine_cfg_dry_run),
                summary = stringResource(R.string.engine_cfg_dry_run_summary)
            )
        }
        SettingsGroup(R.string.group_files) {
            SwitchPreference(
                checked = draft.trashWatch,
                onCheckedChange = model::onTrashWatchChange,
                title = stringResource(R.string.engine_cfg_trash),
                summary = stringResource(R.string.engine_cfg_trash_summary)
            )
            SwitchPreference(
                checked = draft.scanEnabled,
                onCheckedChange = model::onScanEnabledChange,
                title = stringResource(R.string.engine_cfg_scan),
                summary = stringResource(R.string.engine_cfg_scan_summary)
            )
            TextField(
                value = model.scanDirsText,
                onValueChange = model::onScanDirsChange,
                label = stringResource(R.string.engine_cfg_scan_dirs),
                singleLine = false,
                minLines = 3,
                modifier = Modifier.padding(horizontal = 16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)
            )
            Text(
                text = stringResource(R.string.engine_cfg_scan_dirs_hint),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)
            )
        }
        SettingsGroup(R.string.tab_slim) {
            SwitchPreference(
                checked = draft.slimEnabled,
                onCheckedChange = model::onSlimEnabledChange,
                title = stringResource(R.string.engine_cfg_slim),
                summary = stringResource(R.string.engine_cfg_slim_summary)
            )
            SwitchPreference(
                checked = draft.slimDryRun,
                onCheckedChange = model::onSlimDryRunChange,
                title = stringResource(R.string.engine_cfg_slim_dry_run),
                summary = stringResource(R.string.engine_cfg_slim_dry_run_summary)
            )
        }
        Card(modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = saveStateText(model.saveState),
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (model.saveState is EngineConfigModel.SaveState.Failed) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    text = stringResource(R.string.engine_cfg_save),
                    onClick = model::save,
                    enabled = model.canSave,
                    minWidth = 0.dp,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun saveStateText(state: EngineConfigModel.SaveState): String = when (state) {
    EngineConfigModel.SaveState.Idle -> stringResource(R.string.engine_cfg_idle)
    EngineConfigModel.SaveState.Saving -> stringResource(R.string.engine_cfg_saving)
    EngineConfigModel.SaveState.Saved -> stringResource(R.string.engine_cfg_saved)
    is EngineConfigModel.SaveState.Failed -> stringResource(R.string.engine_cfg_save_failed, state.reason)
}

/**
 * 能力矩阵卡：一行一项能力，右侧是状态（可用 / 演练 / 关闭 / 就绪 / 不可用 / 失败）。
 *
 * <p>数据只来自 /status；配置写进去了但引擎没起来，这里仍然显示"不可用" ——
 * 矩阵回答的是"现在能做什么"，不是"配置里写了什么"。
 */
@Composable
internal fun CapabilityCard(state: NativeStatusUiState) {
    val status = state.status
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
            Text(
                text = stringResource(R.string.capability_title),
                style = MiuixTheme.textStyles.body1
            )
            if (status == null) {
                EngineHintLine(stringResource(R.string.capability_absent))
                return@Column
            }
            for (row in CapabilityMatrix.rows(status)) {
                CapabilityRow(row)
            }
        }
    }
}

@Composable
private fun CapabilityRow(row: CapabilityMatrix.Row) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = stringResource(capabilityLabel(row.key)),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(0.42f)
        )
        Column(modifier = Modifier.weight(0.58f)) {
            Text(
                text = stringResource(capabilityStateLabel(row.state)),
                style = MiuixTheme.textStyles.body2,
                color = capabilityColor(row.state)
            )
            row.detail?.takeIf { it.isNotEmpty() }?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

private fun capabilityLabel(key: CapabilityMatrix.Key): Int = when (key) {
    CapabilityMatrix.Key.STATUS_API -> R.string.capability_status_api
    CapabilityMatrix.Key.CONTROL -> R.string.capability_control
    CapabilityMatrix.Key.UPLOAD -> R.string.capability_upload
    CapabilityMatrix.Key.DOWNLOAD -> R.string.capability_download
    CapabilityMatrix.Key.P1A -> R.string.capability_p1a
    CapabilityMatrix.Key.P1C -> R.string.capability_p1c
    CapabilityMatrix.Key.RESTORE -> R.string.capability_restore
    CapabilityMatrix.Key.PATCH -> R.string.capability_patch
    CapabilityMatrix.Key.WEBDAV -> R.string.capability_webdav
}

private fun capabilityStateLabel(state: CapabilityMatrix.State): Int = when (state) {
    CapabilityMatrix.State.ON -> R.string.capability_state_on
    CapabilityMatrix.State.DRY_RUN -> R.string.capability_state_dry_run
    CapabilityMatrix.State.OFF -> R.string.capability_state_off
    CapabilityMatrix.State.READY -> R.string.capability_state_ready
    CapabilityMatrix.State.UNAVAILABLE -> R.string.capability_state_unavailable
    CapabilityMatrix.State.FAILED -> R.string.capability_state_failed
}

@Composable
private fun capabilityColor(state: CapabilityMatrix.State): Color = when (state) {
    CapabilityMatrix.State.FAILED -> MiuixTheme.colorScheme.error
    CapabilityMatrix.State.OFF, CapabilityMatrix.State.UNAVAILABLE ->
        MiuixTheme.colorScheme.onSurfaceVariantSummary

    else -> Color.Unspecified
}

@Composable
private fun EngineHintLine(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = if (error) {
            MiuixTheme.colorScheme.error
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        }
    )
}
