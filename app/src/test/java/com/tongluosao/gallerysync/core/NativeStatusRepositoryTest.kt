package com.tongluosao.gallerysync.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 轮询节奏与状态机：正常 2s、失败 2s→4s→8s…30s 封顶、成功后回到 2s、暂停即停。
 * 延时与时钟都注入，用例不真的等 2 秒。
 */
class NativeStatusRepositoryTest {

    private class FakePoller(results: List<NativePollResult>) : NativeStatusPoller {

        private val queue = ArrayDeque(results)

        var polls = 0
            private set

        override var cachedPort: Int? = null
            private set

        override fun poll(): NativePollResult {
            polls++
            val next = if (queue.size > 1) queue.removeFirst() else queue.first()
            if (next is NativePollResult.Detected) cachedPort = next.port
            return next
        }
    }

    private fun detected(port: Int = 39217) = NativePollResult.Detected(
        port = port,
        health = NativeHealth(NativeStatusParser.ENGINE, NativeStatusParser.API),
        status = NativeEngineStatus(NativeStatusParser.ENGINE, NativeStatusParser.API, pid = 7, mode = "read_only")
    )

    private fun unavailable(reason: String = NativeStatusReasons.TIMEOUT) = NativePollResult.Unavailable(reason)

    private fun withTransfer(running: Long = 0, active: Long = 0, post: Long = 0) = detected().let { d ->
        requireNotNull(d.status)
        d.copy(
            status = d.status.copy(
                upload = NativeEngineStatus.Upload(running = running),
                download = NativeEngineStatus.Download(
                    enabled = true,
                    counters = NativeEngineStatus.Download.Counters(active = active, postProcessing = post)
                )
            )
        )
    }

    @Test
    fun successPollsEveryTwoSeconds() = runBlocking {
        val repository = NativeStatusRepository(
            client = FakePoller(listOf(detected())),
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = {},
            clock = { 5_000L }
        )
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
        val state = repository.state.value
        assertEquals(NativeStatusPhase.ACTIVE, state.phase)
        assertEquals(39217, state.port)
        assertEquals(7, state.status?.pid)
        assertNull(state.lastError)
        assertEquals(5_000L, state.lastUpdated)
    }

    @Test
    fun failuresBackOffToTop() = runBlocking {
        val repository = NativeStatusRepository(
            client = FakePoller(listOf(unavailable())),
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = {},
            clock = { 0L }
        )
        val waits = (1..6).map { repository.pollOnce() }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), waits)
        val state = repository.state.value
        assertEquals(NativeStatusPhase.UNAVAILABLE, state.phase)
        assertEquals(NativeStatusReasons.TIMEOUT, state.lastError)
        assertNull(state.status)
    }

    @Test
    fun successResetsBackoff() = runBlocking {
        val repository = NativeStatusRepository(
            client = FakePoller(listOf(unavailable(), unavailable(), detected(), unavailable())),
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = {},
            clock = { 0L }
        )
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
        assertEquals(4_000L, repository.pollOnce())
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
        // 成功一次之后重新从 2s 起退避，而不是接着 8s
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
    }

    @Test
    fun loopStopsOnPause() = runBlocking {
        val poller = FakePoller(listOf(unavailable(NativeStatusReasons.CONNECT_FAILED)))
        val waits = ArrayList<Long>()
        lateinit var repository: NativeStatusRepository
        repository = NativeStatusRepository(
            client = poller,
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = { wait ->
                waits += wait
                if (waits.size == 3) repository.pause()
            },
            clock = { 0L }
        )
        repository.start()
        // launch 是异步的：让子协程先跑完（pause() 之后循环退出，runBlocking 也不会挂住）
        delay(200)
        assertEquals(listOf(2_000L, 4_000L, 8_000L), waits)
        assertEquals(3, poller.polls)
        assertEquals(NativeStatusPhase.UNAVAILABLE, repository.state.value.phase)
    }

    @Test
    fun startIsIdempotent() = runBlocking {
        val poller = FakePoller(listOf(unavailable()))
        lateinit var repository: NativeStatusRepository
        repository = NativeStatusRepository(
            client = poller,
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = { repository.pause() },
            clock = { 0L }
        )
        repository.start()
        repository.start()
        delay(200)
        assertEquals(1, poller.polls)
    }

    @Test
    fun refreshPollsAgainImmediately() = runBlocking {
        val poller = FakePoller(listOf(unavailable()))
        lateinit var repository: NativeStatusRepository
        repository = NativeStatusRepository(
            client = poller,
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = { repository.pause() },
            clock = { 0L }
        )
        repository.pollOnce()
        assertEquals(1, poller.polls)
        repository.refresh()
        delay(200)
        assertEquals(2, poller.polls)
        assertEquals(NativeStatusPhase.UNAVAILABLE, repository.state.value.phase)
    }

    @Test
    fun liveTransfersPollEveryHalfSecond() = runBlocking {
        val repository = NativeStatusRepository(
            client = FakePoller(listOf(withTransfer(running = 3), withTransfer(active = 8), withTransfer(post = 1))),
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = {},
            clock = { 0L }
        )
        assertEquals(PollBackoff.ACTIVE_MS, repository.pollOnce())
        assertEquals(500L, repository.pollOnce())
        assertEquals(500L, repository.pollOnce())
        assertEquals(NativeStatusPhase.ACTIVE, repository.state.value.phase)
    }

    @Test
    fun idleStatusUsesNormalCadenceAgain() = runBlocking {
        val repository = NativeStatusRepository(
            client = FakePoller(listOf(withTransfer(running = 2), withTransfer(), detected())),
            scope = this,
            io = Dispatchers.Unconfined,
            loopDelay = {},
            clock = { 0L }
        )
        assertEquals(PollBackoff.ACTIVE_MS, repository.pollOnce())
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
        assertEquals(PollBackoff.NORMAL_MS, repository.pollOnce())
    }

    @Test
    fun backoffFunctionCapsAtThirtySeconds() {
        assertEquals(4_000L, PollBackoff.next(PollBackoff.NORMAL_MS))
        assertEquals(8_000L, PollBackoff.next(4_000L))
        assertEquals(16_000L, PollBackoff.next(8_000L))
        assertEquals(30_000L, PollBackoff.next(16_000L))
        assertEquals(30_000L, PollBackoff.next(30_000L))
        assertEquals(PollBackoff.NORMAL_MS, PollBackoff.next(0L))
    }
}
