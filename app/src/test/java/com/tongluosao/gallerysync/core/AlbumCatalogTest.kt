package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 相册分组、封面排序与勾选纯逻辑单测。 */
class AlbumCatalogTest {

    private fun media(
        path: String,
        dir: String,
        name: String,
        modified: Long,
        video: Boolean = false
    ) = AlbumMedia(
        path = "/storage/emulated/0/$path",
        relativeDir = dir,
        albumName = name,
        modified = modified,
        isVideo = video
    )

    private val items = listOf(
        media("DCIM/Camera/a.jpg", "DCIM/Camera", "相机", 1_000L),
        media("DCIM/Camera/b.jpg", "DCIM/Camera/", "相机", 5_000L),
        media("DCIM/Camera/c.mp4", "DCIM/Camera", "相机", 4_000L, video = true),
        media("DCIM/Camera/d.mp4", "DCIM/Camera", "", 3_000L, video = true),
        media("DCIM/Camera/e.jpg", "DCIM/Camera", "相机", 2_000L),
        media("Pictures/WeChat/f.png", "Pictures/WeChat", "", 2_500L),
        // 坏目录（穿越/空）应被忽略
        media("DCIM/../g.jpg", "../bad", "坏目录", 9_000L),
        media("DCIM/h.jpg", "", "", 9_000L)
    )

    @Test
    fun groupByAlbumKeepsThreeNewestCoversAndCountsVideos() {
        val groups = AlbumCatalog.group(items)
        assertEquals(listOf("DCIM/Camera", "Pictures/WeChat"), groups.map { it.relativePath })
        val camera = groups[0]
        assertEquals("相机", camera.name)
        assertEquals(3, camera.photoCount)
        assertEquals(2, camera.videoCount)
        assertEquals(5_000L, camera.latestModified)
        // 最新三张：b.jpg (5000), c.mp4 (4000), d.mp4 (3000)，视频保留角标标记
        assertEquals(
            listOf(
                AlbumCover("/storage/emulated/0/DCIM/Camera/b.jpg", false),
                AlbumCover("/storage/emulated/0/DCIM/Camera/c.mp4", true),
                AlbumCover("/storage/emulated/0/DCIM/Camera/d.mp4", true)
            ),
            camera.covers
        )
        // 名称缺失时退回目录末段
        assertEquals("WeChat", groups[1].name)
        assertEquals(1, groups[1].photoCount)
        assertEquals(0, groups[1].videoCount)
    }

    @Test
    fun initialSelectionFollowsUploadScope() {
        val groups = AlbumCatalog.group(items)
        // 默认三根：两个相册都在 DCIM/Pictures 下，全选
        assertEquals(setOf("DCIM/Camera", "Pictures/WeChat"), AlbumCatalog.initialSelection(null, groups))
        // 显式勾选：只选中的那个
        assertEquals(
            setOf("DCIM/Camera"),
            AlbumCatalog.initialSelection(
                mapOf("scan" to mapOf("albums" to listOf("DCIM/Camera"))), groups
            )
        )
        // 明确空数组：一个都不选
        assertTrue(
            AlbumCatalog.initialSelection(
                mapOf("scan" to mapOf("albums" to emptyList<String>())), groups
            ).isEmpty()
        )
        // 旧 scan.dirs 指向父目录：其下相册算已选
        assertEquals(
            setOf("DCIM/Camera"),
            AlbumCatalog.initialSelection(
                mapOf("scan" to mapOf("dirs" to listOf("/sdcard/DCIM"))), groups
            )
        )
    }

    @Test
    fun toggleAndSaveListNormalizeAndDeduplicate() {
        val added = AlbumCatalog.toggle(emptySet(), "DCIM/Camera")
        assertEquals(setOf("DCIM/Camera"), added)
        val removed = AlbumCatalog.toggle(added, "DCIM/Camera")
        assertTrue(removed.isEmpty())
        // 非法相对路径不改变当前选择
        assertEquals(added, AlbumCatalog.toggle(added, "../evil"))
        assertEquals(
            listOf("DCIM/Camera", "Pictures/WeChat"),
            AlbumCatalog.saveList(linkedSetOf("DCIM/Camera", "../evil", "Pictures/WeChat", "DCIM/Camera", ""))
        )
        // 上限保护：超过最大相册数时多出的勾选不生效
        var many = emptySet<String>()
        repeat(AlbumScope.MAX_ALBUMS + 5) { many = AlbumCatalog.toggle(many, "DCIM/Album$it") }
        assertEquals(AlbumScope.MAX_ALBUMS, many.size)
        assertFalse("DCIM/Album512" in many)
    }
}
