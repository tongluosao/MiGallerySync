package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeJson
import com.tongluosao.gallerysync.core.NativeJsonWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * config.json 映射规则的纯单测。
 *
 * <p>这是 OS4 上"设置到底有没有生效"的唯一证据：界面写的就是这几个键，引擎只认这几个键。
 * 三条铁律（不删未知键、空值不覆盖、不碰恢复模式）各有一组用例。
 */
class SettingsMirrorTest {

    private val existing: Map<String, Any?> = linkedMapOf(
        "version" to 1L,
        "mode" to "read_only",
        "webdav" to linkedMapOf("url" to "https://dav.example.com", "root" to "/migallery", "user" to "u", "pass" to "p"),
        "upload" to linkedMapOf("concurrency" to 2, "max_files_per_run" to 50, "overwrite" to false),
        "slim" to linkedMapOf("dry_run" to false, "preview_max_edge" to 2560),
        "patch" to linkedMapOf("text_rules" to listOf("a"), "probe_limit" to 5),
        "probe" to linkedMapOf("a_max" to 9),
        "p31" to linkedMapOf("enabled" to false),
        "unknown_future_key" to "keep-me"
    )

    private fun snapshot(
        baseUrl: String = "",
        backupEnabled: Boolean = false,
        autoDownload: Boolean = false,
        trashSync: Boolean = false,
        previewOnly: Boolean = false,
        slimEnabled: Boolean = false,
        uploadPreview: Boolean? = null,
        remoteRoot: String = "",
        downloadDryRun: Boolean? = null
    ) = SettingsMirror.Snapshot(
        baseUrl = baseUrl,
        username = "",
        password = "",
        remoteRoot = remoteRoot,
        wifiOnly = true,
        uploadConcurrency = 2,
        maxUploadBytes = 0L,
        autoDownload = autoDownload,
        trashSync = trashSync,
        previewOnly = previewOnly,
        slimEnabled = slimEnabled,
        uploadPreview = uploadPreview,
        backupEnabled = backupEnabled,
        downloadDryRun = downloadDryRun
    )

    @Test
    fun mergeNeverDropsUnknownKeys() {
        val merged = SettingsMirror.merge(existing, snapshot(baseUrl = "https://new.example.com"))
        // P2.5 的 text_rules、P2.6 的 a_max、t4 正在加的 p31、以及未来未知键都必须原样带出去
        assertEquals(listOf("a"), (merged["patch"] as Map<*, *>)["text_rules"])
        assertEquals(5, (merged["patch"] as Map<*, *>)["probe_limit"])
        assertEquals(9, (merged["probe"] as Map<*, *>)["a_max"])
        assertEquals(false, (merged["p31"] as Map<*, *>)["enabled"])
        assertEquals("keep-me", merged["unknown_future_key"])
        assertEquals(1L, merged["version"])
    }

    @Test
    fun emptyFieldsDoNotWipeConfiguredValues() {
        // 界面上没填 / 没加载出来时不能把引擎里已配好的账号抹成空串
        val merged = SettingsMirror.merge(existing, snapshot(baseUrl = "", remoteRoot = ""))
        val webdav = merged["webdav"] as Map<*, *>
        assertEquals("https://dav.example.com", webdav["url"])
        assertEquals("u", webdav["user"])
        assertEquals("p", webdav["pass"])
        assertEquals("/migallery", webdav["root"])
    }

    @Test
    fun filledFieldsAreWrittenAndRootIsNormalized() {
        val merged = SettingsMirror.merge(
            existing,
            SettingsMirror.Snapshot(
                baseUrl = "https://new.example.com",
                username = "alice",
                password = "s3cret",
                remoteRoot = "backup/photos/",
                wifiOnly = false,
                uploadConcurrency = 9,
                maxUploadBytes = 2L shl 30,
                autoDownload = true,
                trashSync = true,
                previewOnly = true,
                slimEnabled = true,
                backupEnabled = true
            )
        )
        val webdav = merged["webdav"] as Map<*, *>
        assertEquals("https://new.example.com", webdav["url"])
        assertEquals("alice", webdav["user"])
        assertEquals("s3cret", webdav["pass"])
        // 少了前导斜杠 / 多了尾斜杠都会让远端路径拼错
        assertEquals("/backup/photos", webdav["root"])
        val upload = merged["upload"] as Map<*, *>
        assertEquals(false, upload["wifi_only"])
        assertEquals(4, upload["concurrency"])
        assertEquals(2L shl 30, upload["max_bytes_per_run"])
        assertEquals(50, upload["max_files_per_run"])
        assertEquals(false, upload["overwrite"])
        assertEquals(true, (merged["events"] as Map<*, *>)["auto_download"])
        assertEquals(true, (merged["trash"] as Map<*, *>)["watch"])
        assertEquals(true, (merged["restore"] as Map<*, *>)["preview_only"])
        // slim 已有 dry_run=false 要保住：否则用户关掉的演练会被悄悄打开
        assertEquals(false, (merged["slim"] as Map<*, *>)["dry_run"])
        assertEquals(true, (merged["slim"] as Map<*, *>)["enabled"])
    }

