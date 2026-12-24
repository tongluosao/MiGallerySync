package com.tongluosao.gallerysync.core

/**
 * 模块 App 负责的那部分 config.json（引擎侧 P1a/P1b/P1c 开关 + 扫描根）。
 *
 * <p>为什么由 App 写：这些开关原本只能手工改 {@code /data/data/com.miui.gallery/files/mgs/config.json}，
 * 而 P2 要给出"完整控制面"。写回时**只替换下面五节**，其它顶层键与同节内的未知键原样保留 ——
 * 引擎的配置是人和 App 共写的，谁都不该把对方刚加的键抹掉。
 *
 * <p>取值与 guard.cpp 的解析保持同一套键名：events.auto_download、trash.watch、
 * download.enabled/dry_run、scan.enabled/dirs、slim.enabled/dry_run。
 */
data class EngineConfig(
    /** P1a：相册下载事件触发 P1b（events.auto_download） */
    val autoDownload: Boolean = false,
    /** P1b：下载队列总开关（download.enabled）；默认关，打开后才会建队列 */
    val downloadEnabled: Boolean = false,
    // dry_run 不再作为界面开关暴露；写回时固定为 false（默认关闭演练）。
    /** P1c：删除同步（trash.watch），仅处理启用后的记录 */
    val trashWatch: Boolean = false,
    /** 扫描：是否启用本地扫描（scan.enabled） */
    val scanEnabled: Boolean = false,
    /** 扫描根（scan.dirs）；空列表 = 用引擎默认的相册目录 */
    val scanDirs: List<String> = emptyList(),
    /** P2.8 空间优化总开关（slim.enabled）；默认关，关着时 slim_now 会被引擎拒 */
    val slimEnabled: Boolean = false
) {

    /**
     * 把本对象写回文档，返回一份新的 LinkedHashMap。
     *
     * <p>顺序沿用原文档：先原样搬运已有键，再就地替换四节，最后补上原文档里没有的节。
     * 这样"读进来改一节再写回去"不会把用户手改过的文件按字母序打乱。
     */
    fun mergeInto(document: Map<String, Any?>?): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>(document?.size?.plus(4) ?: 8)
        document?.let { out.putAll(it) }
        out[SECTION_EVENTS] = mergeSection(eventsSection(), document?.get(SECTION_EVENTS))
        val trash = mergeSection(trashSection(), document?.get(SECTION_TRASH))
        if (!trashWatch) {
            trash.remove("since_ms")
        } else if (!fromDocument(document).trashWatch || ((trash["since_ms"] as? Number)?.toLong() ?: 0L) <= 0L) {
            trash["since_ms"] = System.currentTimeMillis()
        }
        if (trashWatch) trash.putIfAbsent("dry_run", false)
        out[SECTION_TRASH] = trash
        out[SECTION_DOWNLOAD] = mergeSection(downloadSection(), document?.get(SECTION_DOWNLOAD))
        out[SECTION_SCAN] = mergeSection(scanSection(), document?.get(SECTION_SCAN))
        val slim = mergeSection(slimSection(), document?.get(SECTION_SLIM))
        // 白名单只清理测试残留，条目本身（人配的相册）原样保留：见 sanitizeAlbums。
        sanitizeAlbums(slim[KEY_ALBUMS])?.let { slim[KEY_ALBUMS] = it }
        out[SECTION_SLIM] = slim
        if (scanEnabled != fromDocument(document).scanEnabled || out["mode"] == null) {
            BackupMode.apply(out)
        }
        return out
    }

    /** events 节：auto_download 与历史键 enabled 写同一个值，避免两键相左 */
    fun eventsSection(): LinkedHashMap<String, Any?> = linkedMapOf(
        KEY_AUTO_DOWNLOAD to autoDownload,
        LEGACY_ENABLED to autoDownload
    )

    fun trashSection(): LinkedHashMap<String, Any?> = linkedMapOf(
        KEY_WATCH to trashWatch,
        LEGACY_ENABLED to trashWatch
    )

    fun downloadSection(): LinkedHashMap<String, Any?> = linkedMapOf(
        LEGACY_ENABLED to downloadEnabled,
        KEY_DRY_RUN to false
    )

    fun scanSection(): LinkedHashMap<String, Any?> = linkedMapOf(
        LEGACY_ENABLED to scanEnabled,
        KEY_DIRS to scanDirs.toList()
    )

    /**
     * slim 节只写 App 负责的两个开关：min_age_days/min_bytes/albums 等策略键
     * 留给人手调，mergeSection 会把它们原样带回去。
     */
    fun slimSection(): LinkedHashMap<String, Any?> = linkedMapOf(
        LEGACY_ENABLED to slimEnabled,
        KEY_DRY_RUN to false
    )

    /** 同节内的未知键必须保留：引擎将来加的键不能被 App 一次保存抹掉 */
    private fun mergeSection(
        updates: Map<String, Any?>,
        existing: Any?
    ): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        (existing as? Map<*, *>)?.forEach { (key, value) ->
            if (key is String) out[key] = value
        }
        out.putAll(updates)
        return out
    }

    companion object {
        const val SECTION_EVENTS = "events"
        const val SECTION_TRASH = "trash"
        const val SECTION_DOWNLOAD = "download"
        const val SECTION_SCAN = "scan"
        const val SECTION_SLIM = "slim"
        const val KEY_AUTO_DOWNLOAD = "auto_download"
        const val KEY_WATCH = "watch"
        const val KEY_DRY_RUN = "dry_run"
        const val KEY_DIRS = "dirs"
        const val KEY_ALBUMS = "albums"
        const val LEGACY_ENABLED = "enabled"

        /** 扫描根最多接受这么多条：再多就不是"配置"而是把引擎拖死的清单 */
        const val MAX_SCAN_DIRS = 16

        fun fromDocument(document: Map<String, Any?>?): EngineConfig {
            val events = section(document, SECTION_EVENTS)
            val trash = section(document, SECTION_TRASH)
            val download = section(document, SECTION_DOWNLOAD)
            val scan = section(document, SECTION_SCAN)
            val slim = section(document, SECTION_SLIM)
            return EngineConfig(
                autoDownload = boolOf(events, KEY_AUTO_DOWNLOAD) ?: boolOf(events, LEGACY_ENABLED) ?: false,
                downloadEnabled = boolOf(download, LEGACY_ENABLED) ?: false,
                trashWatch = boolOf(trash, KEY_WATCH) ?: boolOf(trash, LEGACY_ENABLED) ?: false,
                scanEnabled = boolOf(scan, LEGACY_ENABLED) ?: false,
                scanDirs = dirs(scan?.get(KEY_DIRS)),
                slimEnabled = boolOf(slim, LEGACY_ENABLED) ?: false
            )
        }

        /**
         * 文本输入框 → 扫描根列表：换行或逗号分隔，去空白、去重、保持输入顺序，
         * 只接受绝对路径（含 ".." 的一律丢弃 —— 那是配置片段，不是目录）。
         */
        fun parseDirs(text: String): List<String> {
            val out = ArrayList<String>(4)
            for (raw in text.split(',', '\n', '\r')) {
                val path = raw.trim()
                if (path.isEmpty()) continue
                if (!path.startsWith("/") || path.contains("..")) continue
                if (out.contains(path)) continue
                out += path
                if (out.size >= MAX_SCAN_DIRS) break
            }
            return out
        }

        fun formatDirs(dirs: List<String>): String = dirs.joinToString("\n")

        /**
         * 测试遗留的相册名。
         *
         * <p>H4 验收脚本会往 {@code slim.albums} 里写 {@code ["DCIM/P28Real"]} 这类白名单，
         * 跑完不还原。它们在新机器上根本不存在，留着等于让空间优化一个文件都扫不到 ——
         * 所以保存设置时按名字清掉，而人配的相册一条都不动。
         */
        private val TEST_ALBUM_NAME =
            Regex("^(?:p28real|p28test|f4test)(?:[_-].*)?$", RegexOption.IGNORE_CASE)

        /** 条目是否测试遗留相册（相对/绝对路径都按最后一段的名字判定） */
        fun isTestAlbum(entry: String): Boolean {
            val name = entry.trim().trimEnd('/').substringAfterLast('/')
            return name.isNotEmpty() && TEST_ALBUM_NAME.matches(name)
        }

        /**
         * 过滤 {@code slim.albums} 的测试残留项。
         *
         * <p>返回 {@code null} 表示原值不是数组（此时不该凭空造一个键）；是数组时按原顺序
         * 保留非空字符串、去掉测试遗留与重复项。过滤后为空数组也有含义：引擎把空数组当成
         * "整个根"，正好等于验收脚本没写白名单之前的状态。
         */
        fun sanitizeAlbums(value: Any?): List<String>? {
            val raw = value as? List<*> ?: return null
            val out = ArrayList<String>(raw.size)
            for (entry in raw) {
                val path = entry as? String ?: continue
                if (path.isBlank()) continue
                if (isTestAlbum(path)) continue
                if (out.contains(path)) continue
                out += path
            }
            return out
        }

        private fun section(document: Map<String, Any?>?, name: String): Map<*, *>? =
            document?.get(name) as? Map<*, *>

        private fun boolOf(section: Map<*, *>?, key: String): Boolean? =
            section?.get(key) as? Boolean

        private fun dirs(value: Any?): List<String> {
            val raw = value as? List<*> ?: return emptyList()
            val out = ArrayList<String>(raw.size)
            for (entry in raw) {
                val path = entry as? String ?: continue
                if (!path.startsWith("/") || path.contains("..")) continue
                if (out.contains(path)) continue
                out += path
                if (out.size >= MAX_SCAN_DIRS) break
            }
            return out
        }
    }
}
