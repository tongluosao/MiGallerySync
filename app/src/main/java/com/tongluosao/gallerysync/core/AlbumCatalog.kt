package com.tongluosao.gallerysync.core

/** MediaStore 的一行媒体（只保留相册展示需要的字段）。 */
data class AlbumMedia(
    val path: String,
    val relativeDir: String,
    val albumName: String,
    val modified: Long,
    val isVideo: Boolean
)

data class AlbumCover(val path: String, val isVideo: Boolean)

data class AlbumGroup(
    val relativePath: String,
    val name: String,
    val covers: List<AlbumCover>,
    val photoCount: Int,
    val videoCount: Int,
    val latestModified: Long
) {
    val mediaCount: Int get() = photoCount + videoCount
}

/**
 * 相册聚合与勾选逻辑（纯 Kotlin）。MediaStore 查询只负责产出 [AlbumMedia]，
 * 这里按相对目录分组、按最新修改倒序、每册取最多 3 张缩略图。
 */
object AlbumCatalog {
    const val MAX_COVERS = 3

    fun group(items: List<AlbumMedia>): List<AlbumGroup> {
        val byAlbum = LinkedHashMap<String, MutableList<AlbumMedia>>()
        for (item in items) {
            val rel = AlbumScope.normalizeRelative(item.relativeDir) ?: continue
            val name = item.albumName.trim().ifEmpty { rel.substringAfterLast('/') }
            byAlbum.getOrPut(rel) { ArrayList() } += item.copy(relativeDir = rel, albumName = name)
        }
        return byAlbum.map { (rel, list) ->
            val sorted = list.sortedWith(
                compareByDescending<AlbumMedia> { it.modified }.thenByDescending { it.path }
            )
            AlbumGroup(
                relativePath = rel,
                name = sorted.first().albumName,
                covers = sorted.take(MAX_COVERS).map { AlbumCover(it.path, it.isVideo) },
                photoCount = sorted.count { !it.isVideo },
                videoCount = sorted.count { it.isVideo },
                latestModified = sorted.first().modified
            )
        }.sortedWith(
            compareByDescending<AlbumGroup> { it.latestModified }.thenBy { it.relativePath }
        )
    }

    /** 进入页面时从 config 算初始勾选：按当前上传范围匹配已显示的相册（列表本身是显式相册名）。 */
    fun initialSelection(document: Map<String, Any?>?, groups: List<AlbumGroup>): Set<String> {
        val roots = AlbumScope.uploadRoots(document)
        val out = LinkedHashSet<String>()
        for (group in groups) {
            val abs = AlbumScope.STORAGE_ROOT + "/" + group.relativePath
            if (roots.any { AlbumScope.isUnder(abs, it) }) {
                if (out.size >= AlbumScope.MAX_ALBUMS) break
                out += group.relativePath
            }
        }
        return out
    }

    fun toggle(selected: Set<String>, relativePath: String): Set<String> {
        val rel = AlbumScope.normalizeRelative(relativePath) ?: return selected
        val next = LinkedHashSet(selected)
        if (!next.remove(rel)) {
            if (next.size < AlbumScope.MAX_ALBUMS) next += rel
        }
        return next
    }

    fun saveList(selected: Set<String>): List<String> =
        selected.mapNotNull { AlbumScope.normalizeRelative(it) }.distinct().take(AlbumScope.MAX_ALBUMS)}
