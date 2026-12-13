package com.tongluosao.gallerysync.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 轮询到的 restored[] 只有"新路径"会被送去扫描，且同一路径不会被扫两次。
 */
class NativeStatusRepositoryRestoreTest {

    private class FakePoller(private val results: List<NativePollResult>) : NativeStatusPoller {

        private var index = 0

        override var cachedPort: Int? = null
            private set

        override fun poll(): NativePollResult {
            val next = results[minOf(index, results.size - 1)]
            index++
            if (next is NativePollResult.Detected) cachedPort = next.port
            return next
        }
    }

    private class RecordingScanner : RestoredMediaScanner {

        val batches = ArrayList<List<String>>()

        override fun scan(paths: List<String>) {
            batches += paths
        }
    }

    private fun detected(paths: List<String>): NativePollResult.Detected = NativePollResult.Detected(
        port = 39217,
        health = NativeHealth(NativeStatusParser.ENGINE, NativeStatusParser.API),
        status = NativeEngineStatus(
            NativeStatusParser.ENGINE,
            NativeStatusParser.API,
            mode = "restore_dcim",
            restore = NativeEngineStatus.Restore(
                dryRun = false,
                count = paths.size.toLong(),
                restored = paths.map { NativeEngineStatus.Restored(path = it) }
            )
        )
    )

    private fun repository(
        results: List<NativePollResult>,
        scanner: RestoredMediaScanner?,
        scope: CoroutineScope
    ) = NativeStatusRepository(
        client = FakePoller(results),
        scope = scope,
        io = Dispatchers.Unconfined,
        loopDelay = {},
        clock = { 0L },
        restoredScanner = scanner
    )

    @Test
    fun scansOnlyNewPaths() = runBlocking {
        val scanner = RecordingScanner()
        val paths = listOf("/storage/emulated/0/DCIM/Camera/a.jpg", "/storage/emulated/0/DCIM/Camera/b.jpg")
        val repository = repository(listOf(detected(paths), detected(paths + "/storage/emulated/0/DCIM/Camera/c.jpg")), scanner, this)
        repository.pollOnce()
        repository.pollOnce()
        assertEquals(2, scanner.batches.size)
        assertEquals(paths, scanner.batches[0])
        assertEquals(listOf("/storage/emulated/0/DCIM/Camera/c.jpg"), scanner.batches[1])
        assertEquals(3, repository.state.value.restoredScanned)
    }

    @Test
    fun repeatedSnapshotDoesNotScanTwice() = runBlocking {
        val scanner = RecordingScanner()
        val poll = detected(listOf("/storage/emulated/0/DCIM/Camera/a.jpg"))
        val repository = repository(listOf(poll, poll, poll), scanner, this)
        repeat(3) { repository.pollOnce() }
        assertEquals(1, scanner.batches.size)
        assertEquals(1, repository.state.value.restoredScanned)
    }

    @Test
    fun unexpectedScannerFailureDoesNotBreakPolling() = runBlocking {
        val repository = repository(
            listOf(detected(listOf("/storage/emulated/0/DCIM/Camera/a.jpg"))),
            { throw IllegalStateException("scanner closed") },
            this
        )
        repository.pollOnce()
        // 扫描失败不该让状态卡停在"未探测到引擎"；异常由扫描实现自己兜（见 MediaScannerSink）
        assertEquals(NativeStatusPhase.ACTIVE, repository.state.value.phase)
    }
}
