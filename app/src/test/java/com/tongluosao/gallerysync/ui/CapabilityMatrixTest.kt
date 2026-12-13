package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 能力矩阵：只从 /status 推导，配置写了但引擎没起来仍旧是"不可用"。
 * 演练（dry-run）必须是独立状态：与"关闭"和"可用"都不一样。
 */
class CapabilityMatrixTest {

    private fun row(rows: List<CapabilityMatrix.Row>, key: CapabilityMatrix.Key) =
        rows.first { it.key == key }

    private fun status(
        api: Int = 2,
        download: NativeEngineStatus.Download? = null,
        p1a: NativeEngineStatus.P1a? = null,
        p1c: NativeEngineStatus.P1c? = null,
        restore: NativeEngineStatus.Restore? = null,
        queue: NativeEngineStatus.Queue? = null,
        patch: NativeEngineStatus.Patch? = null,
        webdav: NativeEngineStatus.WebDav? = null
    ) = NativeEngineStatus(
        engine = "mgs-native",
        api = api,
        download = download,
        p1a = p1a,
        p1c = p1c,
        restore = restore,
        queue = queue,
        patch = patch,
        webdav = webdav
    )

    @Test
    fun absentEngineMakesEverythingUnavailable() {
        val rows = CapabilityMatrix.rows(null)
        assertEquals(CapabilityMatrix.Key.entries.size, rows.size)
        assertTrue(rows.all { it.state == CapabilityMatrix.State.UNAVAILABLE })
    }

    @Test
    fun fullStatusMapsEachCapability() {
        val rows = CapabilityMatrix.rows(
            status(
                download = NativeEngineStatus.Download(
                    enabled = true,
                    dryRun = true,
                    paused = false,
                    counters = NativeEngineStatus.Download.Counters(pending = 2, active = 1, done = 3)
                ),
                p1a = NativeEngineStatus.P1a(
                    enabled = true,
                    dryRun = true,
                    hooksInstalled = 2,
                    events = 9
                ),
                p1c = NativeEngineStatus.P1c(enabled = true, dryRun = false, observed = 4, planned = 1),
                restore = NativeEngineStatus.Restore(dryRun = false, count = 5),
                queue = NativeEngineStatus.Queue(pending = 1, done = 8),
                patch = NativeEngineStatus.Patch(syncedCount = 42),
                webdav = NativeEngineStatus.WebDav(reachable = true)
            )
        )
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.STATUS_API).state)
        assertEquals("api=2", row(rows, CapabilityMatrix.Key.STATUS_API).detail)
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.CONTROL).state)
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.UPLOAD).state)
        assertEquals("pending=1 done=8", row(rows, CapabilityMatrix.Key.UPLOAD).detail)
        assertEquals(CapabilityMatrix.State.DRY_RUN, row(rows, CapabilityMatrix.Key.DOWNLOAD).state)
        assertEquals(
            "pending=2 active=1 done=3",
            row(rows, CapabilityMatrix.Key.DOWNLOAD).detail
        )
        assertEquals(CapabilityMatrix.State.DRY_RUN, row(rows, CapabilityMatrix.Key.P1A).state)
        assertEquals("hooks=2 events=9", row(rows, CapabilityMatrix.Key.P1A).detail)
        // P1c 有真搬运器：trash.dry_run=false 时远端文件真的会被 MOVE 进回收站
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.P1C).state)
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.RESTORE).state)
        assertEquals(CapabilityMatrix.State.READY, row(rows, CapabilityMatrix.Key.PATCH).state)
        assertEquals(CapabilityMatrix.State.ON, row(rows, CapabilityMatrix.Key.WEBDAV).state)
    }

    @Test
    fun disabledDownloadLeavesControlOff() {
        val rows = CapabilityMatrix.rows(
            status(download = NativeEngineStatus.Download(enabled = false, dryRun = true))
        )
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.DOWNLOAD).state)
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.CONTROL).state)
    }

    @Test
    fun v1EngineHasNoControlPlane() {
        val rows = CapabilityMatrix.rows(status(api = 1))
        assertEquals(CapabilityMatrix.State.READY, row(rows, CapabilityMatrix.Key.STATUS_API).state)
        assertEquals(CapabilityMatrix.State.UNAVAILABLE, row(rows, CapabilityMatrix.Key.CONTROL).state)
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.DOWNLOAD).state)
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.P1A).state)
    }

    @Test
    fun p1aOffReasonIsVisible() {
        val rows = CapabilityMatrix.rows(
            status(
                p1a = NativeEngineStatus.P1a(
                    enabled = false,
                    hooksInstalled = 0,
                    events = 0,
                    offReason = "hooks_absent"
                )
            )
        )
        val p1a = row(rows, CapabilityMatrix.Key.P1A)
        assertEquals(CapabilityMatrix.State.OFF, p1a.state)
        assertTrue(p1a.detail.orEmpty().contains("off=hooks_absent"))
    }

    @Test
    fun pausedDownloadIsMarkedInControlDetail() {
        val rows = CapabilityMatrix.rows(
            status(download = NativeEngineStatus.Download(enabled = true, paused = true))
        )
        assertEquals("paused", row(rows, CapabilityMatrix.Key.CONTROL).detail)
    }

    @Test
    fun webdavUnreachableIsFailure() {
        val rows = CapabilityMatrix.rows(
            status(webdav = NativeEngineStatus.WebDav(reachable = false, lastError = "timeout"))
        )
        val webdav = row(rows, CapabilityMatrix.Key.WEBDAV)
        assertEquals(CapabilityMatrix.State.FAILED, webdav.state)
        assertEquals("timeout", webdav.detail)
    }

    @Test
    fun trashDryRunStaysInDryRunState() {
        // 开关开了但演练没关：只写计划不搬文件，必须显示成"演练"而不是"可用"
        val rows = CapabilityMatrix.rows(
            status(p1c = NativeEngineStatus.P1c(enabled = true, dryRun = true, observed = 2))
        )
        assertEquals(CapabilityMatrix.State.DRY_RUN, row(rows, CapabilityMatrix.Key.P1C).state)
    }

    @Test
    fun trashDisabledIsOffEvenWithoutDryRunField() {
        val rows = CapabilityMatrix.rows(status(p1c = NativeEngineStatus.P1c(enabled = false)))
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.P1C).state)
    }

    @Test
    fun noRestoreSectionMeansOff() {
        val rows = CapabilityMatrix.rows(status())
        assertNull(row(rows, CapabilityMatrix.Key.RESTORE).detail)
        assertEquals(CapabilityMatrix.State.OFF, row(rows, CapabilityMatrix.Key.RESTORE).state)
    }
}
