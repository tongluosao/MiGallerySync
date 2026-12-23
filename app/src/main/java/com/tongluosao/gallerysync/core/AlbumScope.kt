package com.tongluosao.gallerysync.core

/**
 * 同步相册范围：界面勾选的相册目录，同时驱动上传扫描与空间优化。
 *
 * <p>配置里用两个键表达同一份选择：
 * <ul>
 *   <li>{@code scan.albums}：上传范围（相对 {@code /storage/emulated/0} 的相册目录列表；键存在且为空数组 =
 *       明确一个都不选）；</li>
 *   <li>{@code slim.albums}：空间优化范围，和上传范围写同一份列表；为空时引擎按上传范围继承。</li>
 * </ul>
 *
 * <p>旧配置没有 {@code scan.albums} 时仍按原有语义：{@code scan.dirs} 非空用它，否则默认
 * DCIM / Pictures / Movies。所有判断都是纯函数，JVM 单测不需要设备。
 */
object AlbumScope {
    const val STORAGE_ROOT = "/storage/emulated/0"
    const val SECTION_SCAN = "scan"
    const val SECTION_SLIM = "slim"
    const val KEY_ALBUMS = "albums"
    const val KEY_DIRS = "dirs"
    const val MAX_ALBUMS = 512
    const val MAX_ALBUM_PATH = 512

    val DEFAULT_ROOTS: List<String> = listOf(
        "$STORAGE_ROOT/DCIM",
        "$STORAGE_ROOT/Pictures",
        "$STORAGE_ROOT/Movies"
    )

    private val STORAGE_ALIASES = listOf("/sdcard", "/storage/self/primary", "/mnt/sdcard")

    /** MediaStore 路径归一到引擎 storage_root 的写法（/sdcard、/storage/self/primary 等）。 */
    fun normalizeStoragePath(path: String): String {
        val trimmed = path.trim().trimEnd('/')
        if (trimmed.isEmpty()) return trimmed
        for (alias in STORAGE_ALIASES) {
            if (trimmed == alias) return STORAGE_ROOT
            if (trimmed.startsWith(alias + "/")) {
                return STORAGE_ROOT + trimmed.substring(alias.length)
            }
        }
        return trimmed
    }

    /** 相册相对目录：去首尾斜杠、拒绝空/绝对/.. /控制字符，保持用户可见路径形态。 */
    fun normalizeRelative(raw: String): String? {
        val s = raw.trim().replace('\\', '/').trim('/')
        if (s.isEmpty() || s.length > MAX_ALBUM_PATH) return null
        if (hasControl(s)) return null
        val parts = s.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        val out = parts.joinToString("/")
        return out.takeIf { it.length in 1..MAX_ALBUM_PATH }
    }

    /** 配置/界面里的相册列表：只留安全相对路径，去重并按出现顺序，最多 [MAX_ALBUMS] 条。 */
    fun sanitizeRelative(value: Any?): List<String> {
        val raw = value as? List<*> ?: return emptyList()
        val out = ArrayList<String>(minOf(raw.size, MAX_ALBUMS))
        for (entry in raw) {
            val rel = normalizeRelative(entry as? String ?: continue) ?: continue
            if (out.contains(rel)) continue
            out += rel
            if (out.size >= MAX_ALBUMS) break
        }
        return out
    }

    /** 绝对/相对相册路径统一成绝对路径（相对路径按 storage_root 补齐，别名归一）。 */
    fun normalizeAlbumRoot(raw: String): String? {
        val trimmed = raw.trim().replace('\\', '/').trimEnd('/')
        if (trimmed.isEmpty() || hasControl(trimmed) || trimmed.contains("..")) return null
        if (trimmed.startsWith("/")) {
            val normalized = normalizeStoragePath(trimmed)
            if (!normalized.startsWith("/") || normalized == "/") return null
            return normalized
        }
        val rel = normalizeRelative(trimmed) ?: return null
        return "$STORAGE_ROOT/$rel"
    }

    /** scan.dirs 之类的绝对根列表：别名归一、合法去重、限制条数。 */
    fun sanitizeRoots(value: Any?): List<String> {
        val raw = value as? List<*> ?: return emptyList()
        val out = ArrayList<String>(raw.size)
        for (entry in raw) {
            val root = normalizeAlbumRoot(entry as? String ?: continue) ?: continue
            if (out.contains(root)) continue
            if (out.size >= MAX_ALBUMS) break
            out += root
        }
        return out
    }

    /** 上传范围（绝对路径）：优先新键 scan.albums；否则旧 scan.dirs；都缺省用 DCIM/Pictures/Movies。 */
    fun uploadRoots(document: Map<String, Any?>?): List<String> {
        val scan = section(document, SECTION_SCAN)
        if (scan != null && scan.containsKey(KEY_ALBUMS)) {
            return sanitizeRelative(scan[KEY_ALBUMS]).map { "$STORAGE_ROOT/$it" }
        }
        val dirs = sanitizeRoots(scan?.get(KEY_DIRS))
        return if (dirs.isNotEmpty()) dirs else DEFAULT_ROOTS
    }

    /**
     * 空间优化实际生效范围：继承上传范围；若 slim.albums 显式配置了子范围，只允许取交集，
     * 绝不能比上传范围更宽（用户要求"哪些相册上传，哪些才能优化"）。
     */
    fun effectiveSlimRoots(document: Map<String, Any?>?): List<String> {
        val upload = uploadRoots(document)
        val slimNode = section(document, SECTION_SLIM)
        if (slimNode == null || !slimNode.containsKey(KEY_ALBUMS)) return upload
        val slimRaw = slimNode[KEY_ALBUMS] as? List<*> ?: return upload
        if (slimRaw.isEmpty()) return upload
        val slimRoots = sanitizeAlbumRootList(slimRaw)
        if (slimRoots.isEmpty()) return upload
        return intersectRoots(upload, slimRoots)
    }

    /** 两个绝对根集合的交集：一方包含另一方时保留较窄的那个。 */
    fun intersectRoots(primary: List<String>, limit: List<String>): List<String> {
        val out = ArrayList<String>()
        for (a in primary) {
            for (b in limit) {
                val picked = when {
                    isUnder(a, b) -> a
                    isUnder(b, a) -> b
                    else -> continue
                }
                if (!out.contains(picked)) out += picked
            }
        }
        return out
    }

    /** 路径是否在某个根下（目录自身或其后代）；根为空表示没有范围，不是全库。 */
    fun isUnder(path: String, root: String): Boolean {
        val p = normalizeStoragePath(path).trimEnd('/')
        val r = normalizeStoragePath(root).trimEnd('/')
        if (p.isEmpty() || r.isEmpty()) return false
        if (r == "/") return p.startsWith("/")
        return p == r || p.startsWith(r + "/")
    }

    private fun sanitizeAlbumRootList(raw: List<*>): List<String> {
        val out = ArrayList<String>(raw.size)
        for (entry in raw) {
            val root = normalizeAlbumRoot(entry as? String ?: continue) ?: continue
            if (out.contains(root)) continue
            if (out.size >= MAX_ALBUMS) break
            out += root
        }
        return out
    }

    private fun hasControl(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7f }

    private fun section(document: Map<String, Any?>?, name: String): Map<*, *>? =
        document?.get(name) as? Map<*, *>
}
