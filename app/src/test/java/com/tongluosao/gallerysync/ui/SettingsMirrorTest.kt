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

    @Test fun trashOnlyProcessesDeletesSinceOptIn() {
        val on = snapshot(trashSync = true)
        val enabled = SettingsMirror.merge(existing, on)
        val timestamp = (enabled["trash"] as Map<*, *>)["since_ms"] as Long
        assertTrue(timestamp > 0)
        val saved = SettingsMirror.merge(enabled, on)
        assertEquals(timestamp, (saved["trash"] as Map<*, *>)["since_ms"])
        val disabled = SettingsMirror.merge(saved, snapshot(trashSync = false))
        assertNull((disabled["trash"] as Map<*, *>)["since_ms"])
    }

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
        remoteRoot: String = ""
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
        backupEnabled = backupEnabled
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
                downloadConcurrency = 99,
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
        assertEquals(8, upload["concurrency"])
        // 下载并发与上传一致落到 config.json，引擎重新读取后才真正扩到 16 路
        assertEquals(16, (merged["download"] as Map<*, *>)["concurrency"])
        assertEquals(2L shl 30, upload["max_file_bytes"])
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
        val on = SettingsMirror.merge(document, snapshot(baseUrl = "https://dav.example", backupEnabled = true))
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
        // 引擎的 download.dry_run 默认 false，界面每次写这一节也固定落 false。
        val on = SettingsMirror.merge(existing, snapshot(autoDownload = true))
        assertEquals(true, (on["events"] as Map<*, *>)["auto_download"])
        val download = on["download"] as Map<*, *>
        assertEquals(true, download["enabled"])
        assertEquals(false, download["dry_run"])

        val off = SettingsMirror.merge(on, snapshot(autoDownload = false))
        assertEquals(false, (off["events"] as Map<*, *>)["auto_download"])
        assertEquals(false, (off["download"] as Map<*, *>)["enabled"])
        // 关闭主开关时 dry_run 也固定写 false，不留旧文档里的演练值
        assertEquals(false, (off["download"] as Map<*, *>)["dry_run"])
    }

    @Test
    fun closingAutoDownloadStillWritesDryRunOff() {
        val off = SettingsMirror.merge(existing, snapshot(autoDownload = false))
        assertEquals(false, (off["download"] as Map<*, *>)["dry_run"])
    }

    @Test
    fun legacyDryRunTrueIsNormalizedOffOnEveryMergedSection() {
        val legacy = linkedMapOf<String, Any?>(
            "download" to linkedMapOf<String, Any?>("dry_run" to true),
            "trash" to linkedMapOf<String, Any?>("dry_run" to true),
            "restore" to linkedMapOf<String, Any?>("dry_run" to true),
            "slim" to linkedMapOf<String, Any?>("dry_run" to true),
            "patch" to linkedMapOf<String, Any?>(
                "dry_run" to true,
                "text_dry_run" to true,
                "text" to linkedMapOf<String, Any?>("dry_run" to true, "enabled" to false)
            ),
            "probe" to linkedMapOf<String, Any?>("dry_run" to true, "a_max" to 7),
            "p31" to linkedMapOf<String, Any?>("dry_run" to true, "enabled" to true)
        )
        val merged = SettingsMirror.merge(legacy, snapshot())
        for (section in listOf("download", "trash", "restore", "slim", "patch", "probe", "p31")) {
            assertEquals(false, (merged[section] as Map<*, *>)["dry_run"])
        }
        val patch = merged["patch"] as Map<*, *>
        assertEquals(false, patch["text_dry_run"])
        assertEquals(false, (patch["text"] as Map<*, *>)["dry_run"])
        assertEquals(7, (merged["probe"] as Map<*, *>)["a_max"])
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
        assertEquals(false, slim["dry_run"])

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
    fun freshInstallStaysReadOnlyAfterSavingAValidServer() {
        val defaults = SettingsMirror.Snapshot()
        for (bad in listOf("", "http://", "ftp://localhost", "https://user:pass@host", "http://x:99999")) {
            assertNull(SettingsMirror.initialize(null, defaults.copy(baseUrl = bad)))
            val doc = SettingsMirror.merge(null, defaults.copy(baseUrl = bad))
            assertEquals("read_only", doc["mode"])
            assertFalse(SettingsMirror.bool(doc, "scan", "enabled"))
        }
        val config = defaults.copy(baseUrl = "http://127.0.0.1:18080")
        val doc = SettingsMirror.initialize(null, config)!!
        for (saved in listOf(doc, SettingsMirror.serverEdit(null, config),
                SettingsMirror.updateOptions(doc, config.copy(uploadConcurrency = 4)))) {
            assertEquals("read_only", saved["mode"])
            assertFalse(MediaBackupPolicy.enabled(saved))
            for (section in listOf("scan", "download", "slim", "patch", "probe", "p31", "p33", "restore")) {
                assertEquals(false, (saved[section] as Map<*, *>)["enabled"])
            }
            for (section in listOf("download", "trash", "slim", "patch", "probe", "p31", "p33", "restore")) {
                assertEquals(false, (saved[section] as Map<*, *>)["dry_run"])
            }
            assertEquals(false, (saved["patch"] as Map<*, *>)["text_dry_run"])
            assertEquals(false, (saved["restore"] as Map<*, *>)["preview_only"])
            assertEquals(false, (saved["slim"] as Map<*, *>)["upload_preview"])
            assertEquals(false, (saved["trash"] as Map<*, *>)["watch"])
            assertEquals(false, (saved["events"] as Map<*, *>)["auto_download"])
            assertTrue(SettingsMirror.bool(saved, "meta", "enabled"))
            assertTrue(SettingsMirror.bool(saved, "upload", "wifi_only"))
        }
        assertEquals(doc, SettingsMirror.initialize(doc, config))
        assertEquals(existing, SettingsMirror.initialize(existing, config))
        assertEquals("read_only", SettingsMirror.serverEdit(doc, defaults)["mode"])
    }

    @Test
    fun reopeningAnEnabledInstallationPreservesExplicitChoices() {
        val on = SettingsMirror.Snapshot(baseUrl = "https://dav.example", backupEnabled = true,
            autoDownload = true, trashSync = true, slimEnabled = true, previewOnly = true, uploadPreview = true)
        val saved = SettingsMirror.serverEdit(null, on)
        assertEquals(saved, SettingsMirror.initialize(saved, SettingsMirror.Snapshot()))
        val updated = SettingsMirror.updateOptions(saved, on.copy(previewOnly = null, wifiOnly = false))
        assertTrue(MediaBackupPolicy.enabled(updated))
        for (section in listOf("scan", "download", "slim")) {
            assertTrue(SettingsMirror.bool(updated, section, "enabled"))
        }
        assertTrue(SettingsMirror.bool(updated, "restore", "preview_only"))
        assertTrue(SettingsMirror.bool(updated, "slim", "upload_preview"))
        assertTrue(SettingsMirror.bool(updated, "trash", "watch"))
        assertTrue(SettingsMirror.bool(updated, "events", "auto_download"))
        assertFalse(SettingsMirror.bool(updated, "restore", "enabled"))
    }

    @Test
    fun activeRestoreIsProtectedAndStaleModesRecover() {
        for (mode in listOf("restore_dcim", "restore_test")) {
            val inactive = existing + ("mode" to mode)
            val active = inactive + ("restore" to mapOf("enabled" to true,
                "mode" to if (mode == "restore_dcim") "album" else "test", "allow_album" to true))
            for (enabled in listOf(false, true)) {
                val pref = snapshot(backupEnabled = enabled)
                val expected = if (enabled) "upload" else "read_only"
                assertEquals(active, SettingsMirror.initialize(active, pref))
                assertEquals(mode, SettingsMirror.merge(active, pref)["mode"])
                assertEquals(expected, SettingsMirror.merge(inactive, pref)["mode"])
                assertEquals(expected, SettingsMirror.initialize(inactive, pref)!!["mode"])
            }
        }
    }

    @Test
    fun changingServerInvalidatesPastChecksAndCredentials() {
        val doc = SettingsMirror.merge(existing, snapshot(baseUrl = "https://new.example"))
        assertEquals("", SettingsMirror.string(doc, "webdav", "pass"))
        assertEquals("", SettingsMirror.string(doc, "webdav", "user"))
        assertEquals(1L, (doc["upload"] as Map<*, *>)["recheck_id"])
        val reset = SettingsMirror.recheck(doc)
        assertEquals(2L, (reset["upload"] as Map<*, *>)["recheck_id"])
        assertEquals(false, (reset["upload"] as Map<*, *>)["overwrite"])
        assertEquals(doc["webdav"], reset["webdav"])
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

    @Test
    fun albumScopeWritesSameSanitizedListToScanAndSlim() {
        val document = linkedMapOf<String, Any?>(
            "version" to 1L,
            "scan" to linkedMapOf("enabled" to true, "custom_scan_key" to "keep"),
            "slim" to linkedMapOf("enabled" to true, "albums" to listOf("DCIM/Old"), "max_files" to 3),
            "unknown" to "keep-me"
        )
        val merged = SettingsMirror.mergeAlbumScope(
            document,
            listOf(" DCIM/Camera ", "Pictures/WeChat", "../evil", "DCIM/Camera", "")
        )
        val scan = merged["scan"] as Map<*, *>
        val slim = merged["slim"] as Map<*, *>
        assertEquals(listOf("DCIM/Camera", "Pictures/WeChat"), scan["albums"])
        assertEquals(listOf("DCIM/Camera", "Pictures/WeChat"), slim["albums"])
        // 同节里别的键与未知顶层键不能丢
        assertEquals(true, scan["enabled"])
        assertEquals("keep", scan["custom_scan_key"])
        assertEquals(true, slim["enabled"])
        assertEquals(3, slim["max_files"])
        assertEquals("keep-me", merged["unknown"])
        assertEquals(1L, merged["version"])

        // 明确清空 = 两份都写空数组（一个相册都不选），不是删键
        val cleared = SettingsMirror.mergeAlbumScope(document, emptyList())
        assertTrue(((cleared["scan"] as Map<*, *>)["albums"] as List<*>).isEmpty())
        assertTrue(((cleared["slim"] as Map<*, *>)["albums"] as List<*>).isEmpty())

        // 从无到有建文档也能写
        val created = SettingsMirror.mergeAlbumScope(null, listOf("DCIM/Camera"))
        assertEquals(listOf("DCIM/Camera"), (created["scan"] as Map<*, *>)["albums"])
        assertEquals(listOf("DCIM/Camera"), (created["slim"] as Map<*, *>)["albums"])
    }

    @Test
    fun ordinarySettingsMergePreservesAlbumSelection() {
        val document = linkedMapOf<String, Any?>(
            "scan" to linkedMapOf("albums" to listOf("DCIM/Camera"), "enabled" to true),
            "slim" to linkedMapOf("albums" to listOf("DCIM/Camera"), "enabled" to true)
        )
        val merged = SettingsMirror.merge(document, snapshot(backupEnabled = true, slimEnabled = true))
        assertEquals(listOf("DCIM/Camera"), (merged["scan"] as Map<*, *>)["albums"])
        assertEquals(listOf("DCIM/Camera"), (merged["slim"] as Map<*, *>)["albums"])
    }
}
