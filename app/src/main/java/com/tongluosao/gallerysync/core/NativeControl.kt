package com.tongluosao.gallerysync.core

import java.io.IOException

/**
 * POST /control 的四个动词（STATUS-API v2 §3）。
 *
 * <p>服务端只认这四种（其余 400 bad_action），所以枚举在这里穷举，避免 UI 拼字符串。
 */
enum class NativeControlAction(val wire: String) {
    PAUSE("pause"),
    RESUME("resume"),
    RETRY("retry"),
    RETRY_UPLOAD("retry_upload"),
    DISMISS_UPLOAD("dismiss_upload"),
    DOWNLOAD_NOW("download_now"),

    /** P2.8：跑一轮空间优化（受 slim.enabled 与 SAFE_LOCK 门控） */
    SLIM_NOW("slim_now"),

    /**
     * P2.8：把瘦身过的照片恢复成云端原图。
     *
     * <p>带 [NativeControlRequest.PATH_FIELD]：单个文件路径恢复这一张，相册目录恢复整册。
     */
    RESTORE_ORIGINAL("restore_original");

    companion object {
        fun fromWire(value: String?): NativeControlAction? =
            entries.firstOrNull { it.wire == value }
    }
}

/** 控制面的失败原因：短令牌，可进 UI 状态行与日志，不含响应正文 */
object NativeControlReasons {
    const val TOKEN_MISSING = "token_missing"
    const val NOT_DETECTED = "not_detected"
    const val TIMEOUT = "timeout"
    const val CONNECT_FAILED = "connect_failed"
    const val UNAUTHORIZED = "unauthorized"
    const val FORBIDDEN = "control_forbidden"
    const val DISABLED = "control_disabled"
    const val UNAVAILABLE = "control_unavailable"
    const val REJECTED = "rejected"
    const val BAD_RESPONSE = "bad_response"
}

sealed interface NativeControlResult {

    /** 引擎接受并已执行；action 以响应回显为准（缺省时回落成请求的动词） */
    data class Ok(val action: NativeControlAction) : NativeControlResult

    data class Failed(val reason: String) : NativeControlResult
}

/**
 * control.token 的读取脚本。
 *
 * <p>token 由引擎写在 {@code <data_dir>/control.token}（0600），只有 root 能读；
 * 这里用 {@code if [ -f ] ... else exit 3} 把"没有 token"和"命令失败"分开，
 * 因为 su 的退出码本身区分不了这两件事。
 */
object ControlTokenScript {

    /** 与引擎 status_server 的 kControlTokenName 保持一致 */
    const val PATH = "/data/data/com.miui.gallery/files/mgs/control.token"

    const val EXIT_MISSING = 3

    private val TOKEN_SHAPE = Regex("^[0-9a-f]{32,64}$")

    fun isToken(value: String): Boolean = TOKEN_SHAPE.matches(value)

    fun readScript(path: String = PATH): String {
        require(NativeConfigScript.isSafePath(path)) { "unsafe control token path" }
        val file = '"' + path + '"'
        return "if [ -f $file ]; then cat $file; else exit $EXIT_MISSING; fi\n"
    }
}

/** 读 control.token 的地方。抽成接口是为了 JVM 单测里不碰 su */
interface ControlTokenSource {
    /** 读到的 token（已 trim）；没有 / 读不了返回 null */
    fun read(): String?
}

/** 正常实现：su 读 0600 文件。任何失败都只返回 null，不抛 */
class RootControlTokenSource(
    private val shell: RootShell = SuRootShell(),
    private val path: String = ControlTokenScript.PATH
) : ControlTokenSource {

    override fun read(): String? {
        val result = try {
            shell.exec(ControlTokenScript.readScript(path))
        } catch (unavailable: RootUnavailableException) {
            return null
        } catch (io: IOException) {
            return null
        }
        if (!result.ok) return null
        val token = result.output.trim()
        return if (ControlTokenScript.isToken(token)) token else null
    }
}

/** 一次 HTTP POST 的结果 */
sealed interface NativeHttpPost {

    data class Ok(val code: Int, val body: String) : NativeHttpPost

    data class Failed(val reason: String) : NativeHttpPost
}

/** 只连 127.0.0.1 的 POST；真正的实现见 [SocketControlTransport] */
interface NativeControlTransport {
    fun post(port: Int, path: String, body: String, token: String): NativeHttpPost
}

/**
 * /control 的报文构造与响应解释（纯函数，JVM 单测直接覆盖）。
 *
 * <p>请求体只有 action 和可选的 path_hash；响应只认 {@code {"ok":true,"action":...}}
 * 与 {@code {"ok":false,"error":"<短码>"}}。error 必须匹配 [SAFE_CODE]，否则回落成
 * http_<code>：服务端（或端口上的其它进程）塞过来的任意文本不该进 UI。
 */
object NativeControlRequest {

    const val PATH = "/control"

    const val TOKEN_HEADER = "X-MGS-Token"

    const val PATH_HASH_FIELD = "path_hash"

    /** P2.8：restore_original 的可选目标（绝对路径）。引擎侧再校验一次 storage_root */
    const val PATH_FIELD = "path"

    private val SAFE_CODE = Regex("^[a-z0-9_]{1,32}$")

    /** path_hash 只允许 8..64 位小写 hex（与引擎的校验一致）；不合规的不发 */
    private val HASH_SHAPE = Regex("^[0-9a-f]{8,64}$")

    /** 路径里绝不能出现的字节：引号/反斜杠会破坏 JSON，控制字符会破坏请求行 */
    private val UNSAFE_PATH_BYTES = Regex("[\"\\\\\u0000-\u001f]")

