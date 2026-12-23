package com.tongluosao.gallerysync.core

/** 报文被拒绝的原因：短令牌，既给单测断言，也只进 lastError（不含任何响应内容） */
enum class NativeStatusRejection {
    NOT_JSON,
    NOT_OBJECT,
    API_MISMATCH,
    ENGINE_MISMATCH
}

/** 解析结果。失败时不带响应体片段：STATUS-API 也可能被别的进程占用，不能把别人的报文写进日志 */
sealed interface NativeStatusParse<out T> {

    data class Ok<T>(val value: T) : NativeStatusParse<T>

    data class Rejected(val reason: NativeStatusRejection) : NativeStatusParse<Nothing>
}

internal fun NativeStatusRejection.token(): String = when (this) {
    NativeStatusRejection.NOT_JSON -> "not_json"
    NativeStatusRejection.NOT_OBJECT -> "not_object"
    NativeStatusRejection.API_MISMATCH -> "api_mismatch"
    NativeStatusRejection.ENGINE_MISMATCH -> "engine_mismatch"
}

/**
 * STATUS-API 的解析器（兼容 v1 与 v2）。
 *
 * <p>容忍未知字段（字段只增不改）；缺字段当"未启用"；但 {@code api} 必须落在
 * [API_MIN]..[API_CURRENT]、{@code engine} 必须是 mgs-native —— 这两条是"这个端口
 * 是不是我们的引擎"的唯一判据，缺一个都按不匹配处理，免得把别的本机服务当成引擎。
 *
 * <p>v2 只增不减：v1 引擎的报文照样解析，只是 [NativeEngineStatus.items] 为空、
 * [NativeEngineStatus.download] 等对象为 null；调用方用 {@code api} 判断能力。
 */
object NativeStatusParser {

    const val ENGINE = "mgs-native"

    /** 本 App 能解析的最新协议版本 */
    const val API_CURRENT = 2

    /** 仍然接受的最低版本：v1 引擎（未升级的机器）必须继续可用 */
    const val API_MIN = 1

    /** 兼容别名：历史上的 API 常量就是"当前版本" */
    const val API = API_CURRENT

    fun parseHealth(json: String): NativeStatusParse<NativeHealth> {
        val root = when (val checked = checked(json)) {
            is NativeStatusParse.Rejected -> return checked
            is NativeStatusParse.Ok -> checked.value
        }
        return NativeStatusParse.Ok(
            NativeHealth(
                engine = ENGINE,
                api = root.int("api") ?: API_MIN,
                pid = root.int("pid"),
                uptimeS = root.long("uptime_s"),
                mode = root.str("mode")
            )
        )
    }

