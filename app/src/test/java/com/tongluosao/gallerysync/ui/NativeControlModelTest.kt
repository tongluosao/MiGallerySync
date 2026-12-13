package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeControlAction
import com.tongluosao.gallerysync.core.NativeControlClient
import com.tongluosao.gallerysync.core.NativeControlReasons
import com.tongluosao.gallerysync.core.NativeControlResult
import com.tongluosao.gallerysync.core.NativeControlTransport
import com.tongluosao.gallerysync.core.NativeEngineStatus
import com.tongluosao.gallerysync.core.NativeHealth
import com.tongluosao.gallerysync.core.NativeHttpPost
import com.tongluosao.gallerysync.core.NativePollResult
import com.tongluosao.gallerysync.core.NativeStatusPhase
import com.tongluosao.gallerysync.core.NativeStatusPoller
import com.tongluosao.gallerysync.core.NativeStatusRepository
import com.tongluosao.gallerysync.core.ControlTokenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 控制面的调度：引擎没探测到就不发请求；成功之后立刻催一次状态轮询 */
class NativeControlModelTest {

    private class FakePoller(private val status: NativeEngineStatus?) : NativeStatusPoller {

        var polls = 0
            private set

        override val cachedPort: Int?
            get() = 39217

        override fun poll(): NativePollResult {
            polls++
            val snapshot = status ?: return NativePollResult.Unavailable("not_detected")
            return NativePollResult.Detected(
                39217,
                NativeHealth(engine = "mgs-native", api = 2, pid = 1, uptimeS = 1, mode = "upload"),
                snapshot
            )
        }
    }

    private class RecordingTransport : NativeControlTransport {

        val ports = ArrayList<Int>()

        override fun post(port: Int, path: String, body: String, token: String): NativeHttpPost {
            ports += port
            return NativeHttpPost.Ok(200, "{\"ok\":true,\"action\":\"pause\"}")
        }
    }

    private fun repository(poller: FakePoller): NativeStatusRepository = NativeStatusRepository(
        client = poller,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        loopDelay = { awaitCancellation() }
    )

    private fun client(transport: NativeControlTransport) = NativeControlClient(
        transport = transport,
        tokenSource = object : ControlTokenSource {
            override fun read(): String = "0123456789abcdef0123456789abcdef"
        },
        ports = 39217..39217
    )

    @Test
    fun noEngineMeansNoRequest() = runBlocking {
        val poller = FakePoller(null)
        val repo = repository(poller)
        repo.pollOnce()
        assertEquals(NativeStatusPhase.UNAVAILABLE, repo.state.value.phase)
        val transport = RecordingTransport()
        val model = NativeControlModel(
            repository = repo,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            client = client(transport),
            io = Dispatchers.Unconfined
        )
        model.send(NativeControlAction.PAUSE)
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.NOT_DETECTED),
            model.state.value.lastResult
        )
        assertTrue(transport.ports.isEmpty())
        assertEquals(NativeControlAction.PAUSE, model.state.value.lastAction)
        assertEquals(NativeControlReasons.NOT_DETECTED, model.state.value.lastReason)
    }

    @Test
    fun detectedEngineSendsAndRefreshes() = runBlocking {
        val poller = FakePoller(
            NativeEngineStatus(
                engine = "mgs-native",
                api = 2,
                download = NativeEngineStatus.Download(enabled = true)
            )
        )
        val repo = repository(poller)
        repo.pollOnce()
        assertEquals(NativeStatusPhase.ACTIVE, repo.state.value.phase)
        val before = poller.polls
        val transport = RecordingTransport()
        val model = NativeControlModel(
            repository = repo,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            client = client(transport),
            io = Dispatchers.Unconfined
        )
        model.send(NativeControlAction.DOWNLOAD_NOW)
        assertEquals(
            NativeControlResult.Ok(NativeControlAction.PAUSE),
            model.state.value.lastResult
        )
        assertEquals(listOf(39217), transport.ports)
        // 命令成功后立刻催一次轮询，不用等下一个 2s 周期
        assertTrue(poller.polls > before)
        repo.pause()
    }

    @Test
    fun clearResultDropsLastOutcome() = runBlocking {
        val poller = FakePoller(null)
        val repo = repository(poller)
        repo.pollOnce()
        val model = NativeControlModel(
            repository = repo,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            client = client(RecordingTransport()),
            io = Dispatchers.Unconfined
        )
        model.send(NativeControlAction.RESUME)
        assertTrue(model.state.value.lastResult != null)
        model.clearResult()
        assertEquals(null, model.state.value.lastResult)
    }
}
