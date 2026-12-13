package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.GalleryCloudSettings
import com.tongluosao.gallerysync.core.NativeEngineStatus
import com.tongluosao.gallerysync.core.NativeStatusFormat
import com.tongluosao.gallerysync.core.NativeStatusUiState
import com.tongluosao.gallerysync.core.RestoreMode
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * P0 恢复设置卡。
 *
 * <p>为什么不放进 PAGES 而是要单独一张卡：这几项不属于任何一条既有分组
 * （服务器/同步/空间/维护），塞进去会改掉那四页"每项只出现一次"的既有约定；
 * 而它又确实需要 root、需要单独一次保存，做成卡片反而更好解释后果。
 *
 * <p>与其它设置项的差别还有一点：这里**不自动落盘**。用户改完点"保存"才走一次
 * su，见 [RestoreModel.save]。
 */
@Composable
internal fun RestoreCard(model: RestoreModel, engine: NativeStatusUiState) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin)) {
        Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
            Text(
                text = stringResource(R.string.restore_card_hint),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = CardInset, end = CardInset, top = CardInset)
            )
            when (val phase = model.phase) {
                RestoreModel.Phase.Loading -> Text(stringResource(R.string.restore_loading),
                    modifier = Modifier.padding(CardInset))

                is RestoreModel.Phase.Unavailable -> Text(
                    text = unavailableText(phase.reason),
                    modifier = Modifier.padding(CardInset),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error
                )

                is RestoreModel.Phase.Ready -> {
                    val draft = model.draft
                    SwitchPreference(
                        checked = draft.enabled,
                        onCheckedChange = model::onEnabledChange,
                        title = stringResource(R.string.restore_enable_title),
                        summary = stringResource(R.string.restore_enable_summary)
                    )
                    OverlayDropdownPreference(
                        items = RestoreMode.UI_ORDER.map { modeLabel(it) },
                        selectedIndex = RestoreMode.UI_ORDER.indexOf(draft.mode),
                        title = stringResource(R.string.restore_mode_title),
                        summary = stringResource(R.string.restore_mode_summary),
                        onSelectedIndexChange = model::onModeChange
                    )
                    SwitchPreference(
                        checked = draft.allowAlbum,
                        onCheckedChange = model::onAllowAlbumChange,
                        title = stringResource(R.string.restore_allow_album_title),
                        summary = stringResource(R.string.restore_allow_album_summary)
                    )
                    SwitchPreference(
                        checked = draft.dryRun,
                        onCheckedChange = model::onDryRunChange,
                        title = stringResource(R.string.restore_dry_run_title),
                        summary = stringResource(R.string.restore_dry_run_summary)
                    )
                    SwitchPreference(
                        checked = draft.autoDownload,
                        onCheckedChange = model::onAutoDownloadChange,
                        title = stringResource(R.string.restore_auto_download_title),
                        summary = stringResource(R.string.restore_auto_download_summary)
                    )
                    RestoreFooter(model)
                }
            }
            engine.status?.restore?.let { restore ->
                RestoreStatusBlock(restore, engine.restoredScanned)
            }
        }
    }
}

/** 卡片底部的"会发生什么"与保存动作 */
@Composable
private fun RestoreFooter(model: RestoreModel) {
    val draft = model.draft
    Column(
        modifier = Modifier.padding(horizontal = CardInset, vertical = CardInset),
        verticalArrangement = Arrangement.spacedBy(HintGap)
    ) {
        // 先告诉用户"保存后引擎会进哪个模式"：顶层 mode 才是引擎的总开关，
        // 用户选 album 却看不到模式变化，是最容易踩空的一步
        CardHint(stringResource(R.string.restore_engine_mode, engineModeText(draft.engineMode())))
        if (draft.albumBlocked) {
            CardHint(stringResource(R.string.restore_warn_album_blocked), MiuixTheme.colorScheme.error)
        }
        if (draft.enabled && draft.dryRun) {
            CardHint(stringResource(R.string.restore_warn_dry_run))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val state = model.saveState
            val status = when (state) {
                RestoreModel.SaveState.Saving -> stringResource(R.string.restore_saving)
                RestoreModel.SaveState.Saved -> stringResource(R.string.restore_saved)
                is RestoreModel.SaveState.Failed -> stringResource(R.string.restore_save_failed, state.reason)
                RestoreModel.SaveState.Idle -> if (model.dirty) {
                    stringResource(R.string.restore_dirty_hint)
                } else {
                    ""
                }
            }
            val color = if (state is RestoreModel.SaveState.Failed) {
                MiuixTheme.colorScheme.error
            } else {
                MiuixTheme.colorScheme.onSurfaceVariantSummary
            }
            Text(text = status, style = MiuixTheme.textStyles.footnote1, color = color,
                modifier = Modifier.weight(1f))
            TextButton(
                text = stringResource(R.string.restore_save),
                onClick = model::save,
                enabled = model.canSave,
                minWidth = 0.dp,
                insideMargin = PaddingValues(horizontal = CardInset, vertical = 6.dp),
                colors = ButtonDefaults.textButtonColorsPrimary()
            )
        }
    }
}

