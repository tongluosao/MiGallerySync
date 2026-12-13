package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeControlRequest
import com.tongluosao.gallerysync.core.NativeEngineStatus

/**
 * P2.8 空间优化（原生瘦身）的展示模型 —— 纯 Kotlin，JVM 单测直接覆盖。
 *
 * <p>与 [NativeDownloads] 同一套约定：数据只来自 /status 的 {@code slim} 对象，
 * "可用"（引擎上报了这个段）与"已启用"（slim.enabled）是两件事；旧引擎没有这个段时
 * 显示一句"未上报"，而不是把 0 当成结果。
 *
 * <p>为什么不在卡片里判断按钮能不能点：判断逻辑必须是纯函数才测得出来；
 * 渲染层只负责把 [View.canSlimNow]/[View.canRestore] 画成 enabled/disabled。
 */
object NativeSlim {

    /** 卡片该说哪句话：连不上引擎 / 旧引擎 / 引擎没上报 slim 段 / 有数据 */
    enum class Hint { OFFLINE, OLD_ENGINE, NO_SLIM, READY }

    fun hint(status: NativeEngineStatus?): Hint = when {
        status == null -> Hint.OFFLINE
        status.api < 2 -> Hint.OLD_ENGINE
        status.slim == null -> Hint.NO_SLIM
        else -> Hint.READY
    }

    /** 一条瘦身项：只有 path_hash 的后缀用于对照，展示层不做路径猜测 */
    data class Row(
        val pathHash: String,
        val state: String?,
        val origSize: Long?,
        val previewSize: Long?,
        val saved: Long?,
        val reason: String?,
        val updatedAt: Long?
    ) {
        /** 行尾的短标识：path_hash 前 4 + 后 4，够在列表里认出同一张，又不还原路径 */
        val shortHash: String
            get() = if (pathHash.length > 9) {
                pathHash.take(4) + "…" + pathHash.takeLast(4)
            } else {
                pathHash
            }
    }

    data class View(
        /** 引擎上报了 slim 段：控制面可以试 */
        val available: Boolean,
        /** 协议版本 >= 2（旧引擎没有 slim 段） */
        val supported: Boolean,
        val enabled: Boolean,
        val dryRun: Boolean,
        /** disabled|idle|running|done|cancelled|failed；缺失时为空串 */
        val state: String,
        val running: Boolean,
        val scanned: Long?,
        val candidates: Long?,
        val planned: Long?,
        val slimmed: Long?,
        val skipped: Long?,
        val failed: Long?,
        val restored: Long?,
        /** 当前仍处于 SLIMMED 的记录累计省下的字节（恢复原图后会减少） */
        val reclaimed: Long?,
        /** 上一次运行的输入总量（候选照片的原图字节） */
        val bytesBefore: Long?,
        val error: String?,
        val rows: List<Row>
    ) {
        /** 立即瘦身：开关打开、引擎没在跑 */
        val canSlimNow: Boolean
            get() = available && enabled && !running

        /** 恢复原图：开关打开、引擎没在跑（恢复也要走 WebDAV 下载） */
        val canRestore: Boolean
            get() = available && enabled && !running

        /** 有没有值得显示的一行统计 */
        val hasStats: Boolean
            get() = (reclaimed ?: 0) > 0 || (slimmed ?: 0) > 0 || (restored ?: 0) > 0 ||
                (planned ?: 0) > 0 || (failed ?: 0) > 0
    }

    fun of(status: NativeEngineStatus?): View {
        val supported = status != null && status.api >= 2
        val slim = status?.slim
        return View(
            available = supported && slim != null,
            supported = supported,
            enabled = slim?.enabled == true,
            // 缺省按演练算：没读到 dry_run 时不能让人以为已经在真改文件
            dryRun = slim?.dryRun != false,
            state = slim?.state.orEmpty(),
            running = slim?.state == "running",
            scanned = slim?.scanned,
            candidates = slim?.candidates,
            planned = slim?.planned,
            slimmed = slim?.slimmed,
            skipped = slim?.skipped,
            failed = slim?.failed,
            restored = slim?.restored,
            reclaimed = slim?.reclaimed,
            bytesBefore = slim?.bytesBefore,
            error = slim?.error,
            rows = slim?.items.orEmpty().map {
                Row(
                    pathHash = it.pathHash.orEmpty(),
                    state = it.state,
                    origSize = it.origSize,
                    previewSize = it.previewSize,
                    saved = it.saved,
                    reason = it.reason,
                    updatedAt = it.updatedAt
                )
            }
        )
    }

    /**
     * 恢复目标：单个文件恢复这一张，相册目录恢复整册。
     *
     * <p>只做形状校验（绝对路径、无 ".."、无控制字符），是否在瘦身账本里由引擎判断 ——
     * App 不该假装知道账本内容。空输入返回 null（按钮据此禁用）。
     */
    fun restoreTarget(text: String): String? {
        val path = text.trim()
        if (path.isEmpty()) return null
        return path.takeIf { NativeControlRequest.isSafePath(it) }
    }
}
