package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.BackupMode
import com.tongluosao.gallerysync.core.Config
import com.tongluosao.gallerysync.core.AlbumScope
import com.tongluosao.gallerysync.core.EngineConfig

/**
 * 把界面上的一次设置动作翻译成 {@code config.json} 的增量修改。
 *
 * <p>为什么单独抽成纯函数：config.json 是引擎唯一的输入（见 {@code core/guard.h} 的 schema），
 * 写错一个键就是"设置看起来存了、引擎读不到"。合并规则必须可单测、可回放，不能藏在
 * Composable 或 IO 回调里。
 *
 * <p>三条铁律：
 * <ol>
 *   <li><b>永不删键</b>：文档是从相册里读出来的，里面可能有 P2.5 的 {@code text_rules}、
 *       P2.6 的 {@code probe.a_max}、t4 正在加的 {@code p3.*}。只做"复制 + 覆盖我负责的键"，
 *       其余原样带出去；</li>
 *   <li><b>空值不覆盖</b>：界面上没填的 URL/账号/密码不能把引擎里已有的值抹成空串 ——
 *       那等于把已配好的备份悄悄关掉；</li>
 *   <li>恢复开启时保留恢复模式，关闭后按备份开关和 WebDAV 地址选择模式。</li>
 * </ol>
 */
object SettingsMirror {

    const val SECTION_WEBDAV = "webdav"
    const val SECTION_UPLOAD = "upload"
    const val SECTION_EVENTS = "events"
    const val SECTION_TRASH = "trash"
    const val SECTION_DOWNLOAD = "download"
    const val SECTION_RESTORE = "restore"
    const val SECTION_SLIM = "slim"
    const val SECTION_PATCH = "patch"
    const val SECTION_PROBE = "probe"
    const val SECTION_SCAN = "scan"

    /**
     * P3.1 / P3.3 的调试节，键名照抄引擎侧（{@code orig_open_hook.h} 的 {@code p31.*}、
     * {@code video_play_probe.h} 的 {@code p33.*}）。
     *
     * <p>两个节和演练模式都默认关闭：界面把它们放在"高级与调试"里而不是首页，
     * 就是因为打开之后的每一次 open(2) 都走拦截路径，不能当日常开关。
     */
    const val SECTION_P31 = "p31"
    const val SECTION_P33 = "p33"

    const val KEY_URL = "url"
    const val KEY_ROOT = "root"
    const val KEY_USER = "user"
    const val KEY_PASS = "pass"
    const val KEY_WIFI_ONLY = "wifi_only"
    const val KEY_CONCURRENCY = "concurrency"
    const val KEY_MAX_BYTES = "max_file_bytes"
    const val KEY_AUTO_DOWNLOAD = "auto_download"
    const val KEY_ENABLED = "enabled"
    const val KEY_WATCH = "watch"
    const val KEY_PREVIEW_ONLY = "preview_only"

    /**
     * 云端同步保存高清预览图：{@code slim.upload_preview}。
     *
     * <p>与 {@link KEY_PREVIEW_ONLY} 是一对方向相反的开关：一个管"从云端取回的图"，一个管
     * "做完空间优化后往云端留一份 2560px 预览图"。省流量闭环靠的就是后者 —— 换机恢复时
     * 云端已经有高清缩略图，不必把原图整份拉回来。
     */
    const val KEY_UPLOAD_PREVIEW = "upload_preview"

    /**
     * 空间优化的相册白名单：{@code slim.albums}。
     *
     * <p>引擎按 storage_root 前缀匹配，条目可以是 {@code DCIM/Camera} 这样的相对路径，
     * 也可以是绝对路径；空数组的含义是"整个根"。App 不定义白名单，只负责把测试脚本
     * 留下的残留项清掉（见 [EngineConfig.sanitizeAlbums]）——那些相册在新机器上根本不存在，
     * 留着会让空间优化一个文件都扫不到。
     */
    const val KEY_ALBUMS = "albums"

    const val KEY_DRY_RUN = "dry_run"
    const val KEY_TEXT = "text"
    const val KEY_C_GOT = "c_got"

