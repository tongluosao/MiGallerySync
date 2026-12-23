package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * STATUS-API v2：v1 的报文必须继续可用（字段只增不减），v2 多出来的
 * items / download / p1a / p1c 要被读出来，不认识的版本号才拒绝。
 */
class NativeStatusParserV2Test {

    private fun status(json: String): NativeEngineStatus {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应解析成功，实际 $parsed", parsed is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        return (parsed as NativeStatusParse.Ok<NativeEngineStatus>).value
    }

    private fun rejection(json: String): NativeStatusRejection {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应被拒绝，实际 $parsed", parsed is NativeStatusParse.Rejected)
        return (parsed as NativeStatusParse.Rejected).reason
    }

    @Test
    fun v1ReportStaysUsable() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":1,"pid":7,"mode":"upload",
             "queue":{"pending":1,"done":2}}
            """.trimIndent()
        )
        assertEquals(1, parsed.api)
        assertEquals(7, parsed.pid)
        assertEquals(1L, parsed.queue?.pending)
        // v2 字段全部缺失：空列表 / null，而不是报错
        assertTrue(parsed.items.isEmpty())
        assertNull(parsed.download)
        assertNull(parsed.p1a)
        assertNull(parsed.p1c)
    }

    @Test
    fun v2ParsesItemsBothDirections() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "items":[
               {"dir":"upload","path_hash":"aa11","state":"uploading","size":100,"bytes":40,
                "attempts":0,"reason":"","updated_at":1765000100},
               {"dir":"download","path_hash":"bb22","state":"failed","size":200,"bytes":0,
                "attempts":3,"reason":"http_500","updated_at":1765000200}
             ]}
            """.trimIndent()
        )
        assertEquals(2, parsed.api)
        assertEquals(2, parsed.items.size)
        val upload = parsed.items[0]
        assertEquals("upload", upload.dir)
        assertEquals("aa11", upload.pathHash)
        assertEquals("uploading", upload.state)
        assertEquals(100L, upload.size)
        assertEquals(40L, upload.bytes)
        assertEquals(0L, upload.attempts)
        assertEquals("", upload.reason)
        val download = parsed.items[1]
        assertEquals("download", download.dir)
        assertEquals("failed", download.state)
        assertEquals(3L, download.attempts)
        assertEquals("http_500", download.reason)
        assertEquals(1765000200L, download.updatedAt)
    }

    @Test
    fun v2ParsesDownloadObject() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "download":{"enabled":true,"dry_run":false,"paused":true,"concurrency":2,
               "speed_bps":1048576,
               "counters":{"pending":3,"active":1,"planned":2,"done":9,"failed":1,
                           "quarantined":1,"skipped":4,"conflicts":2,
                           "bytes_total":1000,"bytes_done":400,"updated_at":1765000300},
               "items":[{"path_hash":"cc33","state":"active","size":500,"bytes":100,
                         "attempts":1,"next_at":1765000400,"reason":"","updated_at":1765000350}]}}
            """.trimIndent()
        )
        val download = parsed.download
        assertEquals(true, download?.enabled)
        assertEquals(false, download?.dryRun)
        assertEquals(true, download?.paused)
        assertEquals(2L, download?.concurrency)
        assertEquals(1048576L, download?.speedBps)
        assertEquals(3L, download?.counters?.pending)
        assertEquals(1L, download?.counters?.active)
        assertEquals(2L, download?.counters?.planned)
        assertEquals(9L, download?.counters?.done)
        assertEquals(1L, download?.counters?.failed)
        assertEquals(1L, download?.counters?.quarantined)
        assertEquals(4L, download?.counters?.skipped)
        assertEquals(2L, download?.counters?.conflicts)
        assertEquals(1000L, download?.counters?.bytesTotal)
        assertEquals(400L, download?.counters?.bytesDone)
        assertEquals(1, download?.items?.size)
        assertEquals("cc33", download?.items?.get(0)?.pathHash)
        assertEquals("active", download?.items?.get(0)?.state)
        assertEquals(1765000400L, download?.items?.get(0)?.nextAt)
    }

    @Test
    fun v2ParsesItemNamesAndUploadObject() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "items":[
               {"dir":"upload","path_hash":"aa11","name":"IMG_20260101_120000.HEIC",
                "state":"uploading","size":100,"bytes":40,"attempts":0,"reason":"","updated_at":1765000100},
               {"dir":"download","path_hash":"bb22","name":"/sdcard/DCIM/Camera/VID_1.mp4",
                "state":"active","size":200,"bytes":50,"attempts":1,"reason":"","updated_at":1765000200},
               {"dir":"download","path_hash":"cc33","state":"pending","size":300,"bytes":0,
                "attempts":0,"reason":"","updated_at":1765000300}
             ],
             "upload":{"running":1,"queued":2,"done":3,"failed":4,"skipped":5,
                       "bytes_done":400,"bytes_total":1000,"speed_bps":2048},
             "download":{"enabled":true,
               "items":[{"path_hash":"dd44","name":"P2.jpg","state":"done","size":10,"bytes":10}]}}
            """.trimIndent()
        )
        assertEquals("IMG_20260101_120000.HEIC", parsed.items[0].name)
        // 协议只给 basename；引擎万一带上了目录，解析层也只剩最后一段（路径不进 UI）
        assertEquals("VID_1.mp4", parsed.items[1].name)
        // 旧 v2.0 引擎没有 name：null，展示层回退 hash 前 8 位
        assertNull(parsed.items[2].name)
        assertEquals("P2.jpg", parsed.download?.items?.single()?.name)
        val upload = parsed.upload
        assertEquals(1L, upload?.running)
        assertEquals(2L, upload?.queued)
        assertEquals(3L, upload?.done)
        assertEquals(4L, upload?.failed)
        assertEquals(5L, upload?.skipped)
        assertEquals(400L, upload?.bytesDone)
        assertEquals(1000L, upload?.bytesTotal)
        assertEquals(2048L, upload?.speedBps)
    }

    @Test
    fun v2WithoutUploadObjectLeavesItNull() {
        // 旧 v2.0 引擎只报 items[]：upload 缺失必须是 null（"没上报"≠"0 个任务"）
        assertNull(status("""{"engine":"mgs-native","api":2}""").upload)
        assertNull(status("""{"engine":"mgs-native","api":2,"upload":null}""").upload)
        // 段里只报了计数（引擎刚起）：字节/速度缺失保持 null，不补 0
        val partial = status("""{"engine":"mgs-native","api":2,"upload":{"running":1}}""")
        assertEquals(1L, partial.upload?.running)
        assertNull(partial.upload?.bytesDone)
        assertNull(partial.upload?.bytesTotal)
        assertNull(partial.upload?.speedBps)
    }

    @Test
    fun v2ParsesP1aWithHooksInstalled() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "p1a":{"enabled":true,"dry_run":true,"watch_ok":true,"hooks_active":true,
               "hooks_installed":2,"version_ok":true,"events":41,"suppressed":3,
               "wal_events":12,"queries":9,"callback_calls":[7,11],"last_event_at":1765000500,
               "local_flag0_count":13461,"last_source":"wal","last_reason":"count_changed",
               "snapshot_ok":true,"off_reason":""}}
            """.trimIndent()
        )
        val p1a = parsed.p1a
        assertEquals(true, p1a?.enabled)
        assertEquals(true, p1a?.dryRun)
        assertEquals(true, p1a?.watchOk)
        assertEquals(true, p1a?.hooksActive)
        assertEquals(2L, p1a?.hooksInstalled)
        assertEquals(true, p1a?.versionOk)
        assertEquals(41L, p1a?.events)
        assertEquals(3L, p1a?.suppressed)
        assertEquals(12L, p1a?.walEvents)
        assertEquals(9L, p1a?.queries)
        assertEquals(listOf(7L, 11L), p1a?.callbackCalls)
        assertEquals(1765000500L, p1a?.lastEventAt)
        assertEquals(13461L, p1a?.localFlag0Count)
        assertEquals("wal", p1a?.lastSource)
        assertEquals("count_changed", p1a?.lastReason)
        assertEquals(true, p1a?.snapshotOk)
        assertEquals("", p1a?.offReason)
    }

    @Test
    fun v2ParsesP1c() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "p1c":{"enabled":true,"dry_run":true,"watch_ok":true,"schema_ok":true,
               "observed":5,"planned":2,"skipped_local_only":1,"skipped_no_remote":1,
               "skipped_local_present":1,"uncertain":0,"duplicates":0,"queries":3,
               "last_event_at":1765000600,"last_action":"plan_remote_move",
               "last_reason":"","snapshot_ok":true,"off_reason":"dry_run"}}
            """.trimIndent()
        )
        val p1c = parsed.p1c
        assertEquals(true, p1c?.enabled)
        assertEquals(true, p1c?.dryRun)
        assertEquals(true, p1c?.watchOk)
        assertEquals(true, p1c?.schemaOk)
        assertEquals(5L, p1c?.observed)
        assertEquals(2L, p1c?.planned)
        assertEquals(1L, p1c?.skippedLocalOnly)
        assertEquals(1L, p1c?.skippedNoRemote)
        assertEquals(1L, p1c?.skippedLocalPresent)
        assertEquals(3L, p1c?.queries)
        assertEquals("plan_remote_move", p1c?.lastAction)
        assertEquals("dry_run", p1c?.offReason)
    }

    @Test
    fun v2ParsesSlimObject() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "slim":{"enabled":true,"dry_run":false,"state":"done","scanned":12,
               "candidates":5,"planned":0,"slimmed":3,"skipped":2,"failed":1,"restored":1,
               "bytes_before":31457280,"bytes_after":6291456,"reclaimed":25165824,
               "updated_at":1765000500,"err":"",
               "items":[{"path_hash":"d41d8cd9","state":"SLIMMED","orig_size":10485760,
                         "preview_size":262144,"saved":10223616,"reason":"",
                         "updated_at":1765000600}]}}
            """.trimIndent()
        )
        val slim = parsed.slim
        assertTrue("应读出 slim 段", slim != null)
        assertEquals(true, slim?.enabled)
        assertEquals(false, slim?.dryRun)
        assertEquals("done", slim?.state)
        assertEquals(12L, slim?.scanned)
        assertEquals(5L, slim?.candidates)
        assertEquals(0L, slim?.planned)
        assertEquals(3L, slim?.slimmed)
        assertEquals(2L, slim?.skipped)
        assertEquals(1L, slim?.failed)
        assertEquals(1L, slim?.restored)
        assertEquals(31457280L, slim?.bytesBefore)
        assertEquals(6291456L, slim?.bytesAfter)
        assertEquals(25165824L, slim?.reclaimed)
        assertEquals(1765000500L, slim?.updatedAt)
        assertEquals("", slim?.error)
        val item = slim?.items?.single()
        assertEquals("d41d8cd9", item?.pathHash)
        assertEquals("SLIMMED", item?.state)
        assertEquals(10485760L, item?.origSize)
        assertEquals(262144L, item?.previewSize)
        assertEquals(10223616L, item?.saved)
        assertEquals("", item?.reason)
        assertEquals(1765000600L, item?.updatedAt)
    }

    @Test
    fun v2WithoutSlimObjectLeavesItNull() {
        // 旧引擎没有这个段；显式 null 也不能当成"已关闭的 slim"
        assertNull(status("""{"engine":"mgs-native","api":2}""").slim)
        assertNull(status("""{"engine":"mgs-native","api":2,"slim":null}""").slim)
        // 段里只报了开关（引擎刚启、还没跑过）：其余计数缺失为 null，不补 0
        val partial = status("""{"engine":"mgs-native","api":2,"slim":{"enabled":false}}""")
        assertEquals(false, partial.slim?.enabled)
        assertNull(partial.slim?.slimmed)
        assertNull(partial.slim?.reclaimed)
        assertTrue(partial.slim?.items?.isEmpty() == true)
    }

    @Test
    fun unknownApiVersionsAreRejected() {
        assertEquals(
            NativeStatusRejection.API_MISMATCH,
            rejection("""{"engine":"mgs-native","api":3}""")
        )
        assertEquals(
            NativeStatusRejection.API_MISMATCH,
            rejection("""{"engine":"mgs-native","api":0}""")
        )
        assertEquals(
            NativeStatusRejection.API_MISMATCH,
            rejection("""{"engine":"mgs-native"}""")
        )
    }

    @Test
    fun healthAcceptsBothVersions() {
        val health = NativeStatusParser.parseHealth("""{"engine":"mgs-native","api":2,"pid":9}""")
        assertTrue(health is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        val value = (health as NativeStatusParse.Ok<NativeHealth>).value
        assertEquals(2, value.api)
        assertEquals(9, value.pid)
    }

    @Test
    fun v2ParsesPostProcessingCountersAndThumbnailRel() {
        val parsed = status(
            """
            {"engine":"mgs-native","api":2,
             "items":[
               {"dir":"download","path_hash":"aa11","name":"IMG_1.JPG","state":"post_processing",
                "size":100,"bytes":100,"attempts":0,"reason":"","updated_at":1,
                "rel":"DCIM/Camera/IMG_1.JPG"},
               {"dir":"upload","path_hash":"bb22","name":"VID_1.MP4","state":"uploading",
                "size":200,"bytes":50,"rel":"DCIM/Camera/VID_1.MP4"}
             ],
             "download":{"enabled":true,
               "counters":{"post_processing":2,"done":1,"skipped":1},
               "items":[{"path_hash":"cc33","state":"post_processing",
                         "size":10,"bytes":10,"rel":"DCIM/Camera/CC.jpg"}]},
             "upload":{"running":1,"post_processing":3}}
            """.trimIndent()
        )
        // rel 只给本地缩略图解码用：解析层原样保留，不做 basename
        assertEquals("DCIM/Camera/IMG_1.JPG", parsed.items[0].rel)
        assertEquals("post_processing", parsed.items[0].state)
        assertEquals("DCIM/Camera/VID_1.MP4", parsed.items[1].rel)
        assertEquals("DCIM/Camera/CC.jpg", parsed.download?.items?.single()?.rel)
        assertEquals(2L, parsed.download?.counters?.postProcessing)
        assertEquals(3L, parsed.upload?.postProcessing)
        // 缺省（旧引擎）：rel 保持 null，post_processing 保持 null 而不是 0
        val legacy = status("""{"engine":"mgs-native","api":2,"upload":{"running":1}}""")
        assertNull(legacy.upload?.postProcessing)
        assertNull(legacy.items.firstOrNull())
    }
}
