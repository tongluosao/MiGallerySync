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

    @Test fun onlyFailedUploadsWithFullIdentifierOfferItemActions() {
        val row = NativeDownloads.Row("a".repeat(64), "failed", 0, 10, 1, null, null)
        val upload = NativeDownloads.Lane.UPLOAD
        assertTrue(NativeDownloads.canManageUpload(upload, row))
        assertEquals("DCIM/Other", row.copy(rel = "DCIM/Other/A.jpg").uploadFolder)
        assertNull(row.copy(rel = "/private/A.jpg").uploadFolder)
        assertNull(row.copy(rel = "../A.jpg").uploadFolder)
        assertFalse(NativeDownloads.canManageUpload(NativeDownloads.Lane.DOWNLOAD, row))
        assertFalse(NativeDownloads.canManageUpload(upload, row.copy(state = "uploading")))
        assertFalse(NativeDownloads.canManageUpload(upload, row.copy(pathHash = "abcd1234")))
    }

    @Test fun failedUploadsKeepSummaryIncompleteEvenWhenBytesAreDone() {
        val view = NativeDownloads.LaneView(
            NativeDownloads.Lane.UPLOAD, emptyList(), 0, 0, 2035, 2, 0, 100L, 100L
        )
        assertEquals(2037, view.totalItems)
        assertEquals(2, view.unresolved)
        assertEquals(99, view.percent)
        assertEquals(100, view.copy(failed = 0).percent)
    }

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
        // done + skipped：跳过项也算完成，否则总百分比会被跳过项拉低
        assertEquals(13, view.download.done)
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
        assertEquals(
            "destination_conflict",
            NativeDownloads.reasonOf(NativeDownloads.Row("aa", "conflict", 0, 1, 0, "destination_conflict", 0))
        )
        // 传输中/等待行上的旧 reason 是引擎未清掉的残留，不能刷成红字
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "active", 1, 2, 0, "transport", 0)))
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "uploading", 1, 2, 0, "server", 0)))
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "pending", 0, 2, 0, "io", 0)))
        assertNull(NativeDownloads.reasonOf(NativeDownloads.Row("aa", "post_processing", 2, 2, 0, "io", 0)))
    }

    @Test
    fun activeRowsHideQuarantinedAndOrderTransferringFirst() {
        val rows = listOf(
            NativeDownloads.Row("f1", "failed", 0, 100, 2, "io", 7),
            NativeDownloads.Row("q1", "quarantined", 0, 100, 3, "content_mismatch", 8),
            NativeDownloads.Row("p1", "pending", 0, 100, 0, "http_500", 6),
            NativeDownloads.Row("c1", "conflict", 0, 100, 1, "destination_conflict", 5),
            NativeDownloads.Row("a1", "active", 50, 100, 0, "transport", 1),
            NativeDownloads.Row("u1", "uploading", 50, 100, 0, "server", 2),
            NativeDownloads.Row("d1", "done", 100, 100, 0, null, 9),
            NativeDownloads.Row("x1", "post_processing", 100, 100, 0, null, 10),
            NativeDownloads.Row("s1", "skip", 0, 100, 0, null, 11)
        )
        val lane = NativeDownloads.LaneView(
            lane = NativeDownloads.Lane.DOWNLOAD,
            rows = rows,
            running = 2,
            queued = 2,
            done = 2,
            failed = 2,
            conflicts = 1
        )
        // 已隔离/完成/跳过/后处理中都不进传输列表；进行中的排最前，等待其次，失败/冲突最后
        assertEquals(
            listOf("a1", "u1", "p1", "f1", "c1"),
            lane.activeRows.map { it.pathHash }
        )
    }

    @Test
    fun waitingRowsPeekAndLazyLoadByPages() {
        val rows = (0 until 20).map { i ->
            if (i < 2) NativeDownloads.Row("a$i", "active", 1, 10, 0, null, i.toLong())
            else NativeDownloads.Row("p$i", "pending", 0, 10, 0, null, i.toLong())
        }
        // 首屏 2 路真实进行中 + 3 条等待；剩余靠滚动每次 8 条追加
        assertEquals(6, NativeDownloads.initialVisibleCount(rows))
        assertEquals(6, NativeDownloads.visibleCount(rows.size, 6, 0))
        assertEquals(14, NativeDownloads.visibleCount(rows.size, 6, 1))
        assertEquals(20, NativeDownloads.visibleCount(rows.size, 6, 2))
        assertEquals(20, NativeDownloads.visibleCount(rows.size, 6, 99))
        assertEquals(0, NativeDownloads.initialVisibleCount(emptyList()))
        // 行数少于初始露出数量时直接封顶，不越界
        assertEquals(2, NativeDownloads.visibleCount(2, 5, 0))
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
        val named = NativeDownloads.Row("aa11bb22cc", "active", 40, 100, 0, "", 0, "IMG_20010101_010101.HEIC")
        assertEquals("IMG_20010101_010101.HEIC", named.displayName)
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
        // 3 done + 5 skipped：跳过项在展示层计入已完成
        assertEquals(8, withObject.upload.done)
        assertEquals(4, withObject.upload.failed)
        assertEquals(400L, withObject.upload.bytesDone)
        assertEquals(1000L, withObject.upload.bytesTotal)
        assertEquals(2048L, withObject.upload.speedBps)
        // 条数口径：(3+5 done) / (1 running + 2 queued + 8 done + 4 failed) = 8/15
        assertEquals(8.0 / 15.0, withObject.upload.fraction!!.toDouble(), 0.001)
        assertEquals(53, withObject.upload.percent)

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
        // done 为 0 时条数口径 0，字节口径的 50/200 推动进度条。
        assertEquals(0.25, legacy.upload.fraction!!.toDouble(), 0.001)
    }

    @Test
    fun completedHistoryDrivesLaneProgressDespiteResettingBytes() {
        // 真实配置场景：队列有 10070 项、重启后 bytesDone 只有本次运行几 MB，
        // bytesTotal 仍是 15 GB；条数口径 4649/10070 应让进度条走出 0%。
        val lane = NativeDownloads.LaneView(
            lane = NativeDownloads.Lane.DOWNLOAD,
            rows = emptyList(),
            running = 0,
            queued = 5389,
            done = 4649,
            failed = 32,
            conflicts = 0,
            bytesDone = 54_000_000L,
            bytesTotal = 15_000_000_000L
        )
        assertEquals(4649f / 10070f, lane.fraction!!, 0.001f)
        assertEquals(46, lane.percent)
        // 字节传播得更远时取字节进度（当前项仍在传，条数尚未完成）。
        val moving = lane.copy(done = 0, queued = 1, failed = 0, bytesDone = 500, bytesTotal = 1000)
        assertEquals(0.5f, moving.fraction!!, 0.001f)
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

    @Test
    fun postProcessingRowsLeaveActiveListButStayInTotals() {
        val rows = listOf(
            NativeDownloads.Row("a1", "active", 50, 200, 0, null, 1),
            NativeDownloads.Row("b2", "post_processing", 180, 200, 0, null, 2),
            NativeDownloads.Row("c3", "done", 200, 200, 0, null, 3),
            NativeDownloads.Row("d4", "skip", 0, 200, 0, null, 4),
            NativeDownloads.Row("e5", "failed", 0, 200, 2, "io", 5)
        )
        val lane = NativeDownloads.LaneView(
            lane = NativeDownloads.Lane.DOWNLOAD,
            rows = rows,
            running = 1,
            queued = 0,
            done = 2,
            failed = 1,
            conflicts = 0,
            postProcessing = 1
        )
        // 活跃列表只留还在动的项：完成/跳过/后处理立刻摘掉，失败项留给人看原因
        assertEquals(listOf("a1", "e5"), lane.activeRows.map { it.pathHash })
        // 但总数仍包含后处理，百分比不能因此变小
        assertEquals(5, lane.totalItems)
        assertTrue(lane.busy)

        val post = rows[1]
        assertEquals(1.0, post.fraction!!.toDouble(), 0.001)
        assertEquals(100, post.percent)
        assertTrue(post.postProcessing)
        assertFalse(post.transferring)

        // 只剩后处理时汇总仍算忙，不能报“全部完成”
        val onlyPost = NativeDownloads.LaneView(
            lane = NativeDownloads.Lane.DOWNLOAD,
            rows = listOf(rows[1]),
            running = 0,
            queued = 0,
            done = 0,
            failed = 0,
            conflicts = 0,
            postProcessing = 1
        )
        assertTrue(onlyPost.busy)
        assertTrue(onlyPost.activeRows.isEmpty())
        assertEquals(1, onlyPost.totalItems)
    }

    @Test
    fun skippedRowsAreHiddenFromActiveListAndCountedAsDone() {
        val view = NativeDownloads.of(
            status(
                items = listOf(
                    item("upload", "aa11", "skip"),
                    item("upload", "bb22", "skipped"),
                    item("upload", "cc33", "uploading", bytes = 50)
                )
            )
        )
        assertEquals(listOf("cc33"), view.upload.activeRows.map { it.pathHash })
        assertEquals(2, view.upload.done)
        assertEquals(3, view.upload.totalItems)
    }

    @Test
    fun thumbnailPathJoinsRelToPrimaryStorageAndRejectsUnsafeShapes() {
        fun relOf(value: String?) = NativeDownloads.Row(
            pathHash = "aa11",
            state = "done",
            bytes = 1,
            size = 1,
            attempts = 0,
            reason = null,
            updatedAt = 0,
            name = "IMG_1.JPG",
            rel = value
        ).thumbnailPath
        assertEquals(
            "/storage/emulated/0/DCIM/Camera/IMG_1.JPG",
            relOf("DCIM/Camera/IMG_1.JPG")
        )
        assertNull(relOf(null))
        assertNull(relOf(""))
        assertNull(relOf("   "))
        assertNull(relOf("/DCIM/Camera/IMG_1.JPG"))
        assertNull(relOf("DCIM/Camera/"))
        assertNull(relOf("DCIM//Camera/IMG_1.JPG"))
        assertNull(relOf("DCIM/./IMG_1.JPG"))
        assertNull(relOf("DCIM/../IMG_1.JPG"))
        assertNull(relOf("DCIM\\Camera\\IMG_1.JPG"))
        assertNull(relOf("DCIM/Camera/IMG\u0001.JPG"))
        // 超过 512 字节的路径直接丢弃，避免异常长的状态字段进解码器
        assertNull(relOf("DCIM/" + "a".repeat(510)))
        assertEquals("/storage/emulated/0/DCIM/Camera/IMG_1.JPG", relOf("DCIM/Camera/IMG_1.JPG"))
    }

    @Test
    fun mediaKindsFollowExtension() {
        fun row(name: String) = NativeDownloads.Row(
            "aa11", "done", 1, 1, 0, null, 0, name, "DCIM/Camera/$name"
        )
        assertTrue(row("VID_1.MP4").video)
        assertTrue(row("VID_2.mov").video)
        assertFalse(row("VID_1.MP4").image)
        assertTrue(row("IMG_1.JPG").image)
        assertTrue(row("IMG_2.heic").image)
        assertFalse(row("IMG_1.JPG").video)
        assertFalse(row("notes.txt").video)
        assertFalse(row("notes.txt").image)
        assertEquals("/storage/emulated/0/DCIM/Camera/VID_1.MP4", row("VID_1.MP4").thumbnailPath)
    }
}
