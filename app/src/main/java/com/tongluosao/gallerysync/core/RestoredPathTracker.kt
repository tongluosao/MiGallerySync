package com.tongluosao.gallerysync.core

/**
 * 触发相册重新索引的入口。
 *
 * <p>抽成接口有两个好处：去重/过滤这段纯逻辑能在 JVM 单测里真跑；实现层只留一句
 * {@code MediaScannerConnection.scanFile}，出了问题是"没扫到"还是"没决定要扫"一目了然。
 */
fun interface RestoredMediaScanner {

    /** 参数一定是已经过滤、去重过的本机媒体绝对路径 */
    fun scan(paths: List<String>)
}

/**
 * 记住"哪些恢复路径已经送去扫描过"，只把新出现的路径交出去。
 *
 * <p>为什么需要它：/status 的 {@code restore.restored[]} 是"本轮恢复结果"的滚动窗口
 * （上限 32 条、按时间倒序），每 2 秒轮询一次会把同一批路径反复读出来。不去重的话
 * 一张图会被扫几十次 —— 相册里就是几十次重复的索引请求和一次不必要的耗电。
 *
 * <p>容量上限不是为了省内存（几十条路径而已），而是为了**允许重扫**：用户删了相册
 * 里的记录、或者 MediaScanner 那次恰好失败时，隔了很久之后同一路径重新出现仍然能
 * 再扫一遍；如果无上限地记一辈子，模块进程活着期间就永远补不回来了。
 */
class RestoredPathTracker(private val capacity: Int = DEFAULT_CAPACITY) {

    private val seen = LinkedHashSet<String>()

    /** 过滤掉不可扫描的值，返回本次真正新增的路径（保持引擎给的顺序） */
    fun newPaths(paths: Iterable<String?>): List<String> {
        val fresh = ArrayList<String>(4)
        for (raw in paths) {
            val path = raw?.trim()
            if (!isScannable(path)) continue
            if (seen.add(path as String)) {
                fresh.add(path)
                trim()
            }
        }
        return fresh
    }

    fun size(): Int = seen.size

    fun clear() = seen.clear()

    /** 超出容量就丢最早记下的那些（保留最近的，恢复通常是"刚写完就出现"） */
    private fun trim() {
        while (seen.size > capacity && seen.isNotEmpty()) {
            // LinkedHashSet 的迭代顺序就是插入顺序，first() 即最早记下的那条
            seen.remove(seen.first())
        }
    }

    companion object {

        /** 只需要覆盖 /status 的 32 条窗口再留些余量 */
        const val DEFAULT_CAPACITY = 128

        private const val MAX_PATH_LENGTH = 4096

        /**
         * 只接受 /storage/ 下的绝对路径。
         *
         * <p>引擎写回的原图一定落在这里；拒绝其它前缀是防"报文被改坏后把 /data/data/...
         * 交给 MediaScanner"，扫描器对不属于媒体卷的路径只会失败，失败信息还会淹掉日志。
         */
        fun isScannable(path: String?): Boolean {
            if (path.isNullOrEmpty()) return false
            if (path.length > MAX_PATH_LENGTH) return false
            if (!path.startsWith(STORAGE_PREFIX)) return false
            if (path.any { it == '\n' || it == '\r' || it == '\u0000' }) return false
            // ".." 段一律拒绝：即使引擎侧被污染，也不让扫描器跟着跳出媒体卷
            return !path.split('/').contains("..")
        }

        const val STORAGE_PREFIX = "/storage/"
    }
}
