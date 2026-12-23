package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.state.ToggleableState
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.AlbumCatalog
import com.tongluosao.gallerysync.core.AlbumCover
import com.tongluosao.gallerysync.core.AlbumGroup
import com.tongluosao.gallerysync.core.AlbumScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Photos
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

/**
 * 同步相册选择：按相册（MediaStore 目录）展示名称、最多三张缩略图和相对路径，
 * 勾选即落盘到 {@code scan.albums} 与 {@code slim.albums}。
 *
 * <p>上传与空间优化共用同一份勾选范围（m05619），所以这个页面不是"上传设置"的附属项，
 * 而是与云端服务器并列的入口。未拿到媒体权限时只显示授权提示，不去读 MediaStore ——
 * 空列表会让人误以为相册全没了。
 */
@Composable
internal fun AlbumPickerContent(
    mirror: NativeMirrorModel,
    native: Boolean,
    mediaPermission: Boolean,
    onRequestMediaPermission: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp)
) {
    val context = LocalContext.current
    val docState = mirror.doc
    val docSettled = docState !is NativeMirrorModel.Doc.Loading
    var initialized by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var groups by remember { mutableStateOf<List<AlbumGroup>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(native, mediaPermission, docSettled) {
        if (!native || !mediaPermission || !docSettled) {
            initialized = false
            loading = false
            loadError = null
            groups = emptyList()
            selected = emptySet()
            return@LaunchedEffect
        }
        loading = true
        loadError = null
        val result = runCatching {
            withContext(Dispatchers.IO) { AlbumCatalog.group(MediaStoreAlbums.load(context)) }
        }
        result.onSuccess { loaded ->
            groups = loaded
            selected = AlbumCatalog.initialSelection(mirror.document, loaded).toSet()
            initialized = true
        }.onFailure { error ->
            groups = emptyList()
            selected = emptySet()
            initialized = false
            loadError = error.message ?: error.javaClass.simpleName
        }
        loading = false
    }

    fun applySelection(next: Set<String>) {
        val saved = AlbumCatalog.saveList(next)
        selected = saved.toSet()
        mirror.saveAlbumScope(saved)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().then(modifier).overScrollVertical(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(BlockGap)
    ) {
        if (!native) {
            item(key = "legacy") {
                HintCard(stringResource(R.string.album_picker_legacy))
            }
            return@LazyColumn
        }

        item(key = "picker_header") {
            PickerHeaderCard(
                initialized = initialized,
                loading = loading,
                selectedCount = selected.size,
                totalCount = groups.size,
                mirror = mirror,
                onSelectAll = {
                    val all = LinkedHashSet<String>()
                    for (album in groups) {
                        if (all.size >= AlbumScope.MAX_ALBUMS) break
                        all += album.relativePath
                    }
                    applySelection(all)
                },
                onClearAll = { applySelection(emptySet()) },
                enabled = initialized && !loading
            )
        }

        if (!mediaPermission) {
            item(key = "permission") {
                PermissionCard(onRequestMediaPermission)
            }
            return@LazyColumn
        }

        if (loading) {
            item(key = "loading") {
                Text(
                    text = stringResource(R.string.album_picker_loading),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = ScreenMargin)
                )
            }
        }

        loadError?.let { reason ->
            item(key = "error") {
                HintCard(stringResource(R.string.album_picker_load_failed, reason))
            }
        }

        if (initialized && groups.isEmpty() && loadError == null) {
            item(key = "empty") {
                HintCard(stringResource(R.string.album_picker_empty))
            }
        }

        items(groups, key = { it.relativePath }) { album ->
            val checked = album.relativePath in selected
            AlbumRow(
                album = album,
                checked = checked,
                enabled = initialized && !loading,
                onToggle = { applySelection(AlbumCatalog.toggle(selected, album.relativePath)) }
            )
        }
    }
}

@Composable
private fun PickerHeaderCard(
    initialized: Boolean,
    loading: Boolean,
    selectedCount: Int,
    totalCount: Int,
    mirror: NativeMirrorModel,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    enabled: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.album_picker_desc),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            Text(
                text = if (loading || (!initialized && mirror.available)) {
                    stringResource(R.string.album_picker_loading)
                } else {
                    stringResource(R.string.album_picker_summary, selectedCount, totalCount)
                },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    text = stringResource(R.string.album_picker_select_all),
                    onClick = onSelectAll,
                    enabled = enabled
                )
                TextButton(
                    text = stringResource(R.string.album_picker_clear_all),
                    onClick = onClearAll,
                    enabled = enabled
                )
            }
            SaveHint(mirror.saveState)
        }
    }
}