    /**
     * 控制面只接受绝对媒体路径：以 "/" 开头、长度 2..1024、没有 ".."、没有 "//"、
     * 不以 "/" 结尾。与引擎 status_server 的 control_path_ok 同一套规则 ——
     * App 侧先挡一次，是为了让明显的输入错误在本地就变成一句提示，而不是一次 root + 一次 HTTP。
     */
    fun isSafePath(path: String?): Boolean {
        if (path == null) return false
        if (path.length < 2 || path.length > 1024) return false
        if (!path.startsWith("/")) return false
        if (path.endsWith("/")) return false
        if (path.contains("..") || path.contains("//")) return false
        if (UNSAFE_PATH_BYTES.containsMatchIn(path)) return false
        return true
    }

    fun body(
        action: NativeControlAction,
        pathHash: String? = null,
        path: String? = null
    ): String {
        val out = StringBuilder()
        out.append("{\"action\":\"").append(action.wire).append('"')
        // Never silently turn a malformed single-item request into a batch operation.
        if (pathHash != null && (action == NativeControlAction.RETRY_UPLOAD ||
                action == NativeControlAction.DISMISS_UPLOAD)) {
            require(pathHash.length == 64 && HASH_SHAPE.matches(pathHash))
        }
        if (pathHash != null && HASH_SHAPE.matches(pathHash)) {
            out.append(",\"").append(PATH_HASH_FIELD).append("\":\"").append(pathHash).append('"')
        }
        // 只有恢复原图带路径：其它动词多一个 path 会被引擎当 400（path_without_restore）
        if (action == NativeControlAction.RESTORE_ORIGINAL && isSafePath(path)) {
            out.append(",\"").append(PATH_FIELD).append("\":\"").append(path).append('"')
        }
        out.append('}')
        return out.toString()
    }

    fun resultOf(requested: NativeControlAction, code: Int, body: String): NativeControlResult {
        val root = try {
            NativeJson.read(body) as? Map<*, *>
        } catch (invalid: NativeJson.Invalid) {
            null
        }
        val ok = root?.get("ok") as? Boolean
        if (code == 200 && ok == true) {
            val echoed = NativeControlAction.fromWire(root["action"] as? String)
            return NativeControlResult.Ok(echoed ?: requested)
        }
        val error = (root?.get("error") as? String)?.takeIf { SAFE_CODE.matches(it) }
        val reason = when {
            error != null -> error
            code == 401 -> NativeControlReasons.UNAUTHORIZED
            code == 403 -> NativeControlReasons.FORBIDDEN
            code == 409 -> NativeControlReasons.REJECTED
            code == 503 -> NativeControlReasons.UNAVAILABLE
            code in 200..299 -> NativeControlReasons.BAD_RESPONSE
            else -> "http_" + code
        }
        return NativeControlResult.Failed(reason)
    }
}

/**
 * 控制面客户端：读 token → 按 39217..39226 找引擎 → POST /control。
 *
 * <p>404 继续试下一个端口（说明这个端口上没有 /control，可能是别的服务）；
 * 其余任何 HTTP 码都算"找到了引擎"，直接解释响应：401/403 是鉴权结论，
 * 不能因为"还有别的端口"就退化成 not_detected。
 */
class NativeControlClient(
    private val transport: NativeControlTransport = SocketControlTransport(),
    private val tokenSource: ControlTokenSource = RootControlTokenSource(),
    private val ports: IntRange = NativeStatusClient.PORTS
) {

    fun send(
        action: NativeControlAction,
        pathHash: String? = null,
        path: String? = null
    ): NativeControlResult {
        val token = tokenSource.read() ?: return NativeControlResult.Failed(
            NativeControlReasons.TOKEN_MISSING
        )
        val body = NativeControlRequest.body(action, pathHash, path)
        var reason = NativeControlReasons.NOT_DETECTED
        for (port in ports) {
            when (val reply = transport.post(port, NativeControlRequest.PATH, body, token)) {
                is NativeHttpPost.Failed -> {
                    reason = reply.reason
                    continue
                }

                is NativeHttpPost.Ok -> {
                    if (reply.code == 404) continue
                    return NativeControlRequest.resultOf(action, reply.code, reply.body)
                }
            }
        }
        return NativeControlResult.Failed(reason)
    }
}

/**
 * [NativeControlTransport] 的裸 socket 实现（与状态探测同一条出口）。
 *
 * <p>只连 127.0.0.1：token 只放请求头，不进 URL、不进日志；响应体封顶 4 KiB
 * （控制面的成功/失败体都是几十字节）。不用 HttpURLConnection 的原因见
 * [SocketStatusTransport]：targetSdk 36 的明文策略会在 socket 之前拦掉 loopback
 * 的 http 请求，裸 socket 不受影响。
 */
class SocketControlTransport(
    private val connectTimeoutMs: Int = NativeStatusClient.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = 2 * NativeStatusClient.READ_TIMEOUT_MS,
    private val maxBodyBytes: Int = MAX_BYTES
) : NativeControlTransport {

    override fun post(port: Int, path: String, body: String, token: String): NativeHttpPost {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = listOf(
            "Content-Type" to "application/json",
            NativeControlRequest.TOKEN_HEADER to token
        )
        return when (
            val result = LoopbackHttp.post(port, path, bytes, headers, connectTimeoutMs, readTimeoutMs, maxBodyBytes)
        ) {
            is LoopbackHttp.Result.Ok -> NativeHttpPost.Ok(result.code, result.body)
            is LoopbackHttp.Result.Failed -> NativeHttpPost.Failed(result.reason)
        }
    }

    private companion object {
        const val MAX_BYTES = 4 * 1024
    }
}
