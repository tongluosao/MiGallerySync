package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原生队列的展示模型：v1 引擎要退化成"不显示控制"，v2 才给出计数 / 速度 / 按钮权限。
 * 这些判断全在纯函数里，界面只是照抄结论。
 */
class NativeDownloadsTest {

    private fun item(
        dir: String,
        hash: String,
        state: String,
        bytes: Long = 0,
        size: Long = 100,
        attempts: Long = 0,
        reason: String = ""
    ) = NativeEngineStatus.Item(
        dir = dir,
        pathHash = hash,
        state = state,
        size = size,
        bytes = bytes,
        attempts = attempts,
        reason = reason,
        updatedAt = 1000
    )

    private fun downloadStatus(
        paused: Boolean = false,
        enabled: Boolean = true,
        dryRun: Boolean = false,
        items: List<NativeEngineStatus.Download.DownloadItem> = emptyList()
    ) = NativeEngineStatus.Download(
        enabled = enabled,
        dryRun = dryRun,
        paused = paused,
        concurrency = 2,
        speedBps = 2048,
        counters = NativeEngineStatus.Download.Counters(
            pending = 3,
            active = 1,
            planned = 2,
            done = 9,
            failed = 1,
            quarantined = 2,
            skipped = 4,
            conflicts = 1,
            bytesTotal = 10_000,
            bytesDone = 4_000,
            updatedAt = 2000
        ),
        items = items
    )

    private fun status(
        api: Int = 2,
        items: List<NativeEngineStatus.Item> = emptyList(),
        download: NativeEngineStatus.Download? = null,
        upload: NativeEngineStatus.Upload? = null
    ) = NativeEngineStatus(
        engine = "mgs-native",
        api = api,
        items = items,
        download = download,
        upload = upload
    )

    @Test
    fun nullStatusHasNoControls() {
        val view = NativeDownloads.of(null)
        assertFalse(view.available)
        assertFalse(view.supported)
        assertFalse(view.canPause)
        assertFalse(view.canResume)
        assertFalse(view.canRetry)
        assertFalse(view.canDownloadNow)
        assertTrue(view.download.empty)
        assertTrue(view.upload.empty)
    }

    @Test
    fun v1EngineIsSupportedButHasNoControl() {
        val view = NativeDownloads.of(status(api = 1, download = downloadStatus()))
        assertFalse(view.supported)
        assertFalse(view.available)
        assertFalse(view.canPause)
    }

    @Test
    fun v2DownloadCountersAndSpeed() {
        val view = NativeDownloads.of(status(download = downloadStatus()))
        assertTrue(view.supported)
        assertTrue(view.available)
        assertTrue(view.enabled)
        assertFalse(view.dryRun)
        assertFalse(view.paused)
        assertEquals(2048L, view.speedBps)
        assertEquals(1, view.download.running)
        assertEquals(5, view.download.queued)
        assertEquals(9, view.download.done)
        assertEquals(3, view.download.failed)
        assertEquals(1, view.download.conflicts)
        assertTrue(view.canPause)
        assertFalse(view.canResume)
        assertTrue(view.canRetry)
        assertTrue(view.canDownloadNow)
    }

    @Test
    fun pausedQueueSwapsPauseForResume() {
        val view = NativeDownloads.of(status(download = downloadStatus(paused = true)))
        assertFalse(view.canPause)
        assertTrue(view.canResume)
    }

    @Test
    fun disabledQueueHasNoControlsEvenOnV2() {
        val view = NativeDownloads.of(status(download = downloadStatus(enabled = false)))
        assertTrue(view.available)
        assertFalse(view.enabled)
        assertFalse(view.canPause)
        assertFalse(view.canRetry)
        assertFalse(view.canDownloadNow)
    }

