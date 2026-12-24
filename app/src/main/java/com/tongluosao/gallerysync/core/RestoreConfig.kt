package com.tongluosao.gallerysync.core

/** 恢复落点模式。wire 名与引擎 {@code restore.mode} 完全一致，改名即等于改协议 */
enum class RestoreMode(val wire: String) {
    /** 旧配置中的镜像落点，dry_run=false 时也会下载 */
    TEST("test"),

    /** 一律落到镜像目录 DCIM/.mgs-mirror/，不碰相册原路径 */
    MIRROR("mirror"),

    /** 允许把 DCIM/、Pictures/、Movies/ 下的相对路径写回 /storage/emulated/0/ 原位置 */
    ALBUM("album");

    companion object {

        /** 引擎对未知取值的处理是"按 test"，UI 也必须落到同一个默认值上 */
        val DEFAULT = TEST

        /** 展示顺序：从最保守到最激进，用户从下往上点不会一步踩到写原路径 */
        val UI_ORDER = listOf(TEST, MIRROR, ALBUM)

        fun fromWire(value: String?): RestoreMode {
            val wire = value?.trim()
            return UI_ORDER.firstOrNull { it.wire == wire } ?: DEFAULT
        }

        /** 引擎还认的旧值（restore.mode="dcim" + allow_dcim=true 等价 album） */
        const val LEGACY_DCIM = "dcim"

        fun wireValues(): List<String> = UI_ORDER.map { it.wire }
    }
}

/**
 * config.json 里 {@code restore} 节的 Kotlin 侧模型。
 *
 * <p>字段名与引擎一一对应（v2 权威表）：enabled / mode / allow_album / dry_run /
 * auto_download / max_files / max_bytes。UI 只写这一节的"新键"，不写旧键
 * （restore.mode="dcim"、allow_dcim）—— 引擎两侧都认，同时写两套只会让排查时
 * 分不清哪个值真正生效。
 *
 * <p>默认值刻意是"最保守"的一组：关着、test 模式、不许写原路径。
 * dry_run 不再作为用户开关暴露，写回时固定 false（引擎默认也关闭演练）。
 */
