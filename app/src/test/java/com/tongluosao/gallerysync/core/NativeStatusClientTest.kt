package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端口探测：39217..39226 顺序扫、命中即锁定并缓存、锁定端口下次优先。
 * 全部走假的 [NativeStatusTransport]，不碰真实 socket，也不需要设备。
 */
class NativeStatusClientTest {

    private class Recorder(private val handler: (Int, String) -> NativeHttpGet) : NativeStatusTransport {

        val calls = ArrayList<String>()

        override fun get(port: Int, path: String): NativeHttpGet {
            calls += port.toString() + path
            return handler(port, path)
        }
    }

    private fun ok(body: String) = NativeHttpGet.Ok(200, "application/json", body)

    private fun health(port: Int, engine: String = "mgs-native", api: Int = 1) = ok(
        """{"engine": "$engine", "api": $api, "pid": $port, "uptime_s": 1, "mode": "read_only"}"""
    )

    private val statusBody = """{"engine": "mgs-native", "api": 1, "pid": 7, "mode": "upload"}"""

    private fun down() = NativeHttpGet.Failed(NativeStatusReasons.CONNECT_FAILED)

    @Test
    fun probesInOrderAndLocksTheHitPort() {
        val recorder = Recorder { port, path ->
            when {
                port != 39218 -> down()
                path == "/health" -> health(port)
                else -> ok(statusBody)
            }
        }
        val client = NativeStatusClient(recorder)
        val result = client.poll()
        assertTrue("应命中 39218，实际 $result", result is NativePollResult.Detected)
        assertEquals(39218, client.cachedPort)
        assertEquals(listOf("39217/health", "39218/health", "39218/status?limit=200"), recorder.calls)
    }

    @Test
    fun cachedPortIsTriedFirst() {
        var engineOnlyOn = 39217
        val recorder = Recorder { port, path ->
            when {
                port != engineOnlyOn -> down()
                path == "/health" -> health(port)
                else -> ok(statusBody)
            }
        }
        val client = NativeStatusClient(recorder)
        assertTrue(client.poll() is NativePollResult.Detected)
        assertEquals(39217, client.cachedPort)

        recorder.calls.clear()
        engineOnlyOn = 39218
        val second = client.poll()
        assertTrue(second is NativePollResult.Detected)
        assertEquals(39218, client.cachedPort)
        // 先试缓存的 39217（失败），再按顺序扫到 39218
        assertEquals("39217/health", recorder.calls.first())
        assertEquals(listOf("39217/health", "39218/health", "39218/status?limit=200"), recorder.calls)
    }

    @Test
    fun cachedPortThatStillWorksIsTheOnlyOneTouched() {
        val recorder = Recorder { port, path ->
            if (path == "/health") health(port) else ok(statusBody)
        }
        val client = NativeStatusClient(recorder)
        assertTrue(client.poll() is NativePollResult.Detected)
        recorder.calls.clear()
        assertTrue(client.poll() is NativePollResult.Detected)
        assertEquals(listOf("39217/health", "39217/status?limit=200"), recorder.calls)
    }

    @Test
    fun nothingListeningReportsNotDetected() {
        val recorder = Recorder { _, _ -> down() }
        val client = NativeStatusClient(recorder)
        val result = client.poll()
        assertTrue(result is NativePollResult.Unavailable)
        assertEquals(NativeStatusReasons.CONNECT_FAILED, (result as NativePollResult.Unavailable).reason)
        assertEquals(10, recorder.calls.size)
        assertEquals("39217/health", recorder.calls.first())
        assertEquals("39226/health", recorder.calls.last())
        assertNull(client.cachedPort)
    }

    @Test
    fun wrongEngineIsNotOurs() {
        val recorder = Recorder { port, path ->
            if (path == "/health") health(port, engine = "other-service") else ok(statusBody)
        }
        val result = NativeStatusClient(recorder).poll()
        assertTrue(result is NativePollResult.Unavailable)
        assertEquals("health_engine_mismatch", (result as NativePollResult.Unavailable).reason)
        assertEquals(10, recorder.calls.size)
    }