    @Test
    fun downloadRowsPreferQueueSnapshotOverItems() {
        val view = NativeDownloads.of(
            status(
                items = listOf(
                    item("upload", "aa11", "uploading", bytes = 10),
                    item("download", "bb22", "done", bytes = 100)
                ),
                download = downloadStatus(
                    items = listOf(
                        NativeEngineStatus.Download.DownloadItem(
                            pathHash = "cc33",
                            state = "failed",
                            size = 500,
                            bytes = 0,
                            attempts = 3,
                            nextAt = 5000,
                            reason = "http_500",
                            updatedAt = 4000
                        )
                    )
                )
            )
        )
        // 下载车道用队列自己的快照（带 attempts / next_at），上传车道来自 items[]
        assertEquals(1, view.download.rows.size)
        assertEquals("cc33", view.download.rows[0].pathHash)
        assertEquals("failed", view.download.rows[0].state)
        assertEquals(3L, view.download.rows[0].attempts)
        assertEquals(1, view.upload.rows.size)
        assertEquals("aa11", view.upload.rows[0].pathHash)
        assertEquals("uploading", view.upload.rows[0].state)
    }

    @Test
    fun downloadRowsFallBackToItemsWhenQueueHasNoList() {
        val view = NativeDownloads.of(
            status(
                items = listOf(item("download", "bb22", "pending", bytes = 0)),
                download = downloadStatus(items = emptyList())
            )
        )
        assertEquals(1, view.download.rows.size)
        assertEquals("bb22", view.download.rows[0].pathHash)
        assertEquals("pending", view.download.rows[0].state)
    }

    @Test
    fun uploadCountsFallBackToQueueObject() {
        val status = status().copy(
            queue = NativeEngineStatus.Queue(pending = 2, uploading = 1, done = 7, failed = 1)
        )
        val view = NativeDownloads.of(status)
        assertEquals(1, view.upload.running)
        assertEquals(2, view.upload.queued)
        assertEquals(7, view.upload.done)
        assertEquals(1, view.upload.failed)
    }