    @Test
    fun uploadPreviewIsMirroredIntoTheSlimSection() {
        // 云端同步保存高清预览图：界面开关 → slim.upload_preview（引擎读的是这一份）
        val merged = SettingsMirror.merge(existing, snapshot(uploadPreview = true))
        val slim = merged["slim"] as Map<*, *>
        assertEquals(true, slim["upload_preview"])
        // 同一节里引擎自己的键必须原样带出去：关掉的演练不能被界面悄悄打开
        assertEquals(false, slim["dry_run"])
        assertEquals(2560, slim["preview_max_edge"])

        val off = SettingsMirror.merge(existing, snapshot(slimEnabled = true, uploadPreview = false))
        assertEquals(false, (off["slim"] as Map<*, *>)["upload_preview"])
        // 关掉云端预览图不等于关掉空间优化本身：两个键各写各的
        assertEquals(true, (off["slim"] as Map<*, *>)["enabled"])
    }

    @Test
    fun nullUploadPreviewLeavesTheEngineValueAlone() {
        // 写别的设置时不能顺手把云端预览图开关抹成默认值：传 null 就是"别动它"
        val document = linkedMapOf<String, Any?>(
            "slim" to linkedMapOf<String, Any?>("upload_preview" to false, "dry_run" to false)
        )
        val merged = SettingsMirror.merge(document, snapshot(slimEnabled = true))
        val slim = merged["slim"] as Map<*, *>
        assertEquals(false, slim["upload_preview"])
        assertEquals(true, slim["enabled"])
        assertEquals(false, slim["dry_run"])

        // 文档里本来没有这个键时，也不该凭空长出来
        val fresh = SettingsMirror.merge(null, snapshot(slimEnabled = true))
        assertFalse((fresh["slim"] as Map<*, *>).containsKey("upload_preview"))
    }

    @Test
    fun backupSwitchTurnsScanningOnWithIt() {
        // H4：主开关开着但 scan.enabled 没写 → 引擎根本不扫相册，
        // 界面看着在备份，实际一个文件都不会进上传队列。
        val document = linkedMapOf<String, Any?>(
            "scan" to linkedMapOf<String, Any?>(
                "dirs" to listOf("/sdcard/DCIM"),
                "max_new_files" to 50
            )
        )
        val on = SettingsMirror.merge(document, snapshot(backupEnabled = true))
        val scan = on["scan"] as Map<*, *>
        assertEquals(true, scan["enabled"])
        // 同一节里人配的扫描根与上限原样保留
        assertEquals(listOf("/sdcard/DCIM"), scan["dirs"])
        assertEquals(50, scan["max_new_files"])

        val off = SettingsMirror.merge(on, snapshot(backupEnabled = false))
        assertEquals(false, (off["scan"] as Map<*, *>)["enabled"])
        assertEquals(listOf("/sdcard/DCIM"), (off["scan"] as Map<*, *>)["dirs"])
    }

    @Test
    fun autoDownloadAlsoStartsTheDownloadQueueWithoutDryRun() {
        // 事件只说明"有人想下载"，真正下字节要 P1b 的 download.enabled；
        // 而引擎的 download.dry_run 默认 true，不显式写 false 就只在记账。
        val on = SettingsMirror.merge(existing, snapshot(autoDownload = true))
        assertEquals(true, (on["events"] as Map<*, *>)["auto_download"])
        val download = on["download"] as Map<*, *>
        assertEquals(true, download["enabled"])
        assertEquals(false, download["dry_run"])

        val off = SettingsMirror.merge(on, snapshot(autoDownload = false))
        assertEquals(false, (off["events"] as Map<*, *>)["auto_download"])
        assertEquals(false, (off["download"] as Map<*, *>)["enabled"])
        // 关闭主开关时不动演练键：下次打开还按当时的显式选择走
        assertEquals(false, (off["download"] as Map<*, *>)["dry_run"])
    }