data class RestoreConfig(
    val enabled: Boolean = false,
    val mode: RestoreMode = RestoreMode.DEFAULT,
    val allowAlbum: Boolean = false,
    /** P0 引擎不解析这个键，只为 P1a 的"关云同步后自动下载原图"预留 */
    val autoDownload: Boolean = false,
    val maxFiles: Int = DEFAULT_MAX_FILES,
    val maxBytes: Long = 0L
) {

    /**
     * 这一组设置到底会不会写回相册原路径。
     *
     * <p>三个条件缺一不可：恢复开着、模式是 album、用户明确点了"允许写原路径"。
     * 少任何一个引擎都会拒绝写原路径（mode=album 但 allow_album=false 时整轮拒跑），
     * UI 必须用同一个判断来决定是否显示警告。
     */
    val writesOriginals: Boolean
        get() = enabled && mode == RestoreMode.ALBUM && allowAlbum

    /** mode=album 但没允许写原路径：引擎会整轮拒跑，UI 要提前说清楚 */
    val albumBlocked: Boolean
        get() = enabled && mode == RestoreMode.ALBUM && !allowAlbum

    /**
     * 引擎顶层 {@code mode}。
     *
     * <p>顶层 mode 才是引擎的总开关：restore_test 会强制镜像落点（忽略 restore.mode=album），
     * 所以"要写原路径"必须落成 restore_dcim；其余恢复场景一律 restore_test，
     * 绝不因为用户选了 album 就把引擎留在 restore_dcim 上。
     */
    fun engineMode(): String = if (writesOriginals) MODE_RESTORE_DCIM else MODE_RESTORE_TEST

    /** 严格按引擎字段名产出的 restore 节（键序固定，便于人眼比对 config.json） */
    fun section(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(8)
        out["enabled"] = enabled
        out["mode"] = mode.wire
        out["allow_album"] = allowAlbum
        out["dry_run"] = false
        out["auto_download"] = autoDownload
        out["max_files"] = maxFiles
        out["max_bytes"] = maxBytes
        return out
    }

    /**
     * 把本节合并进整份 config.json：只替换 {@code restore} 节与顶层 {@code mode}，
     * 其余节（upload、webdav、scan…）与用户手加的未知键原样带回。
     *
     * 退出恢复时根据扫描开关和服务器地址回到日常模式，保留未知字段。
     */
    fun applyTo(document: Map<String, Any?>?): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        if (document != null) {
            for ((key, value) in document) {
                out[key] = value
            }
        }
        if (!out.containsKey(KEY_VERSION)) {
            out[KEY_VERSION] = VERSION
        }
        val previous = out[SECTION] as? Map<*, *>
        out[SECTION] = previous.orEmpty().entries.associate { it.key.toString() to it.value } + section()
        if (enabled || BackupMode.restoring(out[KEY_MODE]) || out[KEY_MODE] == null) {
            BackupMode.apply(out)
        }
        return out
    }

    companion object {

        /** 引擎读的那一节的名字 */
        const val SECTION = "restore"

        const val KEY_MODE = "mode"

        const val KEY_VERSION = "version"

        /** 引擎顶层 mode 的两个合法恢复取值 */
        const val MODE_RESTORE_TEST = "restore_test"

        const val MODE_RESTORE_DCIM = "restore_dcim"

        /** 引擎侧默认上限；0 表示不限 */
        const val DEFAULT_MAX_FILES = 50

        const val MAX_FILES_LIMIT = 10000

        const val DEFAULT_MAX_BYTES = 0L

        const val VERSION = 1L

        /** 顶层 mode 里出现的任何值都算"用户手工设过"，读的时候只用来提示，不改写 */
        fun fromDocument(document: Map<String, Any?>?): RestoreConfig =
            readSection(document?.get(SECTION) as? Map<*, *>)

        /**
         * 读一节 restore。
         *
         * <p>容错方向始终朝"更保守"：缺失按默认、类型不对按默认、未知 mode 按 test。
         * 唯一的例外是旧键 {@code mode="dcim" + allow_dcim=true} —— 那是上一版 UI
         * 写下的"允许写原路径"，要如实显示成 album，否则用户会以为设置丢了。
         */
        fun readSection(section: Map<*, *>?): RestoreConfig {
            if (section == null) return RestoreConfig()
            val rawMode = section.stringOrNull("mode")
            val legacy = rawMode?.trim() == RestoreMode.LEGACY_DCIM
            val mode = if (legacy) RestoreMode.ALBUM else RestoreMode.fromWire(rawMode)
            val allowFromNewKey = section.boolOr("allow_album", false)
            val allowFromLegacyKey = legacy && section.boolOr("allow_dcim", false)
            return RestoreConfig(
                enabled = section.boolOr("enabled", false),
                mode = mode,
                allowAlbum = allowFromNewKey || allowFromLegacyKey,
                autoDownload = section.boolOr("auto_download", false),
                maxFiles = clampMaxFiles(section.longOr("max_files", DEFAULT_MAX_FILES.toLong())),
                maxBytes = clampMaxBytes(section.longOr("max_bytes", DEFAULT_MAX_BYTES))
            )
        }

        /** 0..10000，0 表示不限；引擎侧同区间钳制，UI 先把非法值挡在写盘之前 */
        fun clampMaxFiles(value: Long): Int = value.coerceIn(0L, MAX_FILES_LIMIT.toLong()).toInt()

        /** >=0，0 表示不限 */
        fun clampMaxBytes(value: Long): Long = value.coerceAtLeast(0L)
    }
}

private fun Map<*, *>.boolOr(key: String, fallback: Boolean): Boolean = this[key] as? Boolean ?: fallback

private fun Map<*, *>.stringOrNull(key: String): String? = this[key] as? String

private fun Map<*, *>.longOr(key: String, fallback: Long): Long = when (val value = this[key]) {
    is Long -> value
    is Int -> value.toLong()
    is Short -> value.toLong()
    is Double -> if (value.isFinite()) value.toLong() else fallback
    is String -> value.trim().toLongOrNull() ?: fallback
    else -> fallback
}