    /**
     * P1b 下载落点：{@code download.mode}。
     *
     * <p>引擎的默认值是 {@code album}（原位写回 DCIM/Camera），但配置是别的工具/旧版本
     * 写下的，缺这个键时引擎会走它自己的缺省 —— 界面每次写 download 节都必须显式落一句话，
     * 否则用户改了别的开关后，落点可能悄悄回到旧的 mirror 目录（t2 与引擎侧对齐的契约）。
     */
    const val KEY_MODE = "mode"

    const val MODE_READ_ONLY = "read_only"
    const val MODE_UPLOAD = "upload"

    /** 原位下载：写回相册原目录（DCIM/Camera），不建镜像目录 */
    const val MODE_ALBUM = "album"

    /** 界面这一次"保存"要带进 config.json 的值；空串表示"别动引擎里已有的" */
    data class Snapshot(
        val baseUrl: String = "",
        val username: String = "",
        val password: String = "",
        val remoteRoot: String = "",
        val wifiOnly: Boolean = true,
        val uploadConcurrency: Int = 3,
        val downloadConcurrency: Int = 8,
        val maxUploadBytes: Long = 0L,
        val autoDownload: Boolean = Config.DEFAULT_AUTO_DOWNLOAD,
        val trashSync: Boolean = Config.DEFAULT_TRASH_SYNC_ENABLED,
        /**
         * "换机只下预览图"；{@code null} 表示这次不动引擎里已有的值。
         *
         * <p>这个键只在 config.json 里有（界面上的那一行是纯镜像开关，不落
         * SharedPreferences），所以 [SettingsModel.snapshot] 传 null —— 否则每次
         * 写别的设置都会顺手把它抹成 false。
         */
        val previewOnly: Boolean? = null,
        val slimEnabled: Boolean = Config.DEFAULT_SLIM_ENABLED,
        /**
         * "云端同步保存高清预览图"；{@code null} 表示这次不动引擎里已有的键。
         *
         * <p>键在 {@code slim.upload_preview}，节里还有引擎自己的 {@code dry_run} /
         * {@code preview_max_edge}，所以只覆盖自己那一个键，别的原样带出去。
         */
        val uploadPreview: Boolean? = Config.DEFAULT_SLIM_UPLOAD_PREVIEW,
        val backupEnabled: Boolean = Config.DEFAULT_BACKUP_ENABLED
    )

    /**
     * 全量映射：备份与恢复那几个主开关一次写完。
     *
     * <p>返回新文档；不修改入参（入参可能正被其它界面状态持有）。
     */
    fun merge(document: Map<String, Any?>?, snapshot: Snapshot): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(document ?: emptyMap())