    fun parseStatus(json: String): NativeStatusParse<NativeEngineStatus> {
        val root = when (val checked = checked(json)) {
            is NativeStatusParse.Rejected -> return checked
            is NativeStatusParse.Ok -> checked.value
        }
        // 先取出原值：要区分"键缺失/显式 null"（未知）与"键在但不是布尔"（引擎读坏了）
        val rawConfig = root["config_present"]
        return NativeStatusParse.Ok(
            NativeEngineStatus(
                engine = ENGINE,
                api = root.int("api") ?: API_MIN,
                pid = root.int("pid"),
                startedAt = root.long("started_at"),
                mode = root.str("mode"),
                safeLock = root.bool("safe_lock"),
                configPresent = rawConfig as? Boolean,
                // 键存在但不是布尔值才算"读取失败"；键缺失或显式 null 仍按未知（显示占位符）
                configUnreadable = rawConfig != null && rawConfig !is Boolean,
                journal = root.obj("journal")?.let {
                    NativeEngineStatus.Journal(
                        records = it.long("records"),
                        bytes = it.long("bytes")
                    )
                },
                scan = root.obj("scan")?.let {
                    NativeEngineStatus.Scan(
                        state = it.str("state"),
                        files = it.long("files"),
                        queued = it.long("queued"),
                        dup = it.long("dup"),
                        errors = it.long("errors"),
                        budgetHit = it.bool("budget_hit"),
                        updatedAt = it.long("updated_at")
                    )
                },
                queue = root.obj("queue")?.let {
                    NativeEngineStatus.Queue(
                        pending = it.long("pending"),
                        uploading = it.long("uploading"),
                        done = it.long("done"),
                        failed = it.long("failed"),
                        bytesTotal = it.long("bytes_total"),
                        bytesSent = it.long("bytes_sent"),
                        updatedAt = it.long("updated_at")
                    )
                },
                webdav = root.obj("webdav")?.let {
                    NativeEngineStatus.WebDav(
                        reachable = it.bool("reachable"),
                        quotaUsed = it.long("quota_used"),
                        quotaAvailable = it.long("quota_available"),
                        lastOkAt = it.long("last_ok_at"),
                        lastError = it.str("last_error")
                    )
                },
                patch = root.obj("patch")?.let {
                    NativeEngineStatus.Patch(
                        syncedCount = it.long("synced_count"),
                        cloudSpaceUsed = it.long("cloud_space_used"),
                        cloudSpaceTotal = it.long("cloud_space_total")
                    )
                },
                // restored 只在这个对象里读：顶层没有同名字段，误读顶层会静默恒为空
                // v2: 最近 N 条上传/下载项
                items = root.array("items").mapNotNull { entry ->
                    val item = asObject(entry) ?: return@mapNotNull null
                    NativeEngineStatus.Item(
                        dir = item.str("dir"),
                        pathHash = item.str("path_hash"),
                        // v2.1：basename；缺省（旧引擎）为 null，展示层回退 hash 前 8 位
                        name = baseName(item.str("name")),
                        state = item.str("state"),
                        size = item.long("size"),
                        bytes = item.long("bytes"),
                        attempts = item.long("attempts"),
                        reason = item.str("reason"),
                        updatedAt = item.long("updated_at"),
                        // 原样读取、不做 basename：rel 是给缩略图拼本地路径的，
                        // 与 name 的展示语义不同，绝不能在这里截断
                        rel = item.str("rel")
                    )
                },
                download = root.obj("download")?.let { section ->
                    NativeEngineStatus.Download(
                        enabled = section.bool("enabled"),
                        dryRun = section.bool("dry_run"),
                        paused = section.bool("paused"),
                        concurrency = section.long("concurrency"),
                        speedBps = section.long("speed_bps"),
                        counters = section.obj("counters")?.let { c ->
                            NativeEngineStatus.Download.Counters(
                                pending = c.long("pending"),
                                active = c.long("active"),
                                planned = c.long("planned"),
                                done = c.long("done"),
                                failed = c.long("failed"),
                                quarantined = c.long("quarantined"),
                                skipped = c.long("skipped"),
                                conflicts = c.long("conflicts"),
                                postProcessing = c.long("post_processing"),
                                bytesTotal = c.long("bytes_total"),
                                bytesDone = c.long("bytes_done"),
                                updatedAt = c.long("updated_at")
                            )
                        },
                        items = section.array("items").mapNotNull { entry ->
                            val item = asObject(entry) ?: return@mapNotNull null
                            NativeEngineStatus.Download.DownloadItem(
                                pathHash = item.str("path_hash"),
                                name = baseName(item.str("name")),
                                state = item.str("state"),
                                size = item.long("size"),
                                bytes = item.long("bytes"),
                                attempts = item.long("attempts"),
                                nextAt = item.long("next_at"),
                                reason = item.str("reason"),
                                updatedAt = item.long("updated_at"),
                                rel = item.str("rel")
                            )
                        }
                    )
                },
                // v2.1: 上传车道聚合（旧引擎缺这个对象时为 null，展示层从 items[] 回退）
                upload = root.obj("upload")?.let { section ->
                    NativeEngineStatus.Upload(
                        running = section.long("running"),
                        queued = section.long("queued"),
                        done = section.long("done"),
                        failed = section.long("failed"),
                        skipped = section.long("skipped"),
                        postProcessing = section.long("post_processing"),
                        bytesDone = section.long("bytes_done"),
                        bytesTotal = section.long("bytes_total"),
                        speedBps = section.long("speed_bps")
                    )
                },
                p1a = root.obj("p1a")?.let { section ->
                    NativeEngineStatus.P1a(
                        enabled = section.bool("enabled"),
                        dryRun = section.bool("dry_run"),
                        watchOk = section.bool("watch_ok"),
                        hooksActive = section.bool("hooks_active"),
                        hooksInstalled = section.long("hooks_installed"),
                        versionOk = section.bool("version_ok"),
                        events = section.long("events"),
                        suppressed = section.long("suppressed"),
                        walEvents = section.long("wal_events"),
                        queries = section.long("queries"),
                        callbackCalls = section.array("callback_calls").mapNotNull { number(it) },
                        lastEventAt = section.long("last_event_at"),
                        localFlag0Count = section.long("local_flag0_count"),
                        lastSource = section.str("last_source"),
                        lastReason = section.str("last_reason"),
                        snapshotOk = section.bool("snapshot_ok"),
                        snapshotError = section.str("snapshot_error"),
                        offReason = section.str("off_reason")
                    )
                },
                p1c = root.obj("p1c")?.let { section ->
                    NativeEngineStatus.P1c(
                        enabled = section.bool("enabled"),
                        dryRun = section.bool("dry_run"),
                        watchOk = section.bool("watch_ok"),
                        schemaOk = section.bool("schema_ok"),
                        observed = section.long("observed"),
                        planned = section.long("planned"),
                        skippedLocalOnly = section.long("skipped_local_only"),
                        skippedNoRemote = section.long("skipped_no_remote"),
                        skippedLocalPresent = section.long("skipped_local_present"),
                        uncertain = section.long("uncertain"),
                        duplicates = section.long("duplicates"),
                        queries = section.long("queries"),
                        lastEventAt = section.long("last_event_at"),
                        lastAction = section.str("last_action"),
                        lastReason = section.str("last_reason"),
                        snapshotOk = section.bool("snapshot_ok"),
                        snapshotError = section.str("snapshot_error"),
                        offReason = section.str("off_reason")
                    )
                },
                slim = root.obj("slim")?.let { section ->
                    NativeEngineStatus.Slim(
                        enabled = section.bool("enabled"),
                        dryRun = section.bool("dry_run"),
                        state = section.str("state"),
                        scanned = section.long("scanned"),
                        candidates = section.long("candidates"),
                        planned = section.long("planned"),
                        slimmed = section.long("slimmed"),
                        skipped = section.long("skipped"),
                        failed = section.long("failed"),
                        restored = section.long("restored"),
                        bytesBefore = section.long("bytes_before"),
                        bytesAfter = section.long("bytes_after"),
                        reclaimed = section.long("reclaimed"),
                        updatedAt = section.long("updated_at"),
                        error = section.str("err"),
                        items = section.array("items").mapNotNull { entry ->
                            val item = asObject(entry) ?: return@mapNotNull null
                            NativeEngineStatus.Slim.SlimItem(
                                pathHash = item.str("path_hash"),
                                state = item.str("state"),
                                origSize = item.long("orig_size"),
                                previewSize = item.long("preview_size"),
                                saved = item.long("saved"),
                                reason = item.str("reason"),
                                updatedAt = item.long("updated_at")
                            )
                        }
                    )
                },
                restore = root.obj("restore")?.let { section ->
                    NativeEngineStatus.Restore(
                        dryRun = section.bool("dry_run"),
                        count = section.long("count"),
                        skipped = section.long("skipped"),
                        conflicts = section.long("conflicts"),
                        failed = section.long("failed"),
                        updatedAt = section.long("updated_at"),
                        restored = section.array("restored").mapNotNull { entry ->
                            val item = asObject(entry) ?: return@mapNotNull null
                            NativeEngineStatus.Restored(
                                path = item.str("path"),
                                pathHash = item.str("path_hash"),
                                size = item.long("size"),
                                at = item.long("at")
                            )
                        }
                    )
                }
            )
        )
    }