    @Test
    fun wrongApiIsNotOurs() {
        // api=3 是不认识的版本（v1/v2 都是我们的）；未知版本才该被当成"不是我们的引擎"
        val recorder = Recorder { port, path ->
            if (path == "/health") health(port, api = 3) else ok(statusBody)
        }
        val result = NativeStatusClient(recorder).poll()
        assertEquals("health_api_mismatch", (result as NativePollResult.Unavailable).reason)
    }

    @Test
    fun nonJsonContentTypeIsSkipped() {
        val recorder = Recorder { port, _ ->
            NativeHttpGet.Ok(200, "text/html; charset=utf-8", """{"engine": "mgs-native", "api": 1}""")
        }
        val result = NativeStatusClient(recorder).poll()
        assertEquals(NativeStatusReasons.CONTENT_TYPE, (result as NativePollResult.Unavailable).reason)
        assertEquals(10, recorder.calls.size)
    }

    @Test
    fun statusHttpErrorIsUnavailable() {
        val recorder = Recorder { port, path ->
            if (path == "/health") health(port) else NativeHttpGet.Ok(503, "application/json", "")
        }
        val client = NativeStatusClient(recorder)
        val result = client.poll()
        assertEquals("http_503", (result as NativePollResult.Unavailable).reason)
        // 端口已经锁定：是引擎在报错，不是"没找到"
        assertEquals(39217, client.cachedPort)
    }

    @Test
    fun informativeReasonSurvivesLaterEmptyPorts() {
        // 真机现场（F6）：39217 连接建立后超时，39218..39226 拒绝连接。旧实现把最后一个
        // 空端口的 connect_failed 当结论，界面/排查就被引向连接层；现在保留 timeout。
        val recorder = Recorder { port, _ ->
            if (port == 39217) NativeHttpGet.Failed(NativeStatusReasons.TIMEOUT) else down()
        }
        val result = NativeStatusClient(recorder).poll()
        assertEquals(NativeStatusReasons.TIMEOUT, (result as NativePollResult.Unavailable).reason)
        assertEquals(10, recorder.calls.size)
    }

    @Test
    fun httpErrorOutranksConnectFailed() {
        // 真有端口回了 503（引擎在报错）也比后面空端口的 connect_failed 更有诊断价值。
        val recorder = Recorder { port, path ->
            when {
                port != 39217 -> down()
                path == "/health" -> NativeHttpGet.Ok(503, "application/json", "")
                else -> down()
            }
        }
        val result = NativeStatusClient(recorder).poll()
        assertEquals("http_503", (result as NativePollResult.Unavailable).reason)
    }

    @Test
    fun reasonRankOrdersDiagnosticValue() {
        assertEquals(0, NativeStatusClient.reasonRank(NativeStatusReasons.NOT_DETECTED))
        assertEquals(1, NativeStatusClient.reasonRank(NativeStatusReasons.CONNECT_FAILED))
        assertEquals(2, NativeStatusClient.reasonRank(NativeStatusReasons.TIMEOUT))
        assertEquals(2, NativeStatusClient.reasonRank(NativeStatusReasons.CONTENT_TYPE))
        assertTrue(NativeStatusClient.reasonRank("http_503") > 2)
        assertTrue(NativeStatusClient.reasonRank("health_api_mismatch") > 2)
    }

    @Test
    fun transportTimeoutIsReportedAsIs() {
        val recorder = Recorder { _, _ -> NativeHttpGet.Failed(NativeStatusReasons.TIMEOUT) }
        val result = NativeStatusClient(recorder).poll()
        assertEquals(NativeStatusReasons.TIMEOUT, (result as NativePollResult.Unavailable).reason)
    }

    @Test
    fun badHealthBodyIsSkipped() {
        val recorder = Recorder { _, _ -> ok("not json") }
        val result = NativeStatusClient(recorder).poll()
        assertEquals("health_not_json", (result as NativePollResult.Unavailable).reason)
    }

    @Test
    fun contentTypeCheckAcceptsParameters() {
        assertTrue(NativeStatusClient.isJson("application/json; charset=utf-8"))
        assertTrue(NativeStatusClient.isJson("Application/JSON"))
        assertFalse(NativeStatusClient.isJson("text/plain"))
        assertFalse(NativeStatusClient.isJson(null))
    }
}
