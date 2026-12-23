package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 裸 socket 版 loopback 客户端的实测：起一个真的 [ServerSocket] 绑 127.0.0.1，
 * 让 [LoopbackHttp]、[SocketStatusTransport]、[SocketControlTransport] 和两个客户端
 * 走完整链路（不发 DNS、不经过平台栈）。这是 F1 的回归门：HttpURLConnection 在
 * targetSdk 36 上被明文策略拦掉时，socket 路径必须照常工作。
 */
class LoopbackHttpTest {

    /** 一次请求的解析结果 */
    private data class Received(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    /** 最小 HTTP/1.1 服务器：串行 accept，responder 返回完整响应字节（null = 不回包） */
    private class MiniServer(
        private val connectDelayMs: Long = 0,
        private val responder: (Received) -> String?
    ) : Closeable {

        private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        private val server = ServerSocket(0, 8, address)

        val port: Int = server.localPort

        val requests = java.util.Collections.synchronizedList(ArrayList<Received>())

        private val worker = thread(isDaemon = true, name = "mini-http") {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket -> serve(socket) }
                } catch (closed: Exception) {
                    return@thread
                }
            }
        }

        private fun serve(socket: Socket) {
            socket.soTimeout = 3000
            if (connectDelayMs > 0) Thread.sleep(connectDelayMs)
            val input = socket.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val parts = lines.firstOrNull()?.split(' ').orEmpty()
            if (parts.size < 3) return
            val headers = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = readBody(input, length)
            val request = Received(parts[0], parts[1], headers, body)
            requests += request
            val response = responder(request) ?: return
            socket.getOutputStream().apply {
                write(response.toByteArray(Charsets.UTF_8))
                flush()
            }
        }

        private fun readHead(input: InputStream): String? {
            val out = java.io.ByteArrayOutputStream()
            var state = 0
            while (out.size() < 16 * 1024) {
                val byte = input.read()
                if (byte < 0) break
                out.write(byte)
                state = when (state) {
                    0 -> if (byte == '\r'.code) 1 else 0
                    1 -> if (byte == '\n'.code) 2 else if (byte == '\r'.code) 1 else 0
                    2 -> if (byte == '\r'.code) 3 else 0
                    else -> if (byte == '\n'.code) return out.toString("ISO-8859-1")
                    else if (byte == '\r'.code) 1 else 0
                }
            }
            return if (out.size() == 0) null else out.toString("ISO-8859-1")
        }

        private fun readBody(input: InputStream, length: Int): String {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            var remaining = length
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            return out.toString("UTF-8")
        }

        override fun close() {
            server.close()
            worker.join(1000)
        }
    }

    private fun response(code: Int, body: String, contentType: String = "application/json"): String =
        "HTTP/1.1 " + code + " X\r\n" +
            "Content-Type: " + contentType + "\r\n" +
            "Content-Length: " + body.toByteArray(Charsets.UTF_8).size + "\r\n" +
            "Connection: close\r\n\r\n" + body

    private fun statusBody(api: Int = 2): String = if (api >= 2) {
        """{"engine":"mgs-native","api":2,"pid":7,"mode":"upload","items":[],
           "download":{"enabled":true,"dry_run":false,"paused":false,"concurrency":1,
           "speed_bps":4096,"counters":{"pending":1,"active":0,"planned":0,"done":2},
           "items":[{"path_hash":"ab12cd34","state":"pending","size":100,"bytes":0}]}}"""
    } else {
        """{"engine":"mgs-native","api":1,"pid":7,"mode":"upload"}"""
    }

    @Test
    fun getSendsMinimalHttp11AndParsesResponse() {
        MiniServer { response(200, """{"ok":true}""") }.use { server ->
            val result = LoopbackHttp.get(server.port, "/health")
            assertTrue("实际 $result", result is LoopbackHttp.Result.Ok)
            result as LoopbackHttp.Result.Ok
            assertEquals(200, result.code)
            assertEquals("application/json", result.contentType)
            assertEquals("""{"ok":true}""", result.body)

            val request = server.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/health", request.path)
            assertEquals("127.0.0.1:" + server.port, request.headers["host"])
            assertEquals("close", request.headers["connection"])
            assertEquals("application/json", request.headers["accept"])
            assertNull("GET 不该带 body", request.headers["content-length"])
        }
    }

    @Test
    fun getReadsBodyUntilEofWhenNoContentLength() {
        val raw = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n" +
            """{"engine":"mgs-native"}"""
        MiniServer { raw }.use { server ->
            val result = LoopbackHttp.get(server.port, "/status")
            assertTrue("实际 $result", result is LoopbackHttp.Result.Ok)
            assertEquals("""{"engine":"mgs-native"}""", (result as LoopbackHttp.Result.Ok).body)
        }
    }

    @Test
    fun bodyIsTruncatedToTheConfiguredCap() {
        val payload = "x".repeat(500)
        MiniServer { response(200, payload) }.use { server ->
            val result = LoopbackHttp.get(server.port, "/status", maxBodyBytes = 16)
            assertTrue(result is LoopbackHttp.Result.Ok)
            assertEquals(16, (result as LoopbackHttp.Result.Ok).body.length)
        }
    }

    @Test
    fun readTimeoutAndRefusedConnectionAreShortReasons() {
        MiniServer(connectDelayMs = 500) { response(200, "{}") }.use { server ->
            val result = LoopbackHttp.get(server.port, "/health", readTimeoutMs = 100)
            assertTrue("实际 $result", result is LoopbackHttp.Result.Failed)
            assertEquals(LoopbackHttpReasons.TIMEOUT, (result as LoopbackHttp.Result.Failed).reason)
        }

        // 拿一个刚关掉的端口：connect 会立刻被拒（RST），映射成 connect_failed
        val freePort = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use {
            it.localPort
        }
        val refused = LoopbackHttp.get(freePort, "/health", connectTimeoutMs = 300, readTimeoutMs = 300)
        assertTrue("实际 $refused", refused is LoopbackHttp.Result.Failed)
        assertEquals(LoopbackHttpReasons.CONNECT_FAILED, (refused as LoopbackHttp.Result.Failed).reason)
    }

    @Test
    fun malformedOrChunkedResponsesAreRejected() {
        MiniServer { "not-http\r\n\r\n" }.use { server ->
            val result = LoopbackHttp.get(server.port, "/status")
            assertEquals(
                LoopbackHttpReasons.BAD_RESPONSE,
                (result as LoopbackHttp.Result.Failed).reason
            )
        }
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n"
        MiniServer { chunked }.use { server ->
            val result = LoopbackHttp.get(server.port, "/status")
            assertEquals(
                LoopbackHttpReasons.BAD_RESPONSE,
                (result as LoopbackHttp.Result.Failed).reason
            )
        }
    }

    @Test
    fun headersAreCaseInsensitive() {
        val raw = "HTTP/1.1 200 OK\r\nCONTENT-TYPE: Application/JSON; charset=UTF-8\r\n" +
            "Content-Length: 2\r\n\r\n{}"
        MiniServer { raw }.use { server ->
            val result = LoopbackHttp.get(server.port, "/status") as LoopbackHttp.Result.Ok
            assertEquals("Application/JSON; charset=UTF-8", result.contentType)
            assertEquals("{}", result.body)
        }
    }

    @Test
    fun postSendsTokenBodyAndContentLength() {
        MiniServer { response(200, """{"ok":true,"action":"pause"}""") }.use { server ->
            val token = "0123456789abcdef0123456789abcdef"
            val result = LoopbackHttp.post(
                port = server.port,
                path = "/control",
                body = """{"action":"pause"}""".toByteArray(),
                headers = listOf(
                    "Content-Type" to "application/json",
                    "X-MGS-Token" to token
                )
            )
            assertTrue(result is LoopbackHttp.Result.Ok)
            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/control", request.path)
            assertEquals(token, request.headers["x-mgs-token"])
            assertEquals("application/json", request.headers["content-type"])
            assertEquals("""{"action":"pause"}""", request.body)
            assertEquals("18", request.headers["content-length"])
        }
    }

    @Test
    fun statusClientDetectsEngineOverRealSocket() {
        MiniServer { request ->
            when (request.path) {
                "/health" -> response(200, """{"engine":"mgs-native","api":2,"pid":7,"uptime_s":1,"mode":"upload"}""")
                "/status", "/status?limit=200" -> response(200, statusBody())
                else -> response(404, """{"error":"not_found"}""")
            }
        }.use { server ->
            val client = NativeStatusClient(SocketStatusTransport(), ports = server.port..server.port)
            val result = client.poll()
            assertTrue("实际 $result", result is NativePollResult.Detected)
            result as NativePollResult.Detected
            assertEquals(server.port, result.port)
            assertEquals(2, result.status.api)
            assertEquals(true, result.status.download?.enabled)
            assertEquals(server.port, client.cachedPort)
        }
    }

    @Test
    fun v1StatusStillParsesOverRealSocket() {
        MiniServer { request ->
            if (request.path == "/health") {
                response(200, """{"engine":"mgs-native","api":1,"pid":7,"uptime_s":1,"mode":"upload"}""")
            } else {
                response(200, statusBody(api = 1))
            }
        }.use { server ->
            val result = NativeStatusClient(SocketStatusTransport(), ports = server.port..server.port).poll()
            assertTrue("实际 $result", result is NativePollResult.Detected)
            assertEquals(1, (result as NativePollResult.Detected).status.api)
        }
    }

    @Test
    fun controlClientPostsWithTokenAndMapsResponses() {
        val token = "0123456789abcdef0123456789abcdef"
        val source = object : ControlTokenSource {
            override fun read(): String = token
        }
        MiniServer { request ->
            if (request.headers["x-mgs-token"] != token) {
                response(401, """{"error":"unauthorized"}""")
            } else if (request.body.contains("resume")) {
                response(200, """{"ok":true,"action":"resume"}""")
            } else {
                response(409, """{"ok":false,"error":"unknown_item"}""")
            }
        }.use { server ->
            val client = NativeControlClient(
                SocketControlTransport(),
                source,
                server.port..server.port
            )
            assertEquals(
                NativeControlResult.Ok(NativeControlAction.RESUME),
                client.send(NativeControlAction.RESUME)
            )
            assertEquals(
                NativeControlResult.Failed("unknown_item"),
                client.send(NativeControlAction.RETRY, "ab12cd34")
            )
            // 请求体确实带上了 path_hash
            assertEquals(
                """{"action":"retry","path_hash":"ab12cd34"}""",
                server.requests.last().body
            )
        }
        // 错 token：服务端回 401，客户端映射成 unauthorized 而不是继续扫端口
        MiniServer { response(401, """{"error":"unauthorized"}""") }.use { server ->
            val client = NativeControlClient(SocketControlTransport(), source, server.port..server.port)
            assertEquals(
                NativeControlResult.Failed(NativeControlReasons.UNAUTHORIZED),
                client.send(NativeControlAction.PAUSE)
            )
        }
    }

    @Test
    fun controlClientWithoutTokenNeverOpensSocket() {
        MiniServer { response(200, "{}") }.use { server ->
            val client = NativeControlClient(
                SocketControlTransport(),
                object : ControlTokenSource {
                    override fun read(): String? = null
                },
                server.port..server.port
            )
            assertEquals(
                NativeControlResult.Failed(NativeControlReasons.TOKEN_MISSING),
                client.send(NativeControlAction.PAUSE)
            )
            assertTrue("没有 token 就不该发请求", server.requests.isEmpty())
        }
    }
}
