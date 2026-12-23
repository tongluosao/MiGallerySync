package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上传范围与空间优化范围共用一份「同步相册」勾选（m05653 / m05619）。 */
class AlbumScopeTest {

    @Test
    fun uploadRootsPreferNewScanAlbumsOverLegacyDirsAndDefaults() {
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera"),
            AlbumScope.uploadRoots(
                mapOf("scan" to mapOf("albums" to listOf("DCIM/Camera", "../evil", "")))
            )
        )
        // scan.albums 键存在且为空 = 明确一个都不选，不能回退到默认三根
        assertTrue(
            AlbumScope.uploadRoots(
                mapOf("scan" to mapOf("albums" to emptyList<String>()))
            ).isEmpty()
        )
        // 旧配置没有 scan.albums 时继续尊重 scan.dirs
        assertEquals(
            listOf("/storage/emulated/0/Pictures/WeChat"),
            AlbumScope.uploadRoots(
                mapOf("scan" to mapOf("dirs" to listOf("/sdcard/Pictures/WeChat/")))
            )
        )
        // 都没有时才默认 DCIM / Pictures / Movies
        assertEquals(AlbumScope.DEFAULT_ROOTS, AlbumScope.uploadRoots(null))
        assertEquals(AlbumScope.DEFAULT_ROOTS, AlbumScope.uploadRoots(mapOf("slim" to emptyMap<String, Any>())))
    }

    @Test
    fun sanitizeRelativeRejectsUnsafeEntriesAndCapsCount() {
        assertEquals(
            listOf("DCIM/Camera", "Pictures/WeChat"),
            AlbumScope.sanitizeRelative(
                listOf(" DCIM/Camera ", "Pictures/WeChat", "../escape", "a//b", "DCIM/Camera", 42, "")
            )
        )
        assertEquals(AlbumScope.MAX_ALBUMS, AlbumScope.sanitizeRelative((0 until 600).map { "DCIM/Album$it" }).size)
        assertTrue(AlbumScope.sanitizeRelative("DCIM/Camera").isEmpty())
    }

    @Test
    fun slimRootsInheritUploadAndCanOnlyNarrowNeverWiden() {
        val upload = mapOf("scan" to mapOf("albums" to listOf("DCIM/Camera", "Pictures/WeChat")))
        // 没写 slim.albums：完整继承上传范围
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/Pictures/WeChat"),
            AlbumScope.effectiveSlimRoots(upload)
        )
        // 空数组同样继承，不是"整库"
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/Pictures/WeChat"),
            AlbumScope.effectiveSlimRoots(upload + ("slim" to mapOf("albums" to emptyList<String>())))
        )
        // slim 写了上传集合之外的目录：被裁掉，不能更宽
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera"),
            AlbumScope.effectiveSlimRoots(
                mapOf(
                    "scan" to mapOf("albums" to listOf("DCIM/Camera")),
                    "slim" to mapOf("albums" to listOf("DCIM/Camera", "DCIM/Screenshots"))
                )
            )
        )
        // 父目录对子目录取交集时保留更窄的
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera"),
            AlbumScope.effectiveSlimRoots(
                mapOf(
                    "scan" to mapOf("albums" to listOf("DCIM/Camera")),
                    "slim" to mapOf("albums" to listOf("DCIM"))
                )
            )
        )
        // 一个都没上传时优化范围也是空
        assertTrue(
            AlbumScope.effectiveSlimRoots(
                mapOf(
                    "scan" to mapOf("albums" to emptyList<String>()),
                    "slim" to mapOf("albums" to listOf("DCIM/Camera"))
                )
            ).isEmpty()
        )
    }

    @Test
    fun isUnderUsesDirectoryBoundariesAndRejectsEmptyRoots() {
        assertTrue(AlbumScope.isUnder("/storage/emulated/0/DCIM/Camera/a.jpg", "/storage/emulated/0/DCIM/Camera"))
        assertTrue(AlbumScope.isUnder("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/DCIM"))
        assertFalse(AlbumScope.isUnder("/storage/emulated/0/DCIM2/a.jpg", "/storage/emulated/0/DCIM"))
        assertFalse(AlbumScope.isUnder("/storage/emulated/0/DCIM/a.jpg", ""))
        // 存储别名先归一才比较；root 必须是绝对路径
        assertTrue(AlbumScope.isUnder("/sdcard/DCIM/a.jpg", "/storage/emulated/0/DCIM"))
        assertFalse(AlbumScope.isUnder("/storage/emulated/0/DCIM/a.jpg", "DCIM"))
    }
}
