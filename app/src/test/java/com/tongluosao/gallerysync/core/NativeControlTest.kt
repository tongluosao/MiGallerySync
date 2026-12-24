package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** /control 的报文与响应解释（纯函数）+ 端口扫描 / token 读取的失败分支 */
class NativeControlTest {

    @Test fun uploadTargetMustNeverFallBackToBatch() {
        for (action in listOf(NativeControlAction.RETRY_UPLOAD, NativeControlAction.DISMISS_UPLOAD)) {
            val hash = "ab".repeat(32)
            assertEquals("""{"action":"${action.wire}","path_hash":"$hash"}""",
                NativeControlRequest.body(action, hash))
            assertEquals("""{"action":"${action.wire}"}""", NativeControlRequest.body(action))
            for (invalid in listOf("", "deadbeef", "Z".repeat(64))) {
                assertTrue(runCatching { NativeControlRequest.body(action, invalid) }.isFailure)
            }
        }
    }

    private class FakeTokenSource(private val token: String?) : ControlTokenSource {
        var reads = 0
            private set

        override fun read(): String? {
            reads++
            return token
        }
    }

    private class RecordingTransport(
        private val handler: (Int) -> NativeHttpPost
    ) : NativeControlTransport {

        val ports = ArrayList<Int>()

        val bodies = ArrayList<String>()

        val tokens = ArrayList<String>()

        override fun post(port: Int, path: String, body: String, token: String): NativeHttpPost {
            assertEquals(NativeControlRequest.PATH, path)
            ports += port
            bodies += body
            tokens += token
            return handler(port)
        }
    }

    private class FakeShell(private val result: () -> ShellResult) : RootShell {
        val scripts = ArrayList<String>()

        override fun exec(script: String, stdin: String?): ShellResult {
            scripts += script
            return result()
        }
    }

    @Test
    fun bodyOmitsHashWhenAbsentOrInvalid() {
        assertEquals(
            "{\"action\":\"pause\"}",
            NativeControlRequest.body(NativeControlAction.PAUSE)
        )
        assertEquals(
            "{\"action\":\"retry\"}",
            NativeControlRequest.body(NativeControlAction.RETRY, "ZZZZ")
        )
        assertEquals(
            "{\"action\":\"retry\"}",
            NativeControlRequest.body(NativeControlAction.RETRY, "abc")
        )
        assertEquals(
            "{\"action\":\"download_now\"}",
            NativeControlRequest.body(NativeControlAction.DOWNLOAD_NOW, null)
        )
    }

    @Test
    fun bodyIncludesValidHash() {
        val hash = "0123456789abcdef"
        val body = NativeControlRequest.body(NativeControlAction.RETRY, hash)
        assertEquals("{\"action\":\"retry\",\"path_hash\":\"" + hash + "\"}", body)
    }

    @Test
    fun resultOfSuccessEchoesAction() {
        val result = NativeControlRequest.resultOf(
            NativeControlAction.PAUSE,
            200,
            "{\"ok\":true,\"action\":\"resume\"}"
        )
        assertEquals(NativeControlResult.Ok(NativeControlAction.RESUME), result)
    }

    @Test
    fun resultOfSuccessFallsBackToRequestedAction() {
        val result = NativeControlRequest.resultOf(
            NativeControlAction.DOWNLOAD_NOW,
            200,
            "{\"ok\":true}"
        )
        assertEquals(NativeControlResult.Ok(NativeControlAction.DOWNLOAD_NOW), result)
    }

    @Test
    fun resultOfKeepsEngineErrorCode() {
        assertEquals(
            NativeControlResult.Failed("unknown_item"),
            NativeControlRequest.resultOf(
                NativeControlAction.RETRY,
                409,
                "{\"ok\":false,\"error\":\"unknown_item\"}"
            )
        )
    }

    @Test
    fun resultOfDropsUnsafeErrorText() {
        // 端口上回什么都行：不是短码就当没有，回落到 http_400，绝不把正文塞进 UI
        val result = NativeControlRequest.resultOf(
            NativeControlAction.RETRY,
            400,
            "{\"ok\":false,\"error\":\"<script>alert(1)</script>\"}"
        )
        assertEquals(NativeControlResult.Failed("http_400"), result)
    }

