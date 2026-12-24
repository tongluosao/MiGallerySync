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
        val name: String? = null,
        /** v2.2 的相对主存储根路径；只用于本地缩略图，展示/日志都用 [displayName] */
        val rel: String? = null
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
                // 后处理项的字节已经 100%，只是还没做完校验/发布：行内进度条必须满，
                // 否则用户会看到"卡在 99%"而实际上网络早就传完了
                if (state == "done" || state == "skip" || state == "skipped" ||
                    state == "post_processing"
                ) {
                    return 1f
                }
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

        /** 后台后处理中：网络已经传完，只剩校验/落盘/发布 */
        val postProcessing: Boolean
            get() = state == "post_processing"

        /** 视频按扩展名判断（与传输层的视频判定同一组后缀）；缩略图用首帧 */
        val video: Boolean
            get() = displayName.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS

        /** 图片占位图标用；未知扩展名两边都不算，展示层给通用文件占位 */
        val image: Boolean
            get() = displayName.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

        /** 下载项本地已落盘、可解码缩略图时才给出（不检查权限，由解码器兜底失败） */
        val thumbnailPath: String?
            get() = localPathOf(rel)

        val uploadFolder: String?
            get() = rel?.takeIf { localPathOf(it) != null }
                ?.substringBeforeLast('/', "")?.ifBlank { null }
    }

    /**
     * 主存储根。只用于把 /status 的 rel 拼成本地绝对路径，拼出来的路径只在内存里
     * 交给解码器，绝不回传引擎、也不写日志。
     */
    private const val EXTERNAL_STORAGE_ROOT = "/storage/emulated/0"

    /**
     * 把引擎给的相对路径解析成本地绝对路径；形状不合法一律返回 null（宁可不显示缩略图，
     * 也不拿一个 ../ 或绝对路径去解码）。校验规则与 C++ 发布端一致：
     * 非空、≤512 字节、无反斜杠/控制字符、无空段/./..、不以斜杠开头或结尾。
     */
    fun localPathOf(rel: String?): String? {
        val raw = rel?.trim() ?: return null
        if (raw.isEmpty() || raw.length > 512) return null
        if (raw.toByteArray(Charsets.UTF_8).size > 512) return null
        if (raw.startsWith('/') || raw.endsWith('/')) return null
        if (raw.indexOf('\\') >= 0) return null
        if (raw.any { it.code < 0x20 || it.code == 0x7f }) return null
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return EXTERNAL_STORAGE_ROOT + "/" + raw
    }

    /**
     * 传输页首屏除了正在传输的 k 路外，最多再露出的等待/失败行数。
     * 更长的尾部靠滚动到底懒加载，避免半屏页面被几十条等待项撑满。
     */
    const val TRANSFER_WAITING_PEEK = 4

    /** 每次下滑触底再追加的行数 */
    const val TRANSFER_PAGE_SIZE = 8

    /** 传输页首屏显示行数：真实进行中的行全部露出，再带几个等待/失败项 */
    fun initialVisibleCount(rows: List<Row>): Int {
        if (rows.isEmpty()) return 0
        val active = rows.count { it.transferring }
        return (active + TRANSFER_WAITING_PEEK).coerceAtMost(rows.size)
    }

    /** 已加载页数 → 当前可显示的行数（总行数封顶，不会越界） */
    fun visibleCount(total: Int, initial: Int, pages: Int): Int {
        if (total <= 0) return 0
        val base = initial.coerceIn(0, total)
        val extra = pages.coerceAtLeast(0) * TRANSFER_PAGE_SIZE
        return (base + extra).coerceAtMost(total)
    }

    private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "m4v", "mkv", "webm", "3gp")

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif")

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
        val speedBps: Long = 0L,
        /** 字节已 100%、后台还在校验/发布的条数（不算 done，也不显示在活跃列表里） */
        val postProcessing: Int = 0
    ) {
        val empty: Boolean
            get() = rows.isEmpty()

        /**
         * 进度页"进行中"列表该显示的行：已完成/已跳过/后处理中/已隔离都立刻摘掉。
         *
         * <p>row 列表本身保留完整快照（方便调试与后续"最近完成"），过滤只发生在展示层，
         * 所以不会影响顶部总进度的计数。排序把真实进行中的行放最上面，其次是等待，
         * 最后才是失败/冲突；这样传输页露出的"进行中"只会是 k 路 worker 实际在跑的项。
         */
        val activeRows: List<Row>
            get() = rows
                .filter {
                    it.state != "done" && it.state != "skip" && it.state != "skipped" &&
                        it.state != "post_processing" && it.state != "quarantined"
                }
                .sortedBy { transferRank(it.state) }

        /** 这一轮要处理的总条数（各状态相加，不从 rows 数 —— rows 会被 limit 截断） */
        val totalItems: Int
            get() = (
                running.coerceAtLeast(0) + queued.coerceAtLeast(0) + done.coerceAtLeast(0) +
                    failed.coerceAtLeast(0) + conflicts.coerceAtLeast(0) +
                    postProcessing.coerceAtLeast(0)
                )

        val hasTotals: Boolean
            get() = totalItems > 0 || bytesTotal > 0L

        /**
         * 总进度条：取"按条数"和"按字节"里更靠前的那个。
         *
         * <p>按字节的 bytes_total 覆盖全部历史/排队项（含跳过项），而 bytes_done
         * 只累计实际传输的字节（重启或在 HEAD/PROPFIND 阶段跳过的项不计），
         * 单用字节会把总条常年钉在 0%。条数口径的 done / totalItems 反映已处理
         * 完的项；字节口径让当前传输项的字节流动仍能推动进度条。两者都没有时
         * 为 null（画不确定态）。
         */
        val fraction: Float?
            get() {
                val total = totalItems
                val byCount = if (total > 0) {
                    done.coerceIn(0, total).toFloat() / total.toFloat()
                } else {
                    null
                }
                val byBytes = if (bytesTotal > 0L) {
                    bytesDone.coerceIn(0L, bytesTotal).toFloat() / bytesTotal.toFloat()
                } else {
                    null
                }
                return when {
                    byCount != null && byBytes != null -> maxOf(byCount, byBytes)
                    byCount != null -> byCount
                    else -> byBytes
                }
            }

        val unresolved: Int get() = failed.coerceAtLeast(0) + conflicts.coerceAtLeast(0)
        val percent: Int
            get() = fraction?.let { (it * 100f).toInt().coerceIn(0, if (unresolved > 0) 99 else 100) } ?: 0

        /** 还有活没干完（决定汇总卡片报速度还是"全部完成"）：后处理也算没干完 */
        val busy: Boolean
            get() = running > 0 || queued > 0 || postProcessing > 0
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
            get() = available && (enabled || download.activeRows.isNotEmpty() || download.running > 0 ||
                download.queued > 0 || download.failed > 0 || download.conflicts > 0 ||
                download.postProcessing > 0 || upload.running > 0 || upload.queued > 0 ||
                upload.failed > 0 || upload.postProcessing > 0)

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
                    name = it.name,
                    rel = it.rel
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
                // 跳过项也算“已完成”：否则 100 项里跳过 40 项时总百分比永远停在 60%
                done = uploadDoneCount(upload, status?.queue?.done, uploadRows),
                failed = upload?.failed?.toInt() ?: status?.queue?.failed?.toInt()
                    ?: uploadRows.count { it.state == "failed" },
                conflicts = 0,
                // 引擎给了 0 就是 0（"这轮还没传字节"），-1/缺失才回退到行里的字节和
                bytesDone = upload?.bytesDone?.takeIf { it >= 0L } ?: sumBytes(uploadRows) { it.bytes },
                bytesTotal = upload?.bytesTotal?.takeIf { it > 0L } ?: sumBytes(uploadRows) { it.size },
                speedBps = upload?.speedBps?.coerceAtLeast(0L) ?: 0L,
                postProcessing = upload?.postProcessing?.toInt()
                    ?: uploadRows.count { it.state == "post_processing" }
            ),
            download = LaneView(
                lane = Lane.DOWNLOAD,
                rows = downloadRows,
                running = counters?.active?.toInt() ?: downloadRows.count { it.state == "active" },
                queued = counters?.let { (it.pending ?: 0).toInt() + (it.planned ?: 0).toInt() }
                    ?: downloadRows.count { it.state == "pending" || it.state == "planned" },
                // 跳过项同样计入已完成，避免总百分比被 skipped 拉低
                done = ((counters?.done ?: downloadRows.count { it.state == "done" }.toLong())
                    + (counters?.skipped
                    ?: downloadRows.count { it.state == "skip" || it.state == "skipped" }.toLong())).toInt(),
                failed = counters?.let { (it.failed ?: 0).toInt() + (it.quarantined ?: 0).toInt() }
                    ?: downloadRows.count { it.state == "failed" || it.state == "quarantined" },
                conflicts = counters?.conflicts?.toInt() ?: downloadRows.count { it.state == "conflict" },
                bytesDone = counters?.bytesDone?.takeIf { it >= 0L } ?: sumBytes(downloadRows) { it.bytes },
                bytesTotal = counters?.bytesTotal?.takeIf { it > 0L } ?: sumBytes(downloadRows) { it.size },
                speedBps = download?.speedBps?.coerceAtLeast(0L) ?: 0L,
                postProcessing = counters?.postProcessing?.toInt()
                    ?: downloadRows.count { it.state == "post_processing" }
            )
        )
    }

    /** 上传车道的已完成计数：有聚合对象就加上 skipped，旧引擎退回按行聚合（skip/skipped 也算完成） */
    private fun uploadDoneCount(
        upload: NativeEngineStatus.Upload?,
        queueDone: Long?,
        rows: List<Row>
    ): Int {
        val aggregated = upload?.done ?: queueDone
        if (aggregated == null) {
            return rows.count {
                it.state == "done" || it.state == "skip" || it.state == "skipped"
            }
        }
        val skipped = upload?.skipped
            ?: rows.count { it.state == "skip" || it.state == "skipped" }.toLong()
        return (aggregated + skipped).toInt()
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
                name = item.name,
                rel = item.rel
            )
        }
    }

    /** 状态短令牌不变形：UI 按令牌取文案，未知值原样显示 */
    fun stateOf(row: Row): String = row.state ?: ""

    /** 排序档位：真实进行中 → 等待/重试计划 → 失败/冲突，未知状态排最后 */
    private fun transferRank(state: String?): Int = when (state) {
        "active", "uploading" -> 0
        "pending", "retry", "planned" -> 1
        "failed", "conflict" -> 2
        else -> 3
    }

    /**
     * 失败/冲突/隔离才值得显示原因；传输中/等待项即使带着上一轮的残留 reason
     * 也不显示红字，避免出现"明明在传输却有红色原因"。
     */
    fun reasonOf(row: Row): String? {
        if (row.state != "failed" && row.state != "conflict" && row.state != "quarantined") {
            return null
        }
        val reason = row.reason?.takeIf { it.isNotEmpty() } ?: return null
        return reason
    }

    private val uploadTarget = Regex("[0-9a-f]{64}")

    fun canManageUpload(lane: Lane, row: Row): Boolean =
        lane == Lane.UPLOAD && row.state == "failed" && uploadTarget.matches(row.pathHash)

    /** 下载队列单项重试也支持旧版短标识。 */
    fun retryable(lane: Lane, row: Row): Boolean =
        lane == Lane.DOWNLOAD && row.pathHash.length in 8..64 &&
            (row.state == "failed" || row.state == "pending" || row.state == "conflict")
}
