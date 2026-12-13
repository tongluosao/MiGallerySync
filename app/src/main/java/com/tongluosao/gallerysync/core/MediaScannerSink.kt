package com.tongluosao.gallerysync.core

import android.content.Context
import android.media.MediaScannerConnection

/**
 * 把恢复出来的原图交给系统相册索引（P0 验收里的"相册立即可见"）。
 *
 * <p>为什么是 MediaScanner 而不是自己往相册数据库里插行：插行要读相册的私有表、
 * 要跟它的 schema 版本对齐，相册一升级就可能写坏。MediaScanner 是系统提供的公开
 * 入口，相册自己也是靠它感知外部文件的 —— 代价只是它异步，图会晚几百毫秒出现，
 * 而"晚一点出现"远好过"版本一变就写坏数据库"。
 *
 * <p>整条链路绝不能把异常抛给轮询循环：一次扫描失败只该丢一条索引请求，
 * 不该让状态卡停在"未探测到引擎"上。所以这里兜住 Throwable 并只记一行日志
 * （日志里只有条数，没有路径 —— 路径属于用户隐私，不进日志）。
 */
class MediaScannerSink(private val context: Context) : RestoredMediaScanner {

    private val appContext: Context = context.applicationContext ?: context

    override fun scan(paths: List<String>) {
        if (paths.isEmpty()) return
        try {
            MediaScannerConnection.scanFile(appContext, paths.toTypedArray(), null, null)
        } catch (unexpected: Throwable) {
            Logger.w("event=media_scan_failed count=" + paths.size, unexpected)
        }
    }
}
