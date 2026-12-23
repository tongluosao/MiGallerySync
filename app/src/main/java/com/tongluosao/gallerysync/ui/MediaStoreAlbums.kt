package com.tongluosao.gallerysync.ui

import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.tongluosao.gallerysync.core.AlbumMedia
import com.tongluosao.gallerysync.core.AlbumScope

/**
 * 从 MediaStore 读取相册目录与缩略图候选。
 *
 * <p>按相册逻辑分组：图片/视频分别查询后合并，目录取文件实际所在目录（与路径栏一致），
 * 名称优先用 MediaStore 的 bucket_display_name。只取 storage_root 下的文件；隐藏目录
 * 由引擎扫描规则另行过滤。所有列在旧系统上按可用性读取。
 */
internal object MediaStoreAlbums {

    fun load(context: Context): List<AlbumMedia> {
        val out = ArrayList<AlbumMedia>()
        query(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, out = out)
        query(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, out = out)
        return out
    }

    private fun query(
        context: Context,
        uri: android.net.Uri,
        isVideo: Boolean,
        out: MutableList<AlbumMedia>
    ) {
        val relativeColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH)
        } else {
            emptyArray()
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        ) + relativeColumn
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.IS_PENDING + " = 0"
        } else {
            null
        }
        context.contentResolver.query(
            uri,
            projection,
            selection,
            null,
            MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
        )?.use { cursor ->
            val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            val modifiedIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val bucketIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val relativeIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            } else {
                -1
            }
            while (cursor.moveToNext()) {
                val rawPath = cursor.getString(dataIdx) ?: continue
                val path = AlbumScope.normalizeStoragePath(rawPath)
                if (!path.startsWith(AlbumScope.STORAGE_ROOT + "/")) continue
                val fromPath = path.substring(AlbumScope.STORAGE_ROOT.length + 1)
                    .substringBeforeLast('/', "")
                val fromStore = if (relativeIdx >= 0) cursor.getString(relativeIdx) else null
                val relative = AlbumScope.normalizeRelative(fromStore ?: fromPath)
                    ?: AlbumScope.normalizeRelative(fromPath)
                    ?: continue
                val name = (if (bucketIdx >= 0) cursor.getString(bucketIdx) else null)
                    ?.trim()
                    .takeUnless { it.isNullOrEmpty() }
                    ?: relative.substringAfterLast('/')
                out += AlbumMedia(
                    path = path,
                    relativeDir = relative,
                    albumName = name,
                    modified = cursor.getLong(modifiedIdx) * 1000L,
                    isVideo = isVideo
                )
            }
        }
        if (out.size >= MAX_ITEMS) {
            out.subList(MAX_ITEMS, out.size).clear()
        }
    }

    private const val MAX_ITEMS = 200_000
}
