package com.tongluosao.gallerysync.core

/** 传输失败/响应不可用的短原因。只进 lastError 与日志，不含任何响应内容 */
object NativeStatusReasons {
    const val NOT_DETECTED = "not_detected"
    const val TIMEOUT = "timeout"
    const val CONNECT_FAILED = "connect_failed"
    const val CONTENT_TYPE = "content_type"
}

/** 一次 HTTP GET 的结果：失败只带短原因 */
sealed interface NativeHttpGet {

    data class Ok(val code: Int, val contentType: String?, val body: String?) : NativeHttpGet

    data class Failed(val reason: String) : NativeHttpGet
}

/** 仅 loopback、明文 HTTP、只读；真正的实现见 [SocketStatusTransport] */
interface NativeStatusTransport {
    fun get(port: Int, path: String): NativeHttpGet
}

/** 一次探测/轮询的结论 */
sealed interface NativePollResult {

    /** 端口已锁定：/health 与 /status 都通过校验 */
    data class Detected(
        val port: Int,
        val health: NativeHealth,
        val status: NativeEngineStatus
    ) : NativePollResult

    /** 没有可用的引擎：reason 是短原因，界面只显示固定的说明文案 */
    data class Unavailable(val reason: String) : NativePollResult
}

/** 轮询器：仓库只依赖这个接口，单测因此不需要真的 HTTP */
interface NativeStatusPoller {

    /** 上次命中的端口；没命中为 null */
    val cachedPort: Int?

    fun poll(): NativePollResult
}

/**
 * STATUS-API v1/v2 客户端：按 39217..39226 顺序探测，命中 /health 且 engine=mgs-native
 * 即锁定该端口并在下次轮询时优先使用；锁定的端口失效就重新扫一遍。
 *
 * <p>HTTP 非 200、Content-Type 不是 application/json、报文不满足 api/engine 校验，
 * 都视为这个端口不可用（不是"引擎在报错"）—— 本机其它进程也可能占用其中某个端口。
 *
 * <p>全部端口都失败时，返回信息量最大的那个原因（见 [reasonRank]）：真机上引擎曾因
 * 服务端慢而超时，但 39218..39226 空端口的 connect_failed 会覆盖掉 timeout，界面就把
 * 排查引向连接层。现在的优先级是 not_detected &lt; connect_failed &lt; timeout/
 * content_type &lt; http_xxx、health_xxx、status_xxx。
 */
