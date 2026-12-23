package com.tongluosao.gallerysync.core

/**
 * 原生引擎的一次状态快照，字段与 STATUS-API v2 的 {@code GET /status} 一一对应
 * （v2 = v1 全字段 + [items]/[download]/[p1a]/[p1c]；旧引擎缺哪个对象就为 null）。
 *
 * <p>缺失的子对象用 null 表示"该子系统未启用"，不是错误；-1 表示数值未知/未读取，
 * 原样保留给展示层（见 [NativeStatusFormat]）。
 */
data class NativeEngineStatus(
    val engine: String,
    val api: Int,
    val pid: Int? = null,
    val startedAt: Long? = null,
    val mode: String? = null,
    /** v1.1：引擎启动时 SAFE_LOCK 哨兵探测结果；字段缺失（旧引擎）为 null */
    val safeLock: Boolean? = null,
    /** v1.1：引擎启动时 config.json 是否存在；字段缺失（旧引擎）为 null */
    val configPresent: Boolean? = null,
    /**
     * v1.1 的 config_present 存在但不是布尔值（引擎侧读坏了/协议变形）：
     * 与"字段缺失"区分开，展示层才能把"未加载"和"读取失败"分开。
     */
    val configUnreadable: Boolean = false,
    /** v1.1：本地 journal 索引；缺失表示旧引擎没有这个对象 */
    val journal: Journal? = null,
    val scan: Scan? = null,
    val queue: Queue? = null,
    val webdav: WebDav? = null,
    val patch: Patch? = null,
    /** P0 恢复（M6 v2）：字段缺失表示旧引擎没有这个对象 */
    val restore: Restore? = null,
    /**
     * v2：上传/下载两个车道的最近 N 条传输（path_hash 排序），newest first。
     * 旧引擎没有这个数组时为空列表 —— 空列表和"没有传输"在展示层要区分开，
     * 所以调用方用 [api] >= 2 判断"这份空是不是真的空"。
     */
    val items: List<Item> = emptyList(),
    /** v2：P1b 下载队列（默认关闭时为空对象或缺失） */
    val download: Download? = null,
    /**
     * v2.1：上传车道的聚合快照，与 [Download] 的计数同形。
     *
     * <p>缺省（旧引擎只报 items[]）时展示层从 [items] 聚合，所以两个来源都不成立才算
     * "没有上传任务"；-1 仍表示未知，null 表示该车道没启用。
     */
    val upload: Upload? = null,
    /** v2：P1a 事件触发器状态（旧引擎缺这个对象） */
    val p1a: P1a? = null,
    /** v2：P1c 删除观察状态（旧引擎缺这个对象） */
    val p1c: P1c? = null,
    /**
     * P2.8：空间优化（原生瘦身）的统计与最近动作。旧引擎缺这个对象时是 null ——
     * "引擎没上报"与"上报了但为 0"在展示层要分开（见 [NativeSlim]）。
     */
    val slim: Slim? = null
) {

    /**
     * 本地 journal（mgs-native 自己的索引）：records 是完整行数，bytes 是文件字节数。
     * 文件不存在时引擎给 0/0（表示"还没有 journal"，不是错误）；-1 表示未知，展示成破折号。
     */
    data class Journal(
        val records: Long? = null,
        val bytes: Long? = null
    )

    /** 扫描进度。state 取值 idle|running|done|cancelled */
    data class Scan(
        val state: String? = null,
        val files: Long? = null,
        val queued: Long? = null,
        val dup: Long? = null,
        val errors: Long? = null,
        val budgetHit: Boolean? = null,
        val updatedAt: Long? = null
    )

    /** 上传队列计数与字节进度；M3 起才有这个对象 */
    data class Queue(
        val pending: Long? = null,
        val uploading: Long? = null,
        val done: Long? = null,
        val failed: Long? = null,
        val bytesTotal: Long? = null,
        val bytesSent: Long? = null,
        val updatedAt: Long? = null
    )

    /** WebDAV 可达性与配额。quota_* 为 -1 表示未知 */
    data class WebDav(
        val reachable: Boolean? = null,
        val quotaUsed: Long? = null,
        val quotaAvailable: Long? = null,
        val lastOkAt: Long? = null,
        val lastError: String? = null
    )

    /** 相册侧记账：已同步条数与云空间用量 */
    data class Patch(
        val syncedCount: Long? = null,
        val cloudSpaceUsed: Long? = null,
        val cloudSpaceTotal: Long? = null
    )

    /**
     * P0 恢复的实时计数（{@code restore} 对象）。
     *
     * <p>dry_run 为 true 时引擎只判定落点、不落盘，此时 [restored] 一定是空列表 ——
     * "开关已开但没恢复任何东西"要能一眼看出来，不能和"恢复了 0 张"混在一起。
     */
    data class Restore(
        val dryRun: Boolean? = null,
        val count: Long? = null,
        val skipped: Long? = null,
        val conflicts: Long? = null,
        val failed: Long? = null,
        val updatedAt: Long? = null,
        val restored: List<Restored> = emptyList()
    )

    /**
     * 一条传输项（v2 items[]）：dir 区分上传/下载，state 是各自队列的状态短名。
     * 只有 path_hash，没有本机路径 —— 与 /status 的隐私合同一致。
     */
    data class Item(
        val dir: String? = null,
        val pathHash: String? = null,
        /**
         * v2.1：文件名的最后一段（basename，不含任何目录分隔符）。旧引擎没有这个字段时为 null，
         * 展示层回退 path_hash 前 8 位 —— 名字只用于显示，不参与去重（去重键仍是 path_hash）。
         */
        val name: String? = null,
        val state: String? = null,
        val size: Long? = null,
        val bytes: Long? = null,
        val attempts: Long? = null,
        val reason: String? = null,
        val updatedAt: Long? = null,
        /**
         * v2.2：相对主存储根的 POSIX 相对路径，仅用于本地缩略图解码。
         * 旧引擎缺省为 null；展示层绝不把它写进日志。
         */
        val rel: String? = null
    )

    /**
     * P1b 下载队列视图。
     *
     * <p>[speedBps] 由引擎按 >=500ms 窗口采样，暂停/空转时为 0；
     * 展示层必须先看 [paused]/[enabled]/[dryRun] 再决定 0 是"没在下"还是"刚好为 0"。
     */
    data class Download(
        val enabled: Boolean? = null,
        val dryRun: Boolean? = null,
        val paused: Boolean? = null,
        val concurrency: Long? = null,
        val speedBps: Long? = null,
        val counters: Counters? = null,
        val items: List<DownloadItem> = emptyList()
    ) {

        /** 队列计数：pending 待跑、active 正在下、done 已落地、conflicts 冲突未覆盖 */
        data class Counters(
            val pending: Long? = null,
            val active: Long? = null,
            val planned: Long? = null,
            val done: Long? = null,
            val failed: Long? = null,
            val quarantined: Long? = null,
            val skipped: Long? = null,
            val conflicts: Long? = null,
            /** 字节已 100% 落临时文件、后台正在校验/发布，尚未算 done 的项 */
            val postProcessing: Long? = null,
            val bytesTotal: Long? = null,
            val bytesDone: Long? = null,
            val updatedAt: Long? = null
        )

        /** 单条下载项：state 取值 pending|active|planned|done|skip|conflict|failed|quarantined */
        data class DownloadItem(
            val pathHash: String? = null,
            /** v2.1：basename，仅用于显示；缺省时展示层回退 path_hash 前 8 位 */
            val name: String? = null,
            val state: String? = null,
            val size: Long? = null,
            val bytes: Long? = null,
            val attempts: Long? = null,
            val nextAt: Long? = null,
            val reason: String? = null,
            val updatedAt: Long? = null,
            /** v2.2：相对主存储根的 POSIX 相对路径，仅用于本地缩略图解码 */
            val rel: String? = null
        )
    }

    /**
     * 上传车道的聚合快照（{@code upload} 对象，与 {@code download} 的计数同形）。
     *
     * <p>引擎按 >=500ms 窗口采样 [speedBps]；[bytesDone]/[bytesTotal] 是本轮上传的字节总量，
     * 用来画总进度条。旧引擎缺这个对象时展示层从 {@code items[]} 聚合，不会报错。
     */
    data class Upload(
        val running: Long? = null,
        val queued: Long? = null,
        val done: Long? = null,
        val failed: Long? = null,
        val skipped: Long? = null,
        /** 上传 body 已 100%、响应/写后校验/账本仍在后台进行 */
        val postProcessing: Long? = null,
        val bytesDone: Long? = null,
        val bytesTotal: Long? = null,
        val speedBps: Long? = null
    )

    /**
     * P1a 事件触发器的只读状态。
     *
     * <p>[hooksActive] 是"观察线程当前看到 >=1 个钩子"，[hooksInstalled] 是钩子层的原始报告；
     * 两个都为 0 但 [offReason] 非空 = 试过且失败，而不是"没开"。
     */
    data class P1a(
        val enabled: Boolean? = null,
        val dryRun: Boolean? = null,
        val watchOk: Boolean? = null,
        val hooksActive: Boolean? = null,
        val hooksInstalled: Long? = null,
        val versionOk: Boolean? = null,
        val events: Long? = null,
        val suppressed: Long? = null,
        val walEvents: Long? = null,
        val queries: Long? = null,
        val callbackCalls: List<Long> = emptyList(),
        val lastEventAt: Long? = null,
        val localFlag0Count: Long? = null,
        val lastSource: String? = null,
        val lastReason: String? = null,
        val snapshotOk: Boolean? = null,
        val snapshotError: String? = null,
        val offReason: String? = null
    )

    /** P1c（删除观察 / 回收站计划）的只读计数；本阶段永远 dry-run，没有搬运器 */
    data class P1c(
        val enabled: Boolean? = null,
        val dryRun: Boolean? = null,
        val watchOk: Boolean? = null,
        val schemaOk: Boolean? = null,
        val observed: Long? = null,
        val planned: Long? = null,
        val skippedLocalOnly: Long? = null,
        val skippedNoRemote: Long? = null,
        val skippedLocalPresent: Long? = null,
        val uncertain: Long? = null,
        val duplicates: Long? = null,
        val queries: Long? = null,
        val lastEventAt: Long? = null,
        val lastAction: String? = null,
        val lastReason: String? = null,
        val snapshotOk: Boolean? = null,
        val snapshotError: String? = null,
        val offReason: String? = null
    )

    /**
     * P2.8 空间优化（原生瘦身）的一次运行快照。
     *
     * <p>state 取值：disabled（开关没开）| idle（还没跑过）| running | done | cancelled | failed。
     * [reclaimed] 是累计已释放的字节数（orig_size - preview_size 之和），只统计**当前仍处于
     * SLIMMED** 的记录，恢复原图后会减少 —— 它不是"历史总节省"。
     *
     * <p>items 只给 path_hash，没有本机路径；恢复原图需要路径，由 App 侧让用户从相册挑
     * （见 [NativeControlRequest.PATH_FIELD]），不从这份状态里反推。
     */
    data class Slim(
        val enabled: Boolean? = null,
        val dryRun: Boolean? = null,
        val state: String? = null,
        val scanned: Long? = null,
        val candidates: Long? = null,
        val planned: Long? = null,
        val slimmed: Long? = null,
        val skipped: Long? = null,
        val failed: Long? = null,
        val restored: Long? = null,
        val bytesBefore: Long? = null,
        val bytesAfter: Long? = null,
        val reclaimed: Long? = null,
        val updatedAt: Long? = null,
        /** 引擎侧短码（config_invalid / ledger / remote_get ...）；成功时缺省 */
        val error: String? = null,
        val items: List<SlimItem> = emptyList()
    ) {
        /** 单条瘦身项：path_hash 是给"这条是哪张"的唯一标识，不含本机路径 */
        data class SlimItem(
            val pathHash: String? = null,
            val state: String? = null,
            val origSize: Long? = null,
            val previewSize: Long? = null,
            val saved: Long? = null,
            val reason: String? = null,
            val updatedAt: Long? = null
        )
    }

    /**
     * 一张已经写回本机的原图。
     *
     * <p>[path] 是 /status 里唯一会出现的本机路径（合同明确凭据/URL 绝不返回），
     * 展示层只用它调 MediaScanner；[pathHash] 与 [at] 一起构成去重键，
     * 所以同一个 path 在引擎侧重写一次也不会被当成新文件重复扫。
     */
    data class Restored(
        val path: String? = null,
        val pathHash: String? = null,
        val size: Long? = null,
        val at: Long? = null
    )
}

/** {@code GET /health} 的结果：只用于锁定端口，字段可以比 /status 少 */
data class NativeHealth(
    val engine: String,
    val api: Int,
    val pid: Int? = null,
    val uptimeS: Long? = null,
    val mode: String? = null
)
