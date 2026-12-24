package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTest {
    @Test
    fun settingsAndDiagnosticDestinationsHaveAnExplicitWayBack() {
        assertEquals(PAGES, Screen.entries.mapNotNull { it.settings })
        assertEquals(listOf(Screen.HOME, Screen.TRANSFERS, Screen.SLIM), Screen.entries.filter { it.parent == null })
        assertEquals(Screen.TRANSFERS, Screen.TRANSFER_QUEUE.parent)
        assertEquals(Screen.HOME, Screen.ADVANCED.parent)
        // 首页四块各自的二级页：云端存储 / 备份与恢复 / 空间优化（含原图恢复）
        listOf(Screen.SERVER, Screen.SYNC, Screen.ALBUMS, Screen.SPACE, Screen.RESTORE, Screen.NATIVE_SLIM).forEach {
            assertEquals(Screen.HOME, it.parent)
        }
        // 只有"高级与调试"这一块再往下挂一层
        listOf(Screen.ENGINE, Screen.QUEUE, Screen.DIAGNOSTICS, Screen.MAINTENANCE)
            .forEach { assertEquals(Screen.ADVANCED, it.parent) }
    }

    @Test
    fun engineStatusPagesKeepPollingIncludingTheAdvancedHub() {
        // 高级页第一屏就是引擎运行状态与能力矩阵；不轮询会一直显示"未启动"
        listOf(Screen.HOME, Screen.TRANSFERS, Screen.RESTORE, Screen.ADVANCED,
            Screen.DIAGNOSTICS, Screen.NATIVE_SLIM, Screen.QUEUE, Screen.TRANSFER_QUEUE).forEach {
            assertTrue(it.name, it.observesEngine)
        }
        listOf(Screen.SLIM, Screen.SERVER, Screen.SYNC, Screen.ALBUMS, Screen.SPACE, Screen.ENGINE, Screen.MAINTENANCE)
            .forEach { assertFalse(it.name, it.observesEngine) }
    }

    @Test
    fun showQueueForControlsOrTasksButNotForAnIdleDisabledEngine() {
        fun show(queue: NativeEngineStatus.Download) = NativeDownloads.of(
            NativeEngineStatus(engine = "test", api = 2, download = queue)
        ).showInTransfers
        val disabled = NativeEngineStatus.Download(enabled = false)
        assertFalse(NativeDownloads.of(null).showInTransfers)
        assertFalse(show(disabled))
        val uploadOnly = NativeEngineStatus(engine = "test", api = 2, download = disabled,
            queue = NativeEngineStatus.Queue(uploading = 1))
        assertTrue(NativeDownloads.of(uploadOnly).showInTransfers)
        assertTrue(show(disabled.copy(enabled = true, paused = true)))
        assertTrue(show(disabled.copy(counters = NativeEngineStatus.Download.Counters(failed = 1))))
    }
}