class NativeStatusClient(
    private val transport: NativeStatusTransport = SocketStatusTransport(),
    private val ports: IntRange = PORTS
) : NativeStatusPoller {

    /** 命中过的端口。探测失败时置空，下次仍从 39217 开始 */
    override var cachedPort: Int? = null
        private set

    override fun poll(): NativePollResult {
        var reason = NativeStatusReasons.NOT_DETECTED
        var rank = reasonRank(reason)
        for (port in candidates()) {
            val health = healthOf(port)
            if (health.value == null) {
                val candidate = reasonRank(health.reason)
                if (candidate > rank) {
                    reason = health.reason
                    rank = candidate
                }
                continue
            }
            cachedPort = port
            val status = statusOf(port)
            if (status.value == null) {
                return NativePollResult.Unavailable(status.reason)
            }
            return NativePollResult.Detected(port, health.value, status.value)
        }
        cachedPort = null
        return NativePollResult.Unavailable(reason)
    }

    /** 上次命中的端口排在最前，其余仍按配置顺序 —— 引擎换端口后最多多探一轮 */
    private fun candidates(): List<Int> {
        val cached = cachedPort
        if (cached == null || cached !in ports) return ports.toList()
        return buildList(ports.count() + 1) {
            add(cached)
            ports.forEach { if (it != cached) add(it) }
        }
    }

    private fun healthOf(port: Int): Probe<NativeHealth> {
        when (val response = transport.get(port, "/health")) {
            is NativeHttpGet.Failed -> return Probe(null, response.reason)
            is NativeHttpGet.Ok -> {
                rejectReason(response)?.let { return Probe(null, it) }
                return when (val parsed = NativeStatusParser.parseHealth(response.body.orEmpty())) {
                    is NativeStatusParse.Ok -> Probe(parsed.value, "")
                    is NativeStatusParse.Rejected -> Probe(null, "health_" + parsed.reason.token())
                }
            }
        }
    }

    private fun statusOf(port: Int): Probe<NativeEngineStatus> {
        when (val response = transport.get(port, STATUS_PATH)) {
            is NativeHttpGet.Failed -> return Probe(null, response.reason)
            is NativeHttpGet.Ok -> {
                rejectReason(response)?.let { return Probe(null, it) }
                return when (val parsed = NativeStatusParser.parseStatus(response.body.orEmpty())) {
                    is NativeStatusParse.Ok -> Probe(parsed.value, "")
                    is NativeStatusParse.Rejected -> Probe(null, "status_" + parsed.reason.token())
                }
            }
        }
    }

    /** 非 200 / 非 JSON 时给出原因，可用时返回 null */
    private fun rejectReason(response: NativeHttpGet.Ok): String? = when {
        response.code != 200 -> "http_" + response.code
        !isJson(response.contentType) -> NativeStatusReasons.CONTENT_TYPE
        else -> null
    }

    private class Probe<out T>(val value: T?, val reason: String)

    companion object {
        /** 引擎从配置端口起最多顺延 10 个端口 bind，UI 按同一区间探测 */
        val PORTS: IntRange = 39217..39226

        const val CONNECT_TIMEOUT_MS = 800

        const val READ_TIMEOUT_MS = 1200

        /** 传输页一次最多显示 200 项；每项可带 rel，给 512 KiB 留足余量 */
        internal const val MAX_BYTES = 512 * 1024

        /** 让 /status 返回合并窗口的完整上限（默认只给 32 条，传输页无法懒加载更多） */
        internal const val STATUS_PATH = "/status?limit=200"

        internal fun isJson(contentType: String?): Boolean =
            contentType?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) == true

        /**
         * 失败原因的诊断价值：分数越高越该保留给用户。
         *
         * <p>connect_failed 只说明"这个端口没人应答"，是最没有信息量的一种；timeout 说明
         * 连接建立了却没有响应（引擎卡住/端口被占），http_xxx 与 health_xxx、status_xxx
         * 说明对端真的说了话。扫描 10 个端口时，最后几个空端口的 connect_failed 不该盖掉
         * 前面有应答端口给出的结论。
         */
        internal fun reasonRank(reason: String): Int = when (reason) {
            "", NativeStatusReasons.NOT_DETECTED -> 0
            NativeStatusReasons.CONNECT_FAILED -> 1
            NativeStatusReasons.TIMEOUT, NativeStatusReasons.CONTENT_TYPE -> 2
            else -> 3
        }
    }
}

/**
 * [NativeStatusTransport] 的裸 socket 实现：连接 800ms、读 1200ms、响应体最多 512 KiB。
 *
 * <p>只连 127.0.0.1（[LoopbackHttp] 用 {@code InetAddress.getByAddress(127,0,0,1)} 直连，
 * 零 DNS、零系统代理），也不带任何凭据 —— STATUS-API 本身无鉴权、只读。
 *
 * <p>不用 HttpURLConnection 是根因修复：Android 17 / targetSdk 36 下
 * network-security-config 的 {@code <domain>127.0.0.1</domain>} 不匹配 IP 字面量，
 * 平台栈在发起 socket 之前就按明文策略抛 IOException，表现成永远的 connect_failed；
 * 裸 socket 不经过平台策略，跨版本一致。network_security_config.xml 保留为
 * 外部流量的防线（base-config 仍禁止明文）。
 */
class SocketStatusTransport(
    private val connectTimeoutMs: Int = NativeStatusClient.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = NativeStatusClient.READ_TIMEOUT_MS,
    private val maxBodyBytes: Int = NativeStatusClient.MAX_BYTES
) : NativeStatusTransport {

    override fun get(port: Int, path: String): NativeHttpGet =
        when (val result = LoopbackHttp.get(port, path, connectTimeoutMs, readTimeoutMs, maxBodyBytes)) {
            is LoopbackHttp.Result.Ok -> NativeHttpGet.Ok(result.code, result.contentType, result.body)
            is LoopbackHttp.Result.Failed -> NativeHttpGet.Failed(result.reason)
        }
}