    @Test
    fun reasonOnlyForMeaningfulValues() {
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "done", 1, 1, 0, "", 0)))
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "done", 1, 1, 0, null, 0)))
        assertEquals(
            "http_500",
            NativeDownloads.reasonOf(NativeDownloads.Row("aa", "failed", 0, 1, 3, "http_500", 0))
        )
    }

    @Test
    fun hintSeparatesOfflineFromOldEngineAndMissingQueue() {
        // 连不上引擎（探测失败）不能说成"引擎是旧版"——这是 F1 的误导文案根因
        assertEquals(NativeDownloads.Hint.OFFLINE, NativeDownloads.hint(null))
        assertEquals(NativeDownloads.Hint.OLD_ENGINE, NativeDownloads.hint(status(api = 1)))
        assertEquals(NativeDownloads.Hint.NO_QUEUE, NativeDownloads.hint(status()))
        assertEquals(
            NativeDownloads.Hint.READY,
            NativeDownloads.hint(status(download = downloadStatus()))
        )
        assertEquals(
            NativeDownloads.Hint.READY,
            NativeDownloads.hint(status(items = listOf(item("download", "aa11", "pending"))))
        )
    }

    @Test
    fun rowNameFallsBackToPathHashPrefix() {
        // v2.1：name 是 basename，直接显示；旧引擎没有 name 时回退 hash 前 8 位
        val named = NativeDownloads.Row("aa11bb22cc", "active", 40, 100, 0, "", 0, "IMG_20260101_120000.HEIC")
        assertEquals("IMG_20260101_120000.HEIC", named.displayName)
        // 空白名字比 hash 更没信息：按缺省处理
        val blank = NativeDownloads.Row("aa11bb22cc", "active", 40, 100, 0, "", 0, "  ")
        assertEquals("aa11bb22", blank.displayName)
        val legacy = NativeDownloads.Row("0123456789ab", "active", 40, 100, 0, "", 0)
        assertEquals("01234567", legacy.displayName)
        // items[] 里的 name 一路带进展示模型
        val view = NativeDownloads.of(
            NativeEngineStatus(
                engine = "mgs-native",
                api = 2,
                items = listOf(item("upload", "aa11bb22", "uploading").copy(name = "IMG_9.HEIC"))
            )
        )
        assertEquals("IMG_9.HEIC", view.upload.rows.single().displayName)
    }

    @Test
    fun rowFractionFromThisItemsOwnBytes() {
        val quarter = NativeDownloads.Row("x", "active", 50, 200, 0, null, 0)
        assertEquals(0.25, quarter.fraction!!.toDouble(), 0.001)
        assertEquals(25, quarter.percent)
        // 已完成/跳过直接算 1：引擎少报一个字节也不该让条停在 99%
        assertEquals(1.0, NativeDownloads.Row("x", "done", 199, 200, 0, null, 0).fraction!!.toDouble(), 0.001)
        assertEquals(1.0, NativeDownloads.Row("x", "skip", 0, 200, 0, null, 0).fraction!!.toDouble(), 0.001)
        // 没有可靠总量时不编 0，交给行里显示字节数
        assertNull(NativeDownloads.Row("x", "active", 50, null, 0, null, 0).fraction)
        assertNull(NativeDownloads.Row("x", "active", 50, 0, 0, null, 0).percent)
    }

    @Test
    fun uploadLaneUsesUploadObjectThenFallsBackToItems() {
        // v2.1 的 upload 对象优先：计数、字节、速度都来自它
        val withObject = NativeDownloads.of(
            status(
                items = listOf(item("upload", "aa11", "uploading", bytes = 10, size = 100)),
                upload = NativeEngineStatus.Upload(
                    running = 1,
                    queued = 2,
                    done = 3,
                    failed = 4,
                    skipped = 5,
                    bytesDone = 400,
                    bytesTotal = 1000,
                    speedBps = 2048
                )
            )
        )
        assertEquals(1, withObject.upload.running)
        assertEquals(2, withObject.upload.queued)
        assertEquals(3, withObject.upload.done)
        assertEquals(4, withObject.upload.failed)
        assertEquals(400L, withObject.upload.bytesDone)
        assertEquals(1000L, withObject.upload.bytesTotal)
        assertEquals(2048L, withObject.upload.speedBps)
        assertEquals(0.4, withObject.upload.fraction!!.toDouble(), 0.001)
        assertEquals(40, withObject.upload.percent)

        // 旧 v2 引擎只报 items[]：计数/字节从行里聚合，速度没有就是 0
        val legacy = NativeDownloads.of(
            status(
                items = listOf(
                    item("upload", "aa11", "uploading", bytes = 50, size = 100),
                    item("upload", "bb22", "pending", bytes = 0, size = 100)
                )
            )
        )
        assertEquals(1, legacy.upload.running)
        assertEquals(1, legacy.upload.queued)
        assertEquals(50L, legacy.upload.bytesDone)
        assertEquals(200L, legacy.upload.bytesTotal)
        assertEquals(0L, legacy.upload.speedBps)
        assertEquals(0.25, legacy.upload.fraction!!.toDouble(), 0.001)
    }

    @Test
    fun laneProgressFallsBackToCountsWithoutByteTotals() {
        val lane = NativeDownloads.LaneView(
            lane = NativeDownloads.Lane.DOWNLOAD,
            rows = emptyList(),
            running = 1,
            queued = 0,
            done = 3,
            failed = 0,
            conflicts = 0
        )
        assertEquals(4, lane.totalItems)
        assertTrue(lane.hasTotals)
        assertEquals(0.75, lane.fraction!!.toDouble(), 0.001)
        assertEquals(75, lane.percent)
        assertTrue(lane.busy)
        // 一条数据都没有：没有可靠进度，交给汇总卡画不确定态
        val idle = NativeDownloads.LaneView(NativeDownloads.Lane.UPLOAD, emptyList(), 0, 0, 0, 0, 0)
        assertNull(idle.fraction)
        assertFalse(idle.hasTotals)
        assertEquals(0, idle.percent)
    }

    @Test
    fun retryableOnlyOnDownloadLaneWithUsableHash() {
        assertTrue(
            NativeDownloads.retryable(
                NativeDownloads.Lane.DOWNLOAD,
                NativeDownloads.Row("01234567", "failed", 0, 1, 1, "x", 0)
            )
        )
        assertFalse(
            NativeDownloads.retryable(
                NativeDownloads.Lane.UPLOAD,
                NativeDownloads.Row("01234567", "failed", 0, 1, 1, "x", 0)
            )
        )
        assertFalse(
            NativeDownloads.retryable(
                NativeDownloads.Lane.DOWNLOAD,
                NativeDownloads.Row("abc", "failed", 0, 1, 1, "x", 0)
            )
        )
        assertFalse(
            NativeDownloads.retryable(
                NativeDownloads.Lane.DOWNLOAD,
                NativeDownloads.Row("01234567", "done", 1, 1, 1, "x", 0)
            )
        )
    }
}
