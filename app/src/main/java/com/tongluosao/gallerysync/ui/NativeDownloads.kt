package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus

/**
 * 原生下载/上传队列的展示模型（纯函数，JVM 单测直接覆盖）。
 *
 * <p>数据来自 /status v2（v2.1 起加了 {@code upload} 聚合与每项的 {@code name}）：
 * {@code download} 是 P1b 队列自己的快照，{@code items} 是上传+下载合并后的最近 N 条，
 * {@code upload} 是上传车道的聚合计数。三个来源有重叠时以各自车道的对象为准，
 * 缺省时从 {@code items[]} 聚合 —— 旧引擎（v2.0）照样能画。
 *
 * <p>"可用"与"已启用"是两件事：v2 引擎总会给对象（available），
 * 但 download.enabled=false 时按钮要禁用（enabled=false），否则用户点了会得到 409/503。
 */
object NativeDownloads {

    const val DIR_UPLOAD = "upload"

    const val DIR_DOWNLOAD = "download"

    enum class Lane { UPLOAD, DOWNLOAD }

    /**
     * 下载卡在"没有控制面"时该说哪句话。
     *
     * <p>三种原因必须分开：「连不上引擎」（status == null，探测失败/引擎没起）、
     * 「引擎是旧版」（api < 2，没有 v2 字段）、「引擎没开下载队列」（v2 但没有
     * download 对象也没有任何条目）。早先三种都显示"旧版 v1"，在引擎没连上时
     * 属于误导。
     */
    enum class Hint { OFFLINE, OLD_ENGINE, NO_QUEUE, READY }

    fun hint(status: NativeEngineStatus?): Hint = when {
        status == null -> Hint.OFFLINE
        status.api < 2 -> Hint.OLD_ENGINE
        status.download == null && status.upload == null && status.items.isEmpty() -> Hint.NO_QUEUE
        else -> Hint.READY
    }