    @Test
    fun closingAutoDownloadDoesNotInventADryRunKey() {
        val off = SettingsMirror.merge(existing, snapshot(autoDownload = false))
        assertFalse((off["download"] as Map<*, *>).containsKey("dry_run"))
    }

    @Test
    fun explicitAdvancedDryRunIsRespected() {
        // 高级设置里显式开着演练的机器：首页开关不许把它改成真写
        val merged = SettingsMirror.merge(
            existing,
            snapshot(autoDownload = true, downloadDryRun = true)
        )
        val download = merged["download"] as Map<*, *>
        assertEquals(true, download["enabled"])
        assertEquals(true, download["dry_run"])
    }

    @Test
    fun downloadLandsInAlbumByDefault() {
        // P1b 落点：原位写回 DCIM/Camera。缺键的文档（别的工具/旧版本写的）也要补上，
        // 否则改一个别的开关就可能让落点回到旧的镜像目录
        val merged = SettingsMirror.merge(existing, snapshot())
        assertEquals("album", (merged["download"] as Map<*, *>)["mode"])
        val on = SettingsMirror.merge(existing, snapshot(autoDownload = true))
        assertEquals(true, (on["download"] as Map<*, *>)["enabled"])
        assertEquals("album", (on["download"] as Map<*, *>)["mode"])
        // 空文档：新建也要显式写 album，而不是等引擎的缺省
        val fresh = SettingsMirror.merge(null, snapshot())
        assertEquals("album", (fresh["download"] as Map<*, *>)["mode"])
    }

    @Test
    fun explicitCustomDownloadModeIsKept() {
        // 用户手改过落点（mirror 等）时界面不许改回去：config.json 是他的资产
        val document = linkedMapOf<String, Any?>(
            "download" to linkedMapOf<String, Any?>("mode" to "mirror")
        )
        val merged = SettingsMirror.merge(document, snapshot(autoDownload = true))
        assertEquals("mirror", (merged["download"] as Map<*, *>)["mode"])
        // 空白值按缺省落 album：写一个空字符串等于让引擎读不到
        val blank = SettingsMirror.merge(
            linkedMapOf<String, Any?>("download" to linkedMapOf<String, Any?>("mode" to "  ")),
            snapshot()
        )
        assertEquals("album", (blank["download"] as Map<*, *>)["mode"])
        assertEquals("album", SettingsMirror.downloadMode(null))
        assertEquals("album", SettingsMirror.downloadMode(""))
        assertEquals("mirror", SettingsMirror.downloadMode("mirror"))
    }

    @Test
    fun trashSwitchWatchesAndReallyMoves() {
        val on = SettingsMirror.merge(existing, snapshot(trashSync = true))
        assertEquals(true, (on["trash"] as Map<*, *>)["watch"])
        // 打开回收站同步就是要真搬：trash.dry_run 默认 true，不写 false 只写计划
        assertEquals(false, (on["trash"] as Map<*, *>)["dry_run"])

        val off = SettingsMirror.merge(on, snapshot(trashSync = false))
        assertEquals(false, (off["trash"] as Map<*, *>)["watch"])
    }

    @Test
    fun testAlbumResidueIsCleanedFromSlimWhitelist() {
        val document = linkedMapOf<String, Any?>(
            "slim" to linkedMapOf<String, Any?>(
                "dry_run" to true,
                "albums" to listOf("DCIM/P28Real", "DCIM/Camera", "/sdcard/DCIM/P28Test", "DCIM/F4Test")
            )
        )
        val merged = SettingsMirror.merge(document, snapshot(slimEnabled = true))
        val slim = merged["slim"] as Map<*, *>
        assertEquals(listOf("DCIM/Camera"), slim["albums"])
        assertEquals(true, slim["dry_run"])

        // 只剩测试残留时清成空数组：引擎把空数组当成"整个根"
        val onlyResidue = linkedMapOf<String, Any?>(
            "slim" to linkedMapOf<String, Any?>("albums" to listOf("DCIM/P28Real"))
        )
        val emptied = SettingsMirror.merge(onlyResidue, snapshot(slimEnabled = true))
        assertEquals(emptyList<String>(), (emptied["slim"] as Map<*, *>)["albums"])

        // 文档里没有 albums 时不许凭空造一个键
        val fresh = SettingsMirror.merge(null, snapshot(slimEnabled = true))
        assertFalse((fresh["slim"] as Map<*, *>).containsKey("albums"))
    }

