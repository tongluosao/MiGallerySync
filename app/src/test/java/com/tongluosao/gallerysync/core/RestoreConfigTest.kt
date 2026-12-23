package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * restore 节的读写：字段名与引擎一一对应、未知值一律退回最保守的 test、
 * 以及"改一节不影响其它节"这条边界。
 */
class RestoreConfigTest {

    @Test
    fun defaultsAreConservative() {
        val config = RestoreConfig()
        assertFalse(config.enabled)
        assertEquals(RestoreMode.TEST, config.mode)
        assertFalse(config.allowAlbum)
        assertFalse(config.autoDownload)
        assertEquals(RestoreConfig.DEFAULT_MAX_FILES, config.maxFiles)
        assertEquals(0L, config.maxBytes)
        assertFalse(config.writesOriginals)
        assertEquals(RestoreConfig.MODE_RESTORE_TEST, config.engineMode())
    }

    @Test
    fun sectionUsesEngineKeyNames() {
        val section = RestoreConfig().section()
        assertEquals(
            listOf("enabled", "mode", "allow_album", "dry_run", "auto_download", "max_files", "max_bytes"),
            section.keys.toList()
        )
        assertEquals(false, section["enabled"])
        assertEquals("test", section["mode"])
        assertEquals(false, section["allow_album"])
        assertEquals(false, section["dry_run"])
        assertEquals(false, section["auto_download"])
        assertEquals(50, section["max_files"])
        assertEquals(0L, section["max_bytes"])
    }

    @Test
    fun applyToKeepsOtherSectionsAndUnknownKeys() {
        val document = linkedMapOf<String, Any?>(
            "version" to 1L,
            "mode" to "upload",
            "upload" to linkedMapOf<String, Any?>("concurrency" to 3),
            "webdav" to linkedMapOf<String, Any?>("base_url" to "https://example.com"),
            "user_added" to "keep me"
        )
        val merged = RestoreConfig(enabled = true, mode = RestoreMode.MIRROR).applyTo(document)
        assertEquals("keep me", merged["user_added"])
        assertEquals(linkedMapOf<String, Any?>("concurrency" to 3), merged["upload"])
        assertEquals(linkedMapOf<String, Any?>("base_url" to "https://example.com"), merged["webdav"])
        assertEquals("restore_test", merged["mode"])
        assertEquals(1L, merged["version"])
    }

    @Test
    fun applyToAddsVersionWhenMissing() {
        val merged = RestoreConfig().applyTo(null)
        assertEquals(RestoreConfig.VERSION, merged["version"])
        assertEquals(false, (merged["restore"] as Map<*, *>)["dry_run"])
    }

    @Test
    fun onlyAlbumWithAllowAlbumWritesOriginalsAndSwitchesEngineMode() {
        val album = RestoreConfig(enabled = true, mode = RestoreMode.ALBUM, allowAlbum = true)
        assertTrue(album.writesOriginals)
        assertFalse(album.albumBlocked)
        assertEquals("restore_dcim", album.engineMode())
        assertEquals("restore_dcim", album.applyTo(null)["mode"])
    }

    @Test
    fun albumWithoutAllowAlbumStaysOnTestMode() {
        val blocked = RestoreConfig(enabled = true, mode = RestoreMode.ALBUM, allowAlbum = false)
        assertFalse(blocked.writesOriginals)
        assertTrue(blocked.albumBlocked)
        assertEquals("restore_test", blocked.engineMode())
        assertEquals("restore_test", blocked.applyTo(null)["mode"])
    }

    @Test
    fun disablingRestoreLeavesTopLevelModeUntouched() {
        // 顶层 mode 是引擎总开关，可能被用户手工设成 upload；关个恢复不该顺手关上传
        val merged = RestoreConfig(enabled = false, mode = RestoreMode.ALBUM, allowAlbum = true)
            .applyTo(linkedMapOf<String, Any?>("mode" to "upload"))
        assertEquals("upload", merged["mode"])
    }