    /**
     * 一行传输项。
     *
     * <p>[name] 是 v2.1 的 basename（只用于显示）；旧引擎没有时回退 [pathHash] 前 8 位。
     * 它带默认值，是因为历史调用点用位置参数构造（见 NativeDownloadsTest）——
     * 加在末尾才不破坏那些构造。
     */
    data class Row(
        val pathHash: String,
        val state: String?,
        val bytes: Long?,
        val size: Long?,
        val attempts: Long?,
        val reason: String?,
        val updatedAt: Long?,
        val name: String? = null
    ) {
        /** 行首显示的文件名：basename 优先，旧引擎回退 hash 前 8 位（绝不拼路径） */
        val displayName: String
            get() = name?.takeIf { it.isNotBlank() } ?: pathHash.take(8)

        /**
         * 这一张图自己的进度（0..1）。
         *
         * <p>size 未知或非正时返回 null：那时只能画不确定态或不画，编一个 0 会把
         * "还在排队"和"刚开头"画成一样。已完成的状态直接给 1，避免引擎少报一个字节
         * 就让条停在 99%。
         */
        val fraction: Float?
            get() {
                if (state == "done" || state == "skip") return 1f
                val total = size ?: return null
                if (total <= 0L) return null
                val done = (bytes ?: 0L).coerceIn(0L, total)
                return done.toFloat() / total.toFloat()
            }

        /** 百分比整数；没有可靠总量时为 null（行里显示字节数而不是假百分比） */
        val percent: Int?
            get() = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) }

        /** 是否正在动：只有进行中的行才值得显示自己的速度/进度条 */
        val transferring: Boolean
            get() = state == "active" || state == "uploading"
    }

    /**
     * 一条车道（上传或下载）的聚合视图。
     *
     * <p>计数来自引擎的队列对象，字节/速度来自 v2.1 的 {@code upload} 或
     * {@code download.counters}；缺省时用行里的 bytes/size 求和，保证旧引擎也能画总进度条。
     */
    data class LaneView(
        val lane: Lane,
        val rows: List<Row>,
        val running: Int,
        val queued: Int,
        val done: Int,
        val failed: Int,
        val conflicts: Int,
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L,
        val speedBps: Long = 0L
    ) {
        val empty: Boolean
            get() = rows.isEmpty()

        /** 这一轮要处理的总条数（各状态相加，不从 rows 数 —— rows 会被 limit 截断） */
        val totalItems: Int
            get() = (
                running.coerceAtLeast(0) + queued.coerceAtLeast(0) + done.coerceAtLeast(0) +
                    failed.coerceAtLeast(0) + conflicts.coerceAtLeast(0)
                )

        val hasTotals: Boolean
            get() = totalItems > 0 || bytesTotal > 0L

        /** 总进度条：有字节总量时按字节算，否则按条数算；都没有时为 null（画不确定态） */
        val fraction: Float?
            get() {
                if (bytesTotal > 0L) {
                    val done = bytesDone.coerceIn(0L, bytesTotal)
                    return done.toFloat() / bytesTotal.toFloat()
                }
                val total = totalItems
                if (total <= 0) return null
                return done.coerceIn(0, total).toFloat() / total.toFloat()
            }

        val percent: Int
            get() = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) } ?: 0

        /** 还有活没干完（决定汇总卡片报速度还是"全部完成"） */
        val busy: Boolean
            get() = running > 0 || queued > 0
    }

    data class View(
        /** 引擎报了 v2 的 download 对象（或至少 items[]）：控制面可以试 */
        val available: Boolean,
        /** 协议版本 >= 2（旧引擎没有任何 v2 字段） */
        val supported: Boolean,
        val enabled: Boolean,
        val dryRun: Boolean,
        val paused: Boolean,
        val speedBps: Long?,
        val upload: LaneView,
        val download: LaneView
    ) {
        /** 未启用且无任务的队列只在高级设置中显示。 */
        val showInTransfers: Boolean
            get() = available && (enabled || !download.empty || download.running > 0 ||
                download.queued > 0 || download.failed > 0 || download.conflicts > 0 ||
                upload.running > 0 || upload.queued > 0 || upload.failed > 0)

        val canPause: Boolean
            get() = available && enabled && !paused

        val canResume: Boolean
            get() = available && enabled && paused

        val canRetry: Boolean
            get() = available && enabled

        val canDownloadNow: Boolean
            get() = available && enabled
    }

    fun of(status: NativeEngineStatus?): View {
        val supported = status != null && status.api >= 2
        val download = status?.download
        val upload = status?.upload
        val merged = status?.items.orEmpty()
        val available = supported && (download != null || upload != null || merged.isNotEmpty())
        val downloadRows = when {
            download?.items?.isNotEmpty() == true -> download.items.map {
                Row(
                    pathHash = it.pathHash.orEmpty(),
                    state = it.state,
                    bytes = it.bytes,
                    size = it.size,
                    attempts = it.attempts,
                    reason = it.reason,
                    updatedAt = it.updatedAt,
                    name = it.name
                )
            }

            else -> mergedRows(status, DIR_DOWNLOAD)
        }
        val uploadRows = mergedRows(status, DIR_UPLOAD)
        val counters = download?.counters
        return View(
            available = available,
            supported = supported,
            enabled = download?.enabled == true,
            dryRun = download?.dryRun != false,
            paused = download?.paused == true,
            speedBps = download?.speedBps,
            upload = LaneView(
                lane = Lane.UPLOAD,
                rows = uploadRows,
                running = upload?.running?.toInt() ?: status?.queue?.uploading?.toInt()
                    ?: uploadRows.count { it.state == "uploading" },
                queued = upload?.queued?.toInt() ?: status?.queue?.pending?.toInt()
                    ?: uploadRows.count { it.state == "pending" || it.state == "retry" },
                done = upload?.done?.toInt() ?: status?.queue?.done?.toInt()
                    ?: uploadRows.count { it.state == "done" },
                failed = upload?.failed?.toInt() ?: status?.queue?.failed?.toInt()
                    ?: uploadRows.count { it.state == "failed" },
                conflicts = 0,
                // 引擎给了 0 就是 0（"这轮还没传字节"），-1/缺失才回退到行里的字节和
                bytesDone = upload?.bytesDone?.takeIf { it >= 0L } ?: sumBytes(uploadRows) { it.bytes },
                bytesTotal = upload?.bytesTotal?.takeIf { it > 0L } ?: sumBytes(uploadRows) { it.size },
                speedBps = upload?.speedBps?.coerceAtLeast(0L) ?: 0L
            ),
            download = LaneView(
                lane = Lane.DOWNLOAD,
                rows = downloadRows,
                running = counters?.active?.toInt() ?: downloadRows.count { it.state == "active" },
                queued = counters?.let { (it.pending ?: 0).toInt() + (it.planned ?: 0).toInt() }
                    ?: downloadRows.count { it.state == "pending" || it.state == "planned" },
                done = counters?.done?.toInt() ?: downloadRows.count { it.state == "done" || it.state == "skip" },
                failed = counters?.let { (it.failed ?: 0).toInt() + (it.quarantined ?: 0).toInt() }
                    ?: downloadRows.count { it.state == "failed" || it.state == "quarantined" },
                conflicts = counters?.conflicts?.toInt() ?: downloadRows.count { it.state == "conflict" },
                bytesDone = counters?.bytesDone?.takeIf { it >= 0L } ?: sumBytes(downloadRows) { it.bytes },
                bytesTotal = counters?.bytesTotal?.takeIf { it > 0L } ?: sumBytes(downloadRows) { it.size },
                speedBps = download?.speedBps?.coerceAtLeast(0L) ?: 0L
            )
        )
    }

    /** 行里已知的字节求和：引擎没给聚合值时用它撑起总进度条（未知的单个值不参与） */
    private fun sumBytes(rows: List<Row>, field: (Row) -> Long?): Long {
        var total = 0L
        for (row in rows) {
            val value = field(row) ?: continue
            if (value > 0L) total += value
        }
        return total
    }

    /** items[] 里按车道过滤；旧引擎没有 items 时返回空列表（不是错误） */
    private fun mergedRows(status: NativeEngineStatus?, dir: String): List<Row> {
        if (status == null) return emptyList()
        return status.items.mapNotNull { item ->
            if (item.dir != dir) return@mapNotNull null
            Row(
                pathHash = item.pathHash.orEmpty(),
                state = item.state,
                bytes = item.bytes,
                size = item.size,
                attempts = item.attempts,
                reason = item.reason,
                updatedAt = item.updatedAt,
                name = item.name
            )
        }
    }

    /** 状态短令牌不变形：UI 按令牌取文案，未知值原样显示 */
    fun stateOf(row: Row): String = row.state ?: ""

    /** 失败/冲突/隔离才值得显示原因；正常项不刷一行噪音 */
    fun reasonOf(row: Row): String? {
        val reason = row.reason?.takeIf { it.isNotEmpty() } ?: return null
        return reason
    }

    /** 该行是否可以单独重试（只有下载车道有 path_hash 重试语义） */
    fun retryable(lane: Lane, row: Row): Boolean =
        lane == Lane.DOWNLOAD && row.pathHash.length in 8..64 &&
            (row.state == "failed" || row.state == "pending" || row.state == "conflict")
}