    /** 读成对象并校验 api / engine；两个接口共用这一段 */
    private fun checked(json: String): NativeStatusParse<Map<String, Any?>> {
        val value = try {
            NativeJson.read(json)
        } catch (invalid: NativeJson.Invalid) {
            return NativeStatusParse.Rejected(NativeStatusRejection.NOT_JSON)
        }
        val root = asObject(value)
            ?: return NativeStatusParse.Rejected(NativeStatusRejection.NOT_OBJECT)
        val api = root.long("api")
        // 只拒绝"不认识"的版本：v2 引擎的报文在 v1 客户端上仍要能用（字段只增不减）
        if (api == null || api < API_MIN.toLong() || api > API_CURRENT.toLong()) {
            return NativeStatusParse.Rejected(NativeStatusRejection.API_MISMATCH)
        }
        if (root.str("engine") != ENGINE) {
            return NativeStatusParse.Rejected(NativeStatusRejection.ENGINE_MISMATCH)
        }
        return NativeStatusParse.Ok(root)
    }
}

private fun asObject(value: Any?): Map<String, Any?>? {
    val raw = value as? Map<*, *> ?: return null
    val out = LinkedHashMap<String, Any?>(raw.size)
    for ((key, entry) in raw) {
        out[key as? String ?: return null] = entry
    }
    return out
}

private fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = asObject(this[key])

/** 数组字段：缺失或不是数组都当空列表（旧引擎没有 restored 也照常工作） */
private fun Map<String, Any?>.array(key: String): List<Any?> = (this[key] as? List<*>) ?: emptyList()

private fun Map<String, Any?>.long(key: String): Long? = when (val value = this[key]) {
    is Long -> value
    is Int -> value.toLong()
    is Double -> if (value % 1.0 == 0.0) value.toLong() else null
    else -> null
}

private fun Map<String, Any?>.int(key: String): Int? = long(key)?.let {
    if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else null
}

private fun number(value: Any?): Long? = when (value) {
    is Long -> value
    is Int -> value.toLong()
    is Double -> if (value % 1.0 == 0.0) value.toLong() else null
    else -> null
}

private fun Map<String, Any?>.str(key: String): String? = this[key] as? String

private fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean

/**
 * 只留文件名的最后一段。
 *
 * <p>协议要求 name 已经只是 basename，但引擎是别的进程实现的 —— 万一哪天带上了目录，
 * 展示层不该把 "/sdcard/DCIM/Camera/" 也画进行里（那是路径，不是名字）。
 * 空串按缺省处理（回退 hash），因为空名字比 hash 更没信息。
 */
private fun baseName(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val cut = value.lastIndexOfAny(charArrayOf('/', '\\'))
    return value.substring(cut + 1).ifEmpty { null }
}