@Composable
private fun SaveHint(state: NativeMirrorModel.SaveState) {
    val (text, error) = when (state) {
        NativeMirrorModel.SaveState.Idle -> return
        NativeMirrorModel.SaveState.Saving -> stringResource(R.string.album_picker_saving) to false
        NativeMirrorModel.SaveState.Saved -> stringResource(R.string.album_picker_saved) to false
        is NativeMirrorModel.SaveState.Failed ->
            stringResource(R.string.album_picker_save_failed, state.reason) to true
    }
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = if (error) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary
    )
}

@Composable
private fun PermissionCard(onRequest: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.album_picker_permission),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface
            )
            Button(
                onClick = onRequest,
                modifier = Modifier.fillMaxWidth(),
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                colors = ButtonDefaults.buttonColorsPrimary()
            ) {
                Text(text = stringResource(R.string.action_grant_permission))
            }
        }
    }
}

@Composable
private fun HintCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(16.dp)
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }
}

@Composable
private fun AlbumRow(
    album: AlbumGroup,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AlbumCollage(album.covers)
            Column(
                modifier = Modifier.weight(1f).padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = album.name,
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = albumCounts(album),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = album.relativePath,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Checkbox(
                state = if (checked) ToggleableState.On else ToggleableState.Off,
                onClick = onToggle,
                enabled = enabled,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}

@Composable
private fun albumCounts(album: AlbumGroup): String {
    val parts = ArrayList<String>()
    if (album.photoCount > 0) {
        parts += stringResource(R.string.album_picker_photo_count, album.photoCount)
    }
    if (album.videoCount > 0) {
        parts += stringResource(R.string.album_picker_video_count, album.videoCount)
    }
    return parts.joinToString(" · ")
}

@Composable
private fun AlbumCollage(covers: List<AlbumCover>) {
    Box(
        modifier = Modifier
            .width(CoverWidth)
            .height(CoverHeight)
            .clip(RoundedCornerShape(CoverCorner))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        when (covers.size) {
            0 -> Text(
                text = "—",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            1 -> CoverImage(covers[0], Modifier.fillMaxSize())
            2 -> Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(CoverGap)
            ) {
                CoverImage(covers[0], Modifier.weight(1f).fillMaxHeight())
                CoverImage(covers[1], Modifier.weight(1f).fillMaxHeight())
            }
            else -> Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(CoverGap)
            ) {
                CoverImage(covers[0], Modifier.weight(1.25f).fillMaxHeight())
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(CoverGap)
                ) {
                    CoverImage(covers[1], Modifier.fillMaxWidth().weight(1f))
                    CoverImage(covers[2], Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CoverImage(cover: AlbumCover, modifier: Modifier) {
    var bitmap by remember(cover.path) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(cover.path) {
        bitmap = ThumbnailLoader.load(cover.path, cover.isVideo, CoverPx)
    }
    Box(
        modifier = modifier.background(MiuixTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                painter = rememberSymbolPainter(MiuixIcons.Symbol.Photos),
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(24.dp)
            )
        }
        if (cover.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .size(14.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "▶",
                    style = MiuixTheme.textStyles.footnote2,
                    color = Color.White
                )
            }
        }
    }
}

private val CoverWidth = 112.dp
private val CoverHeight = 84.dp
private val CoverCorner = 12.dp
private val CoverGap = 2.dp
private const val CoverPx = 240