        val webdav = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_WEBDAV))
        val oldUrl = webdav[KEY_URL]
        val oldRoot = webdav[KEY_ROOT]
        val oldUser = webdav[KEY_USER]
        putIfPresent(webdav, KEY_URL, snapshot.baseUrl.trim())
        // Never carry credentials from another server/account into a new one.
        if (oldUrl != webdav[KEY_URL]) webdav[KEY_USER] = snapshot.username
        if (oldUrl != webdav[KEY_URL] || (snapshot.username.isNotBlank() && oldUser != snapshot.username)) {
            webdav[KEY_PASS] = snapshot.password
        }
        putIfPresent(webdav, KEY_USER, snapshot.username)
        putIfPresent(webdav, KEY_PASS, snapshot.password)
        if (snapshot.remoteRoot.isNotBlank()) webdav[KEY_ROOT] = normalizeRoot(snapshot.remoteRoot)
        out[SECTION_WEBDAV] = webdav

        val upload = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_UPLOAD))
        if (oldUrl != null && (oldUrl != webdav[KEY_URL] || oldRoot != webdav[KEY_ROOT] ||
                oldUser != webdav[KEY_USER])) bumpRecheck(upload)
        upload.putIfAbsent("max_files_per_run", 0)
        upload[KEY_WIFI_ONLY] = snapshot.wifiOnly
        upload[KEY_CONCURRENCY] = snapshot.uploadConcurrency.coerceIn(MIN_CONCURRENCY, MAX_UPLOAD_CONCURRENCY)
        // Earlier builds wrote the per-file slider into the per-round budget.
        if (KEY_MAX_BYTES !in upload && (upload["max_bytes_per_run"] as? Number)?.toLong() ==
            snapshot.maxUploadBytes) upload["max_bytes_per_run"] = 0L
        upload[KEY_MAX_BYTES] = snapshot.maxUploadBytes.coerceAtLeast(0L)
        out[SECTION_UPLOAD] = upload

        // P1a：相册自己的下载事件（events.auto_download；旧键 events.enabled 引擎仍兼容读取）。
        // 事件只说明"有人想下载"，真正下字节还要 P1b 的 download.enabled —— 两个键同开同关，
        // 否则界面显示"自动补齐已开"，引擎侧却连队列都没建（H4 实测的缺口）。
        val events = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_EVENTS))
        events[KEY_AUTO_DOWNLOAD] = snapshot.autoDownload
        out[SECTION_EVENTS] = events

        val download = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_DOWNLOAD))
        download[KEY_ENABLED] = snapshot.autoDownload
        // 并行路数必须和引擎 download.concurrency 对齐：缺这个键时引擎只按 1 路跑。
        download[KEY_CONCURRENCY] = snapshot.downloadConcurrency.coerceIn(MIN_CONCURRENCY, MAX_DOWNLOAD_CONCURRENCY)
        // dry_run 不再作为界面开关暴露，默认关闭；每次写这一节都固定落 false。
        download[KEY_DRY_RUN] = false
        // 落点必须显式写：原位 album 是界面与引擎的契约（镜像目录只作冲突兜底）。
        // 用户手改过别的模式（mirror 等）时保留他的选择 —— 界面不许改回去
        download[KEY_MODE] = downloadMode(download[KEY_MODE] as? String)
        out[SECTION_DOWNLOAD] = download

        // P1c：删除观察 + 远端 MOVE 进回收站。dry_run 不再作为用户开关，固定落 false。
        val trash = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_TRASH))
        if (!snapshot.trashSync) {
            trash.remove("since_ms")
        } else if (trash[KEY_WATCH] != true || (trash["since_ms"] as? Number)?.toLong()?.let { it > 0 } != true) {
            trash["since_ms"] = System.currentTimeMillis()
        }
        trash[KEY_WATCH] = snapshot.trashSync
        trash[KEY_DRY_RUN] = false
        out[SECTION_TRASH] = trash

        val restore = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_RESTORE))
        snapshot.previewOnly?.let { restore[KEY_PREVIEW_ONLY] = it }
        restore.putIfAbsent(KEY_PREVIEW_ONLY, Config.DEFAULT_RESTORE_PREVIEW_ONLY)
        restore.putIfAbsent(KEY_ENABLED, false)
        restore[KEY_DRY_RUN] = false
        out[SECTION_RESTORE] = restore

        // 扫描是备份这一侧的前置：mode=upload 而 scan.enabled 没开时引擎根本不扫相册，
        // 界面看着在备份、实际一个文件都不会进队列（H4 实测的缺口）。它跟主开关走。
        val scan = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_SCAN))
        scan[KEY_ENABLED] = snapshot.backupEnabled && BackupMode.ready(webdav[KEY_URL] as? String)
        out[SECTION_SCAN] = scan

        val slim = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_SLIM))
        slim[KEY_ENABLED] = snapshot.slimEnabled
        slim[KEY_DRY_RUN] = false
        snapshot.uploadPreview?.let { slim[KEY_UPLOAD_PREVIEW] = it }
        // 白名单只清测试残留：App 不定义策略，但也不能把 "DCIM/P28Real" 这类验收脚本的
        // 遗留目录当成人配的策略带出去。
        EngineConfig.sanitizeAlbums(slim[KEY_ALBUMS])?.let { slim[KEY_ALBUMS] = it }
        out[SECTION_SLIM] = slim

        // 其余历史节里的 dry_run（含 patch 的 text_dry_run / 嵌套 text.dry_run）也归一为
        // false：普通设置没有演练开关，不能让旧文档的 true 悄悄把引擎留在演练模式。
        out.putIfAbsent("version", 1L)
        val meta = LinkedHashMap(sectionOf(out, "meta"))
        for (key in listOf(KEY_ENABLED, "backfill_enabled", "restore_enabled")) meta.putIfAbsent(key, true)
        out["meta"] = meta
        for (section in listOf(SECTION_PATCH, SECTION_PROBE, SECTION_P31, SECTION_P33)) {
            out.putIfAbsent(section, mapOf(KEY_ENABLED to false))
            val node = out[section] as? Map<*, *> ?: continue
            val copy = LinkedHashMap<String, Any?>()
            for ((key, value) in node) copy[key as String] = value
            copy[KEY_DRY_RUN] = false
            if (section == SECTION_PATCH) {
                copy["text_dry_run"] = false
                val text = copy["text"] as? Map<*, *>
                if (text != null) {
                    val nested = LinkedHashMap<String, Any?>()
                    for ((key, value) in text) nested[key as String] = value
                    nested[KEY_DRY_RUN] = false
                    copy["text"] = nested
                }
            }
            out[section] = copy
        }

        BackupMode.apply(out)
        return out
    }

    /** Changing an unrelated option must not resume an explicitly paused device. */
    fun updateOptions(document: Map<String, Any?>?, snapshot: Snapshot): Map<String, Any?> {
        val paused = document?.get(KEY_MODE) == MODE_READ_ONLY &&
            !bool(document, SECTION_SCAN, KEY_ENABLED) &&
            BackupMode.ready(string(document, SECTION_WEBDAV, KEY_URL))
        return merge(document, if (paused) snapshot.copy(backupEnabled = false) else snapshot)
    }

    /** Explicit server edits allow clearing credentials, unlike partial switch updates. */
    fun serverEdit(document: Map<String, Any?>?, snapshot: Snapshot): Map<String, Any?> {
        val merged = merge(document, snapshot)
        val webdav = LinkedHashMap(sectionOf(merged, SECTION_WEBDAV))
        val accountCleared = !(webdav[KEY_USER] as? String).isNullOrBlank() && snapshot.username.isBlank()
        webdav[KEY_URL] = snapshot.baseUrl
        webdav[KEY_USER] = snapshot.username
        webdav[KEY_PASS] = snapshot.password
        val out = LinkedHashMap(merged)
        out[SECTION_WEBDAV] = webdav
        if (accountCleared) {
            val upload = LinkedHashMap(sectionOf(out, SECTION_UPLOAD))
            bumpRecheck(upload)
            out[SECTION_UPLOAD] = upload
        }
        if (!BackupMode.ready(snapshot.baseUrl)) {
            out[SECTION_SCAN] = sectionOf(out, SECTION_SCAN) + (KEY_ENABLED to false)
            BackupMode.apply(out)
        }
        return out
    }

    /** Startup migration does not override a deliberately paused installation. */
    fun initialize(document: Map<String, Any?>?, snapshot: Snapshot): Map<String, Any?>? {
        if (bool(document, SECTION_RESTORE, KEY_ENABLED)) return document
        if (BackupMode.restoring(document?.get(KEY_MODE))) {
            val out = LinkedHashMap(document.orEmpty())
            val ready = BackupMode.ready(string(out, SECTION_WEBDAV, KEY_URL))
            out[SECTION_SCAN] = sectionOf(out, SECTION_SCAN) + (KEY_ENABLED to (ready && snapshot.backupEnabled))
            BackupMode.apply(out)
            return out
        }
        if (document?.get(KEY_MODE) != null || !BackupMode.ready(snapshot.baseUrl)) return document
        if (string(document, SECTION_WEBDAV, KEY_URL) != null) return document
        return merge(document, snapshot)
    }

    private fun bumpRecheck(upload: MutableMap<String, Any?>) {
        val old = (upload["recheck_id"] as? Number)?.toLong() ?: 0L
        upload["recheck_id"] = if (old == Long.MAX_VALUE) 1L else old + 1L
    }

    fun recheck(document: Map<String, Any?>?): Map<String, Any?> {
        val upload = LinkedHashMap(sectionOf(document.orEmpty(), SECTION_UPLOAD))
        bumpRecheck(upload)
        // A recheck must never force overwrite of an existing remote object.
        upload["overwrite"] = false
        return document.orEmpty() + (SECTION_UPLOAD to upload)
    }

    /**
     * 下载落点：缺省/空串一律落 {@code album}（原位），显式写过的自定义模式原样保留。
     *
     * <p>为什么不是"每次都强制 album"：config.json 是用户资产，有人把落点改成 mirror
     * 是为了避开相册重复项；界面只该补默认值，不该抹掉他的选择。
     */
    fun downloadMode(current: String?): String {
        val mode = current?.trim()
        return if (mode.isNullOrEmpty()) MODE_ALBUM else mode
    }

    /** 读一个布尔开关；节或键缺失都用默认值，不让界面显示"关"却不知真值 */
    fun bool(document: Map<String, Any?>?, section: String, key: String, fallback: Boolean = false): Boolean {
        val node = document?.get(section) as? Map<*, *> ?: return fallback
        return when (val value = node[key]) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.equals("true", ignoreCase = true) || value == "1"
            else -> fallback
        }
    }

    /** 读一个字符串（P2.5 的 {@code patch.text} 这类） */
    fun string(document: Map<String, Any?>?, section: String, key: String): String? {
        val node = document?.get(section) as? Map<*, *> ?: return null
        return node[key] as? String
    }

    /**
     * 相册勾选落盘：把同一份相对相册列表写进 {@code scan.albums} 与 {@code slim.albums}，
     * 让上传范围和空间优化范围永远一致（空数组 = 一个相册都不选）。
     */
    fun mergeAlbumScope(document: Map<String, Any?>?, albums: List<String>): Map<String, Any?> {
        val clean = AlbumScope.sanitizeRelative(albums)
        val out = LinkedHashMap<String, Any?>(document ?: emptyMap())
        val scan = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_SCAN))
        scan[KEY_ALBUMS] = clean
        out[SECTION_SCAN] = scan
        val slim = LinkedHashMap<String, Any?>(sectionOf(out, SECTION_SLIM))
        slim[KEY_ALBUMS] = clean
        out[SECTION_SLIM] = slim
        return out
    }

    /** 单个开关：给"高级与调试"里那些逐项拨的键用（P2.5 / P2.6 / P3.1 / P3.3） */
    fun mergeBool(document: Map<String, Any?>?, section: String, key: String, value: Boolean): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(document ?: emptyMap())
        val node = LinkedHashMap<String, Any?>(sectionOf(out, section))
        node[key] = value
        // 这些节的历史配置可能带 dry_run=true；普通设置不再提供演练开关，顺手归一为 false。
        if (section == SECTION_PATCH || section == SECTION_PROBE || section == SECTION_P31) {
            node[KEY_DRY_RUN] = false
        }
        out[section] = node
        return out
    }

    /** 单个字符串：P2.5 的文案改写需要写文本，用同一条"保留未知键"的路径 */
    fun mergeString(document: Map<String, Any?>?, section: String, key: String, value: String): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(document ?: emptyMap())
        val node = LinkedHashMap<String, Any?>(sectionOf(out, section))
        node[key] = value
        out[section] = node
        return out
    }

    const val MIN_CONCURRENCY = 1
    /** upload.concurrency 上限，与 Config.MAX_UPLOAD_CONCURRENCY / 引擎 guard 一致 */
    const val MAX_UPLOAD_CONCURRENCY = 8
    /** download.concurrency 上限，与 Config.MAX_DOWNLOAD_CONCURRENCY / 引擎 guard 一致 */
    const val MAX_DOWNLOAD_CONCURRENCY = 16
    const val MAX_CONCURRENCY = MAX_UPLOAD_CONCURRENCY

    private fun sectionOf(document: Map<String, Any?>, section: String): Map<String, Any?> {
        val node = document[section] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Any?>(node.size)
        for ((key, value) in node) {
            if (key is String) out[key] = value
        }
        return out
    }

    private fun putIfPresent(section: MutableMap<String, Any?>, key: String, value: String) {
        if (value.isNotBlank()) section[key] = value
    }

    /** 远端目录统一成 "/xxx" 形式：引擎按它拼 URL，多了斜杠就会打到 404 */
    fun normalizeRoot(root: String): String {
        val trimmed = root.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val withLeading = if (trimmed.startsWith("/")) trimmed else "/" + trimmed
        return withLeading.trimEnd('/')
    }
}
