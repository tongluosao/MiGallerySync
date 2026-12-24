package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus
import com.tongluosao.gallerysync.core.NativeStatusPhase
import com.tongluosao.gallerysync.core.NativeStatusUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecheckTest {
    private val idle = NativeEngineStatus("native", 2)
    private fun busy(status: NativeEngineStatus) =
        NativeStatusUiState(NativeStatusPhase.ACTIVE, status).uploadInProgress()

    @Test fun blocksResetFromScanThroughPostProcessing() {
        assertTrue(busy(idle.copy(scan = NativeEngineStatus.Scan(state = "running"))))
        assertTrue(busy(idle.copy(queue = NativeEngineStatus.Queue(pending = 3039))))
        assertTrue(busy(idle.copy(queue = NativeEngineStatus.Queue(uploading = 1))))
        assertTrue(busy(idle.copy(upload = NativeEngineStatus.Upload(queued = 71))))
        assertTrue(busy(idle.copy(upload = NativeEngineStatus.Upload(running = 1))))
        assertTrue(busy(idle.copy(upload = NativeEngineStatus.Upload(postProcessing = 1))))
    }

    @Test fun idleConflictsAndStaleCountersDoNotPreventRecheck() {
        assertFalse(busy(idle))
        assertFalse(busy(idle.copy(upload = NativeEngineStatus.Upload(done = 120, failed = 1))))
        val stale = idle.copy(queue = NativeEngineStatus.Queue(pending = 3039))
        assertFalse(NativeStatusUiState(NativeStatusPhase.UNAVAILABLE, stale).uploadInProgress())
    }
}