    @Test
    fun unknownModeFallsBackToTest() {
        val config = RestoreConfig.readSection(linkedMapOf<String, Any?>("mode" to "albummm"))
        assertEquals(RestoreMode.TEST, config.mode)
        assertEquals(RestoreMode.TEST, RestoreConfig.readSection(linkedMapOf<String, Any?>("mode" to 3)).mode)
    }

    @Test
    fun legacyDcimKeysStillMeanAlbum() {
        val config = RestoreConfig.readSection(
            linkedMapOf<String, Any?>("enabled" to true, "mode" to "dcim", "allow_dcim" to true)
        )
        assertEquals(RestoreMode.ALBUM, config.mode)
        assertTrue(config.allowAlbum)
        assertTrue(config.writesOriginals)

        // 只写了 mode=dcim 但没允许：仍然显示成 album，但不算允许写原路径
        val notAllowed = RestoreConfig.readSection(linkedMapOf<String, Any?>("mode" to "dcim"))
        assertEquals(RestoreMode.ALBUM, notAllowed.mode)
        assertFalse(notAllowed.allowAlbum)
    }

    @Test
    fun readsMissingSectionAsDefaults() {
        assertEquals(RestoreConfig(), RestoreConfig.readSection(null))
        assertEquals(RestoreConfig(), RestoreConfig.fromDocument(linkedMapOf<String, Any?>("mode" to "upload")))
        assertEquals(RestoreConfig(), RestoreConfig.fromDocument(null))
    }

    @Test
    fun clampsLimits() {
        assertEquals(0, RestoreConfig.clampMaxFiles(-1))
        assertEquals(10_000, RestoreConfig.clampMaxFiles(99_999))
        assertEquals(50, RestoreConfig.clampMaxFiles(50))
        assertEquals(0L, RestoreConfig.clampMaxBytes(-5))
        assertEquals(1_048_576L, RestoreConfig.clampMaxBytes(1_048_576L))
        assertEquals(7, RestoreConfig.readSection(linkedMapOf<String, Any?>("max_files" to 7L)).maxFiles)
        assertEquals(10_000, RestoreConfig.readSection(linkedMapOf<String, Any?>("max_files" to 1_000_000L)).maxFiles)
    }

    @Test
    fun readsAllFieldsIncludingStringNumbers() {
        val config = RestoreConfig.readSection(
            linkedMapOf<String, Any?>(
                "enabled" to true,
                "mode" to "mirror",
                "allow_album" to false,
                "dry_run" to true,
                "auto_download" to true,
                "max_files" to "12",
                "max_bytes" to 2048
            )
        )
        assertEquals(true, config.enabled)
        assertEquals(RestoreMode.MIRROR, config.mode)
        assertEquals(true, config.autoDownload)
        assertEquals(12, config.maxFiles)
        assertEquals(2048L, config.maxBytes)
    }

    @Test
    fun modeWireValuesFollowUiOrder() {
        assertEquals(listOf("test", "mirror", "album"), RestoreMode.wireValues())
        assertEquals(RestoreMode.TEST, RestoreMode.fromWire(null))
        assertEquals(RestoreMode.MIRROR, RestoreMode.fromWire(" mirror "))
        assertNull(RestoreMode.UI_ORDER.firstOrNull { it.wire == "dcim" })
    }

    @Test
    fun disablingRestoreResumesOnlyConfiguredBackupAndPreservesExtraFields() {
        for (enabled in listOf(false, true)) {
            val base = mapOf("mode" to "restore_dcim", "restore" to mapOf("preview_only" to true),
                "scan" to mapOf("enabled" to enabled), "webdav" to mapOf("url" to "https://dav.example"))
            val out = RestoreConfig().applyTo(base)
            assertEquals(if (enabled) "upload" else "read_only", out["mode"])
            assertEquals(true, (out["restore"] as Map<*, *>)["preview_only"])
            assertEquals("read_only", RestoreConfig().applyTo(base - "webdav")["mode"])
        }
    }
}
