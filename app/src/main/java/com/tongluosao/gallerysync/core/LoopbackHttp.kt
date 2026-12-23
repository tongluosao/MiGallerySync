package com.tongluosao.gallerysync.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 本机回环 HTTP/1.1 客户端（GET / POST），只用裸 [Socket] 连 127.0.0.1。
 *
 * <p>为什么不用 HttpURLConnection：Android 17 / targetSdk 36 下，
 * network-security-config 的 {@code <domain>127.0.0.1</domain>} 不匹配 IP 字面量，
 * 平台栈会在发起 socket **之前**就按明文策略抛 IOException —— 真机上同 uid 的
 * 裸 TCP 能直接拿到 HTTP/1.1 200，而 App 侧永远 connect_failed。裸 socket
 * 不经过平台策略，顺带也零 DNS、零系统代理，跨 Android 版本行为一致。
 *
 * <p>报文必须最小化：请求行 + Host + Accept/Content-Type/Content-Length +
 * {@code Connection: close}（不 keep-alive，一次请求一个连接）；响应支持
 * {@code Content-Length} 与读到 EOF 两种结束方式，并强制截断到
 * [DEFAULT_MAX_BODY_BYTES]，避免对端不守约时读个没完。
 *
 * <p>失败只回短原因（[LoopbackHttpReasons]），不含 URL、请求头、响应体片段 ——
 * 引擎可能被别的进程占用，别人的报文不该进日志。
 */
internal object LoopbackHttp {

    /** 回环地址字面量：不经 DNS，也不接受任何主机名 */
    val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    const val MAX_HEAD_BYTES = 8 * 1024

    const val DEFAULT_MAX_BODY_BYTES = 64 * 1024

    sealed interface Result {

        data class Ok(val code: Int, val contentType: String?, val body: String) : Result

        data class Failed(val reason: String) : Result
    }

    fun get(
        port: Int,
        path: String,
        connectTimeoutMs: Int = 800,
        readTimeoutMs: Int = 1200,
        maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES
    ): Result = request("GET", port, path, emptyList(), null, connectTimeoutMs, readTimeoutMs, maxBodyBytes)

    fun post(
        port: Int,
        path: String,
        body: ByteArray,
        headers: List<Pair<String, String>>,
        connectTimeoutMs: Int = 800,
        readTimeoutMs: Int = 2400,
        maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES
    ): Result = request("POST", port, path, headers, body, connectTimeoutMs, readTimeoutMs, maxBodyBytes)

    fun request(
        method: String,
        port: Int,
        path: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBodyBytes: Int
    ): Result {
        require(method == "GET" || method == "POST") { "unsupported method" }
        require(path.startsWith("/")) { "path must be absolute" }
        var socket: Socket? = null
        return try {
            socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(LOOPBACK, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            writeRequest(socket, method, port, path, headers, body)
            val input = BufferedInputStream(socket.getInputStream())
            val head = readHead(input)
            if (head == null) {
                Result.Failed(LoopbackHttpReasons.BAD_RESPONSE)
            } else {
                parseResponse(head, input, maxBodyBytes)
            }
        } catch (timeout: SocketTimeoutException) {
            Result.Failed(LoopbackHttpReasons.TIMEOUT)
        } catch (io: IOException) {
            Result.Failed(LoopbackHttpReasons.CONNECT_FAILED)
        } catch (denied: SecurityException) {
            // 理论上不会发生（loopback 不需要 INTERNET 以外的权限），但别让探测把 App 带崩
            Result.Failed(LoopbackHttpReasons.CONNECT_FAILED)
        } finally {
            try {
                socket?.close()
            } catch (ignored: IOException) {
                // 关闭失败没有补救动作
            }
        }
    }

    private fun writeRequest(
        socket: Socket,
        method: String,
        port: Int,
        path: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?
    ) {
        val head = StringBuilder(160)
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
        // 引擎只认 loopback，Host 带端口即可；不发任何 User-Agent / Accept-Encoding，
        // 免得对端返回压缩体或按 UA 分叉
        head.append("Host: 127.0.0.1:").append(port).append("\r\n")
        head.append("Accept: application/json\r\n")
        head.append("Connection: close\r\n")
        for ((name, value) in headers) {
            // 值里不允许出现 CR/LF：否则就是请求头注入
            require(!value.contains('\r') && !value.contains('\n')) { "header value must be single-line" }
            head.append(name).append(": ").append(value).append("\r\n")
        }
        if (body != null) {
            head.append("Content-Length: ").append(body.size).append("\r\n")
        }
        head.append("\r\n")
        val out = socket.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null && body.isNotEmpty()) out.write(body)
        out.flush()
    }

