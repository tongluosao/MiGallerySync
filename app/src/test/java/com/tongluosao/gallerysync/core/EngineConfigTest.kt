package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * config.json 的引擎四节：读默认值、只改自己那几键、把自己不认识的键原样带回去。
 *
 * <p>"不认识的键必须保留"是本类最重要的一条：这份文件人和 App 共写，
 * 引擎将来加的键不能被一次保存抹掉。
 */
class EngineConfigTest {

    private fun document(json: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return NativeJson.read(json) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun section(document: Map<String, Any?>, name: String): Map<String, Any?> =
        document[name] as Map<String, Any?>

    @Test
    fun defaultsAreSafe() {
        val config = EngineConfig()
        assertFalse(config.autoDownload)
        assertFalse(config.downloadEnabled)
        assertTrue(config.downloadDryRun)
        assertFalse(config.trashWatch)
        assertFalse(config.scanEnabled)
        assertTrue(config.scanDirs.isEmpty())
    }

    @Test
    fun readsSectionsAndLegacyEnabled() {
        val config = EngineConfig.fromDocument(
            document(
                """
                {"events":{"enabled":true},"trash":{"watch":true},
                 "download":{"enabled":true,"dry_run":false,"concurrency":2,"max_files":50},
                 "scan":{"enabled":true,"dirs":["/sdcard/DCIM","/sdcard/Pictures"]}}
                """.trimIndent()
            )
        )
        assertTrue(config.autoDownload)
        assertTrue(config.trashWatch)
        assertTrue(config.downloadEnabled)
        assertFalse(config.downloadDryRun)
        assertTrue(config.scanEnabled)
        assertEquals(listOf("/sdcard/DCIM", "/sdcard/Pictures"), config.scanDirs)
    }

    @Test
    fun autoDownloadPrefersCanonicalKey() {
        val config = EngineConfig.fromDocument(
            document("""{"events":{"auto_download":true,"enabled":false}}""")
        )
        assertTrue(config.autoDownload)
    }

    @Test
    fun mergePreservesUnknownKeysEverywhere() {
        val base = document(
            """
            {"version":1,"mode":"upload",
             "webdav":{"url":"https://dav.example.com","root":"/mgs"},
             "upload":{"concurrency":3,"wifi_only":false},
             "download":{"enabled":false,"concurrency":2,"max_bytes":0,"mode":"mirror"},
             "scan":{"enabled":false,"max_new_files":10,"dirs":[]},
             "restore":{"enabled":true,"mode":"test"}}
            """.trimIndent()
        )
        val merged = EngineConfig(
            autoDownload = true,
            downloadEnabled = true,
            downloadDryRun = false,
            trashWatch = true,
            scanEnabled = true,
            scanDirs = listOf("/sdcard/DCIM")
        ).mergeInto(base)

        // 其它顶层键原样保留（顺序也不动：version/mode 仍在最前）
        assertEquals(1L, merged["version"])
        assertEquals("upload", merged["mode"])
        assertEquals(2, section(merged, "webdav").size)
        assertEquals(3L, section(merged, "upload")["concurrency"])
        // 同一节里的其它键也保留
        val download = section(merged, "download")
        assertEquals(true, download["enabled"])
        assertEquals(false, download["dry_run"])
        assertEquals(2L, download["concurrency"])
        assertEquals(0L, download["max_bytes"])
        assertEquals("mirror", download["mode"])
        assertEquals(10L, section(merged, "scan")["max_new_files"])
        assertEquals(listOf("/sdcard/DCIM"), section(merged, "scan")["dirs"])
        // 没碰的节保持原样（restore.enabled 原本是 true，不能被引擎开关改写）
        assertEquals(true, section(merged, "restore")["enabled"])
    }

    @Test
    fun mergeAddsMissingSectionsAndCanonicalKeys() {
        val merged = EngineConfig(autoDownload = true, trashWatch = true).mergeInto(emptyMap())
        assertTrue(merged.containsKey(EngineConfig.SECTION_EVENTS))
        assertEquals(true, section(merged, "events")[EngineConfig.KEY_AUTO_DOWNLOAD])
        assertEquals(true, section(merged, "events")[EngineConfig.LEGACY_ENABLED])
        assertEquals(true, section(merged, "trash")[EngineConfig.KEY_WATCH])
        assertEquals(false, section(merged, "download")[EngineConfig.LEGACY_ENABLED])
        assertEquals(true, section(merged, "download")[EngineConfig.KEY_DRY_RUN])
    }

    @Test
    fun mergeReplacesNonObjectSection() {
        val merged = EngineConfig(scanEnabled = true).mergeInto(
            document("""{"scan":"broken"}""")
        )
        assertEquals(true, section(merged, "scan")["enabled"])
    }

    @Test
    fun roundTripThroughWriterKeepsValues() {
        val config = EngineConfig(
            autoDownload = true,
            downloadEnabled = true,
            downloadDryRun = false,
            trashWatch = true,
            scanEnabled = true,
            scanDirs = listOf("/sdcard/DCIM/Camera")
        )
        val text = NativeJsonWriter.encode(config.mergeInto(emptyMap()))
        @Suppress("UNCHECKED_CAST")
        val back = NativeJson.read(text) as Map<String, Any?>
        assertEquals(config, EngineConfig.fromDocument(back))
    }

    @Test
    fun slimDefaultsAreOffAndDryRun() {
        val config = EngineConfig()
        assertFalse(config.slimEnabled)
        assertTrue(config.slimDryRun)
    }

    @Test
    fun readsSlimSection() {
        val config = EngineConfig.fromDocument(
            document("""{"slim":{"enabled":true,"dry_run":false}}""")
        )
        assertTrue(config.slimEnabled)
        assertFalse(config.slimDryRun)
    }

    @Test
    fun savePreservesEngineSideSlimPolicyKeys() {
        // min_age_days / min_bytes / albums 由引擎（或人）负责，App 保存不能抹掉
        val base = document(
            """
            {"version":1,
             "slim":{"enabled":false,"dry_run":true,"min_age_days":30,"min_bytes":8388608,
                     "albums":["/sdcard/DCIM/Camera"],"preview_max_edge":2560}}
            """.trimIndent()
        )
        val merged = EngineConfig(slimEnabled = true, slimDryRun = false).mergeInto(base)
        val slim = section(merged, EngineConfig.SECTION_SLIM)
        assertEquals(true, slim["enabled"])
        assertEquals(false, slim["dry_run"])
        assertEquals(30L, slim["min_age_days"])
        assertEquals(8388608L, slim["min_bytes"])
        assertEquals(listOf("/sdcard/DCIM/Camera"), slim["albums"])
        assertEquals(2560L, slim["preview_max_edge"])
    }

    @Test
    fun saveDropsTestAlbumResidueFromSlimWhitelist() {
        // H4 验收脚本留在 slim.albums 里的 "DCIM/P28Real" 这类白名单必须被清掉：
        // 那些相册在新机器上不存在，留着等于让空间优化一个文件都扫不到。
        val base = document(
            """
            {"version":1,
             "slim":{"enabled":false,"dry_run":true,
                     "albums":["DCIM/P28Real","DCIM/Camera","/sdcard/DCIM/P28Test","DCIM/F4Test","DCIM/Camera"]}}
            """.trimIndent()
        )
        val slim = section(EngineConfig(slimEnabled = true, slimDryRun = false).mergeInto(base), EngineConfig.SECTION_SLIM)
        assertEquals(listOf("DCIM/Camera"), slim["albums"])
        // 人配的开关不受清理影响
        assertEquals(true, slim["enabled"])
        assertEquals(false, slim["dry_run"])
    }

    @Test
    fun sanitizeAlbumsOnlyTouchesListValuesAndTestNames() {
        assertNull("不是数组时不许凭空造键", EngineConfig.sanitizeAlbums(null))
        assertNull(EngineConfig.sanitizeAlbums("DCIM/Camera"))
        assertEquals(listOf("DCIM/Camera"), EngineConfig.sanitizeAlbums(listOf("DCIM/Camera", 7, " ")))
        assertTrue(EngineConfig.isTestAlbum("DCIM/P28Real"))
        assertTrue(EngineConfig.isTestAlbum("/sdcard/DCIM/P28Test/"))
        assertTrue(EngineConfig.isTestAlbum("F4Test"))
        assertFalse(EngineConfig.isTestAlbum("DCIM/Camera"))
    }

    @Test
    fun slimSectionRoundTripsThroughWriter() {
        val config = EngineConfig(slimEnabled = true, slimDryRun = false)
        val text = NativeJsonWriter.encode(config.mergeInto(emptyMap()))
        @Suppress("UNCHECKED_CAST")
        val back = NativeJson.read(text) as Map<String, Any?>
        assertEquals(config, EngineConfig.fromDocument(back))
        assertEquals(
            true,
            section(back, EngineConfig.SECTION_SLIM)[EngineConfig.LEGACY_ENABLED]
        )
    }

    @Test
    fun parseDirsAcceptsCommaAndNewline() {
        val dirs = EngineConfig.parseDirs(
            "/sdcard/DCIM, /sdcard/Pictures\n/sdcard/DCIM\n  /sdcard/Movies  "
        )
        assertEquals(
            listOf("/sdcard/DCIM", "/sdcard/Pictures", "/sdcard/Movies"),
            dirs
        )
    }

    @Test
    fun parseDirsRejectsRelativeAndTraversal() {
        val dirs = EngineConfig.parseDirs("DCIM, ../etc, /sdcard/../data, /sdcard/DCIM")
        assertEquals(listOf("/sdcard/DCIM"), dirs)
    }

    @Test
    fun parseDirsIsCapped() {
        val text = (1..40).joinToString("\n") { "/sdcard/dir" + it }
        assertEquals(EngineConfig.MAX_SCAN_DIRS, EngineConfig.parseDirs(text).size)
    }

    @Test
    fun formatDirsIsOnePerLine() {
        assertEquals("/a\n/b", EngineConfig.formatDirs(listOf("/a", "/b")))
        assertEquals("", EngineConfig.formatDirs(emptyList()))
    }

    @Test
    fun fromDocumentFiltersBadDirs() {
        val config = EngineConfig.fromDocument(
            document("""{"scan":{"dirs":["/ok","relative","/a/../b",7,"/ok"]}}""")
        )
        assertEquals(listOf("/ok"), config.scanDirs)
    }
}