    @Test
    fun mergedSwitchesSurviveTheConfigJsonRoundTrip() {
        // 写出去的必须是引擎能原样读回来的那份 JSON：键名照 guard.cpp 的解析写
        val merged = SettingsMirror.merge(
            existing,
            snapshot(backupEnabled = true, autoDownload = true, trashSync = true, slimEnabled = true)
        )
        @Suppress("UNCHECKED_CAST")
        val back = NativeJson.read(NativeJsonWriter.encode(merged)) as Map<String, Any?>
        assertEquals("upload", back["mode"])
        assertEquals(true, (back["scan"] as Map<*, *>)["enabled"])
        assertEquals(true, (back["download"] as Map<*, *>)["enabled"])
        assertEquals(false, (back["download"] as Map<*, *>)["dry_run"])
        assertEquals(true, (back["trash"] as Map<*, *>)["watch"])
        assertEquals(false, (back["trash"] as Map<*, *>)["dry_run"])
    }

    @Test
    fun backupSwitchOnlyTouchesReadOnlyAndUploadModes() {
        assertEquals("upload", SettingsMirror.modeFor("read_only", true))
        assertEquals("read_only", SettingsMirror.modeFor("upload", false))
        assertEquals("upload", SettingsMirror.modeFor(null, true))
        assertNull("新建文档且关闭备份时不要凭空写 mode", SettingsMirror.modeFor(null, false))
        // 恢复演练是用户显式选的，开关不许覆盖
        assertNull(SettingsMirror.modeFor("restore_test", true))
        assertNull(SettingsMirror.modeFor("restore_dcim", false))
    }

    @Test
    fun mergeKeepsRestoreModeFromDocument() {
        val document = linkedMapOf<String, Any?>("mode" to "restore_test")
        val merged = SettingsMirror.merge(document, snapshot(backupEnabled = true))
        assertEquals("restore_test", merged["mode"])
    }

    @Test
    fun boolReadsBooleansNumbersAndStrings() {
        val document = mapOf(
            "restore" to mapOf("preview_only" to true),
            "trash" to mapOf("watch" to 1),
            "events" to mapOf("auto_download" to "true")
        )
        assertTrue(SettingsMirror.bool(document, "restore", "preview_only"))
        assertTrue(SettingsMirror.bool(document, "trash", "watch"))
        assertTrue(SettingsMirror.bool(document, "events", "auto_download"))
        assertFalse(SettingsMirror.bool(document, "slim", "enabled"))
        assertTrue(SettingsMirror.bool(document, "slim", "enabled", fallback = true))
        assertTrue(SettingsMirror.bool(null, "slim", "enabled", fallback = true))
    }

    @Test
    fun mergeBoolAndStringOnlyTouchTheirOwnKey() {
        val toggled = SettingsMirror.mergeBool(existing, SettingsMirror.SECTION_P31, "enabled", true)
        assertEquals(true, (toggled["p31"] as Map<*, *>)["enabled"])
        assertEquals(1L, toggled["version"])
        assertEquals("keep-me", toggled["unknown_future_key"])
        assertEquals(9, (toggled["probe"] as Map<*, *>)["a_max"])

        val created = SettingsMirror.mergeBool(null, SettingsMirror.SECTION_P33, "enabled", true)
        assertEquals(true, (created["p33"] as Map<*, *>)["enabled"])

        val text = SettingsMirror.mergeString(existing, SettingsMirror.SECTION_PATCH, "text", "自建云备份")
        assertEquals("自建云备份", SettingsMirror.string(text, SettingsMirror.SECTION_PATCH, "text"))
        assertNull(SettingsMirror.string(null, SettingsMirror.SECTION_PATCH, "text"))
    }

    @Test
    fun normalizeRootHandlesSlashes() {
        assertEquals("/", SettingsMirror.normalizeRoot(""))
        assertEquals("/", SettingsMirror.normalizeRoot("/"))
        assertEquals("/a/b", SettingsMirror.normalizeRoot("/a/b/"))
        assertEquals("/a/b", SettingsMirror.normalizeRoot("a/b"))
        assertEquals("/a", SettingsMirror.normalizeRoot("  /a  "))
    }
}