    @Test
    fun resultOfMapsAuthCodes() {
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.UNAUTHORIZED),
            NativeControlRequest.resultOf(NativeControlAction.PAUSE, 401, "{\"ok\":false}")
        )
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.FORBIDDEN),
            NativeControlRequest.resultOf(NativeControlAction.PAUSE, 403, "not json")
        )
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.REJECTED),
            NativeControlRequest.resultOf(NativeControlAction.PAUSE, 409, "")
        )
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.UNAVAILABLE),
            NativeControlRequest.resultOf(NativeControlAction.PAUSE, 503, "{}")
        )
        assertEquals(
            NativeControlResult.Failed("http_500"),
            NativeControlRequest.resultOf(NativeControlAction.PAUSE, 500, "{}")
        )
    }

    @Test
    fun resultOfRejectsNonJsonSuccessBody() {
        val result = NativeControlRequest.resultOf(NativeControlAction.PAUSE, 200, "OK")
        assertEquals(NativeControlResult.Failed(NativeControlReasons.BAD_RESPONSE), result)
    }

    @Test
    fun clientRefusesWithoutToken() {
        val transport = RecordingTransport { NativeHttpPost.Ok(200, "{\"ok\":true}") }
        val client = NativeControlClient(transport, FakeTokenSource(null))
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.TOKEN_MISSING),
            client.send(NativeControlAction.PAUSE)
        )
        assertTrue(transport.ports.isEmpty())
    }

    @Test
    fun clientSkips404AndConnectFailuresUntilEngineAnswers() {
        val transport = RecordingTransport { port ->
            when (port) {
                39217 -> NativeHttpPost.Failed(NativeControlReasons.CONNECT_FAILED)
                39218 -> NativeHttpPost.Ok(404, "not found")
                else -> NativeHttpPost.Ok(200, "{\"ok\":true,\"action\":\"download_now\"}")
            }
        }
        val client = NativeControlClient(transport, FakeTokenSource("a".repeat(32)), 39217..39219)
        assertEquals(
            NativeControlResult.Ok(NativeControlAction.DOWNLOAD_NOW),
            client.send(NativeControlAction.DOWNLOAD_NOW)
        )
        assertEquals(listOf(39217, 39218, 39219), transport.ports)
        // token 只走请求头，且每一跳都带同一份
        assertTrue(transport.tokens.all { it == "a".repeat(32) })
    }

    @Test
    fun clientStopsAtAuthFailure() {
        val transport = RecordingTransport { NativeHttpPost.Ok(401, "{\"ok\":false}") }
        val client = NativeControlClient(transport, FakeTokenSource("b".repeat(32)), 39217..39219)
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.UNAUTHORIZED),
            client.send(NativeControlAction.RESUME)
        )
        assertEquals(listOf(39217), transport.ports)
    }

    @Test
    fun clientReportsLastTransportReason() {
        val transport = RecordingTransport { NativeHttpPost.Failed(NativeControlReasons.TIMEOUT) }
        val client = NativeControlClient(transport, FakeTokenSource("c".repeat(32)), 39217..39218)
        assertEquals(
            NativeControlResult.Failed(NativeControlReasons.TIMEOUT),
            client.send(NativeControlAction.PAUSE)
        )
        assertEquals(2, transport.ports.size)
    }

    @Test
    fun clientSendsHashOnRetry() {
        val transport = RecordingTransport { NativeHttpPost.Ok(200, "{\"ok\":true,\"action\":\"retry\"}") }
        val client = NativeControlClient(transport, FakeTokenSource("d".repeat(32)), 39217..39217)
        client.send(NativeControlAction.RETRY, "00112233aabbccdd")
        assertEquals(
            "{\"action\":\"retry\",\"path_hash\":\"00112233aabbccdd\"}",
            transport.bodies.single()
        )
    }

    @Test
    fun slimActionsUseEngineWireNames() {
        assertEquals("slim_now", NativeControlAction.SLIM_NOW.wire)
        assertEquals("restore_original", NativeControlAction.RESTORE_ORIGINAL.wire)
        assertEquals(NativeControlAction.SLIM_NOW, NativeControlAction.fromWire("slim_now"))
        assertEquals(
            NativeControlAction.RESTORE_ORIGINAL,
            NativeControlAction.fromWire("restore_original")
        )
        assertNull(NativeControlAction.fromWire("slim"))
        assertNull(NativeControlAction.fromWire(null))
    }

    @Test
    fun bodyCarriesPathOnlyForRestoreOriginal() {
        val photo = "/sdcard/DCIM/Camera/IMG_20240101_120000.jpg"
        // 瘦身不动任何指定文件：多带一个 path 会被引擎当 400（path_without_restore）
        assertEquals(
            "{\"action\":\"slim_now\"}",
            NativeControlRequest.body(NativeControlAction.SLIM_NOW, null, photo)
        )
        assertEquals(
            "{\"action\":\"restore_original\",\"path\":\"" + photo + "\"}",
            NativeControlRequest.body(NativeControlAction.RESTORE_ORIGINAL, null, photo)
        )
        // 相册目录 = 整册恢复，形状校验一样
        assertEquals(
            "{\"action\":\"restore_original\",\"path\":\"/sdcard/DCIM/Camera\"}",
            NativeControlRequest.body(
                NativeControlAction.RESTORE_ORIGINAL, null, "/sdcard/DCIM/Camera"
            )
        )
        // 形状不合法就只发动词：引擎回 path_required，不会收到一个注定 400 的报文
        assertEquals(
            "{\"action\":\"restore_original\"}",
            NativeControlRequest.body(NativeControlAction.RESTORE_ORIGINAL, null, "relative/a.jpg")
        )
        assertEquals(
            "{\"action\":\"restore_original\"}",
            NativeControlRequest.body(NativeControlAction.RESTORE_ORIGINAL, null, null)
        )
    }

    @Test
    fun bodyKeepsHashAndPathIndependent() {
        assertEquals(
            "{\"action\":\"retry\",\"path_hash\":\"00112233aabbccdd\"}",
            NativeControlRequest.body(
                NativeControlAction.RETRY, "00112233aabbccdd", "/sdcard/DCIM/a.jpg"
            )
        )
    }

    @Test
    fun isSafePathAcceptsAbsoluteMediaPaths() {
        assertTrue(NativeControlRequest.isSafePath("/sdcard/DCIM/Camera/IMG_20240101_120000.jpg"))
        assertTrue(NativeControlRequest.isSafePath("/sdcard/DCIM/Camera"))
        assertTrue(!NativeControlRequest.isSafePath(null))
        assertTrue(!NativeControlRequest.isSafePath(""))
        assertTrue(!NativeControlRequest.isSafePath("/"))
        assertTrue(!NativeControlRequest.isSafePath("sdcard/DCIM/Camera"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard/DCIM/Camera/"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard/../data/x.jpg"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard//DCIM/x.jpg"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard/DCIM/x" + '"' + ".jpg"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard/DCIM/x" + '\\' + ".jpg"))
        assertTrue(!NativeControlRequest.isSafePath("/sdcard/DCIM/x" + '\n' + ".jpg"))
        assertTrue(!NativeControlRequest.isSafePath("/" + "a".repeat(1024)))
    }

    @Test
    fun clientSendsPathOnRestoreOriginal() {
        val transport = RecordingTransport {
            NativeHttpPost.Ok(200, "{\"ok\":true,\"action\":\"restore_original\"}")
        }
        val client = NativeControlClient(transport, FakeTokenSource("e".repeat(32)), 39217..39217)
        val path = "/sdcard/DCIM/Camera/a.jpg"
        assertEquals(
            NativeControlResult.Ok(NativeControlAction.RESTORE_ORIGINAL),
            client.send(NativeControlAction.RESTORE_ORIGINAL, null, path)
        )
        assertEquals(
            "{\"action\":\"restore_original\",\"path\":\"" + path + "\"}",
            transport.bodies.single()
        )
    }

    @Test
    fun clientSendsSlimNowWithoutPath() {
        val transport = RecordingTransport {
            NativeHttpPost.Ok(200, "{\"ok\":true,\"action\":\"slim_now\"}")
        }
        val client = NativeControlClient(transport, FakeTokenSource("f".repeat(32)), 39217..39217)
        assertEquals(
            NativeControlResult.Ok(NativeControlAction.SLIM_NOW),
            client.send(NativeControlAction.SLIM_NOW)
        )
        assertEquals("{\"action\":\"slim_now\"}", transport.bodies.single())
    }

    @Test
    fun tokenScriptQuotesPathAndSeparatesMissing() {
        val script = ControlTokenScript.readScript()
        assertTrue(script.contains(ControlTokenScript.PATH))
        assertTrue(script.contains("cat"))
        assertTrue(script.contains("exit " + ControlTokenScript.EXIT_MISSING))
    }

    @Test
    fun tokenShapeIsLowercaseHexOnly() {
        assertTrue(ControlTokenScript.isToken("0123456789abcdef0123456789abcdef"))
        assertTrue(!ControlTokenScript.isToken("0123456789ABCDEF0123456789ABCDEF"))
        assertTrue(!ControlTokenScript.isToken("abc"))
        assertTrue(!ControlTokenScript.isToken("0123456789abcdef0123456789abcdef\n"))
    }

    @Test
    fun rootTokenSourceTrimsAndValidates() {
        val shell = FakeShell { ShellResult(0, "0123456789abcdef0123456789abcdef\n") }
        val source = RootControlTokenSource(shell, ControlTokenScript.PATH)
        assertEquals("0123456789abcdef0123456789abcdef", source.read())
        assertEquals(1, shell.scripts.size)
    }

    @Test
    fun rootTokenSourceReturnsNullWhenMissingOrUnreadable() {
        assertNull(
            RootControlTokenSource(
                FakeShell { ShellResult(ControlTokenScript.EXIT_MISSING, "") },
                ControlTokenScript.PATH
            ).read()
        )
        assertNull(
            RootControlTokenSource(
                FakeShell { ShellResult(0, "not-a-token") },
                ControlTokenScript.PATH
            ).read()
        )
        assertNull(
            RootControlTokenSource(
                FakeShell { throw RootUnavailableException("su_missing") },
                ControlTokenScript.PATH
            ).read()
        )
    }
}