    /** 读到 \r\n\r\n 为止（含）；EOF 或超长都返回已读部分，由解析判定失败 */
    private fun readHead(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(256)
        var matched = 0
        while (buffer.size() < MAX_HEAD_BYTES) {
            val byte = input.read()
            if (byte < 0) break
            buffer.write(byte)
            matched = when (matched) {
                0 -> if (byte == '\r'.code) 1 else 0
                1 -> when (byte) {
                    '\n'.code -> 2
                    '\r'.code -> 1
                    else -> 0
                }
                2 -> if (byte == '\r'.code) 3 else 0
                else -> when (byte) {
                    '\n'.code -> return buffer.toString("ISO-8859-1")
                    '\r'.code -> 1
                    else -> 0
                }
            }
        }
        return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
    }

    private fun parseResponse(head: String, input: InputStream, maxBodyBytes: Int): Result {
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val parts = statusLine.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
            return Result.Failed(LoopbackHttpReasons.BAD_RESPONSE)
        }
        val code = parts[1].toIntOrNull()?.takeIf { it in 100..599 }
            ?: return Result.Failed(LoopbackHttpReasons.BAD_RESPONSE)
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        // 引擎固定发 Content-Length + Connection: close；chunked 属于对端违约，直接判失败，
        // 免得把 chunk 长度行当成 JSON 交给解析器
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            return Result.Failed(LoopbackHttpReasons.BAD_RESPONSE)
        }
        val declared = headers["content-length"]
        val length = if (declared == null) {
            null
        } else {
            declared.toLongOrNull()?.takeIf { it >= 0 }
                ?: return Result.Failed(LoopbackHttpReasons.BAD_RESPONSE)
        }
        val body = readBody(input, length, maxBodyBytes)
        return Result.Ok(code, headers["content-type"], String(body.toByteArray(), charsetOf(headers["content-type"])))
    }

    /** 按 Content-Length 读，缺省读到 EOF；两种情况都封顶到 cap */
    private fun readBody(input: InputStream, length: Long?, cap: Int): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        val limit = cap.coerceAtLeast(0)
        var remaining = length
        val buffer = ByteArray(4096)
        while (out.size() < limit) {
            if (remaining != null && remaining <= 0) break
            var want = minOf(buffer.size.toLong(), (limit - out.size()).toLong())
            if (remaining != null && remaining < want) want = remaining
            val read = input.read(buffer, 0, want.toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
            if (remaining != null) remaining -= read
        }
        return out
    }

    /** 只认 JSON 该有的 UTF-8；对端乱写 charset 也不会变成异常 */
    private fun charsetOf(contentType: String?): java.nio.charset.Charset {
        val charset = contentType
            ?.substringAfter("charset=", "")
            ?.substringBefore(';')
            ?.trim()
            ?.trim('"')
            .orEmpty()
        if (charset.isEmpty()) return Charsets.UTF_8
        return try {
            java.nio.charset.Charset.forName(charset)
        } catch (invalid: Exception) {
            Charsets.UTF_8
        }
    }
}

/** [LoopbackHttp] 的失败短原因；与状态/控制客户端的既有令牌保持同名 */
object LoopbackHttpReasons {

    const val TIMEOUT = NativeStatusReasons.TIMEOUT

    const val CONNECT_FAILED = NativeStatusReasons.CONNECT_FAILED

    /** 状态行/头部不合法，或对端用了不支持的 chunked */
    const val BAD_RESPONSE = "bad_response"
}