/** 引擎侧的实际进度：本轮完成了多少、有没有冲突、索引了几条 */
@Composable
private fun RestoreStatusBlock(restore: NativeEngineStatus.Restore, scanned: Int) {
    Column(
        modifier = Modifier.padding(horizontal = CardInset, vertical = CardInset),
        verticalArrangement = Arrangement.spacedBy(HintGap)
    ) {
        CardHint(stringResource(R.string.restore_label_restored))
        CardHint(
            stringResource(
                R.string.restore_summary_counts,
                NativeStatusFormat.count(restore.count),
                NativeStatusFormat.count(restore.skipped),
                NativeStatusFormat.count(restore.conflicts),
                NativeStatusFormat.count(restore.failed)
            )
        )
        CardHint(stringResource(R.string.restore_label_scanned))
        CardHint(stringResource(R.string.restore_scanned_count, scanned))
    }
}

/**
 * P1d 入口：一键跳到相册自己的云同步设置。
 *
 * <p>零 Hook 的边界就在这里：模块只负责"把用户送到那个界面"，云开关由用户在相册里关。
 * 打不开时给的是手动路径，而不是一句"操作失败"。
 */
@Composable
internal fun CloudSyncCard() {
    val context = LocalContext.current
    var outcome by remember { mutableStateOf<GalleryCloudSettings.Outcome?>(null) }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin)) {
        Column(
            modifier = Modifier.padding(horizontal = CardInset, vertical = CardInset),
            verticalArrangement = Arrangement.spacedBy(HintGap)
        ) {
            Text(
                text = stringResource(R.string.cloud_sync_title),
                style = MiuixTheme.textStyles.body1
            )
            Text(
                text = stringResource(R.string.cloud_sync_body),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            outcome?.let {
                Text(
                    text = outcomeText(it),
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (it.reachedGallery) {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    } else {
                        MiuixTheme.colorScheme.error
                    }
                )
            }
            TextButton(
                text = stringResource(R.string.cloud_sync_open),
                onClick = { outcome = GalleryCloudSettings.open(context) },
                minWidth = 0.dp,
                insideMargin = PaddingValues(horizontal = CardInset, vertical = 6.dp),
                colors = ButtonDefaults.textButtonColorsPrimary()
            )
        }
    }
}

@Composable
private fun unavailableText(reason: String): String = when (reason) {
    "no_root", "su_missing" -> stringResource(R.string.restore_unavailable_no_root)
    "config_invalid" -> stringResource(R.string.restore_unavailable_invalid)
    else -> stringResource(R.string.restore_unavailable_generic, reason)
}

@Composable
private fun modeLabel(mode: RestoreMode): String = when (mode) {
    RestoreMode.TEST -> stringResource(R.string.restore_mode_test)
    RestoreMode.MIRROR -> stringResource(R.string.restore_mode_mirror)
    RestoreMode.ALBUM -> stringResource(R.string.restore_mode_album)
}

@Composable
private fun outcomeText(outcome: GalleryCloudSettings.Outcome): String = when (outcome) {
    GalleryCloudSettings.Outcome.OPENED_CLOUD -> stringResource(R.string.cloud_sync_opened_cloud)
    GalleryCloudSettings.Outcome.OPENED_GALLERY_SETTINGS ->
        stringResource(R.string.cloud_sync_opened_gallery)
    GalleryCloudSettings.Outcome.NOT_INSTALLED -> stringResource(R.string.cloud_sync_not_installed)
    GalleryCloudSettings.Outcome.FAILED -> stringResource(R.string.cloud_sync_failed)
}

/** 卡片里的一段说明文字：小一档、副标题色 */
@Composable
private fun CardHint(
    text: String,
    color: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary
) {
    Text(text = text, style = MiuixTheme.textStyles.footnote1, color = color)
}

private val CardInset = 16.dp
