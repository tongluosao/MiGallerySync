package com.tongluosao.gallerysync.core

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * P2.8 App 侧自动压图编码器：把候选原图压成高清 JPEG 预置文件，交给 Native 引擎瘦身。
 *
 * <p>为什么需要它：引擎（{@code slim_engine.cpp} 的 {@code SlimWorker}）只认交接物
 * {@code <原图>.mgs-preview-src}，自己不编码 —— 没有预置文件就按 {@code no_staged_preview}
 * 直接跳过。以前这个文件要人工用工具生成，所以"一键优化空间"在 App 内一直闭不了环。
 *
 * <p>三条硬约束（来自引擎侧的实现，改这里之前先回去看代码）：
 * <ul>
 *   <li><b>路径固定</b>：必须与原图同目录、同名 + [SUFFIX]，引擎按 {@code src_path + suffix} 找；</li>
 *   <li><b>不能比原图旧</b>：引擎在 {@code staged_mtime + 5s < src_mtime} 时判定 {@code staged_stale}
 *       并**删掉**这个文件。所以写完才落位（cp/mv 的时间戳就是"现在"），比原图新是自然结果；</li>
 *   <li><b>HEIC 必须还是 HEIC</b>：引擎对 HEIC 原图会校验预览仍是 HEIC 容器、且 Exif 盒还在，
 *       所以这条分支不转 JPEG，交给 [HeicPreviewEncoder]；JPEG/PNG/WebP 才走 JPEG 编码。</li>
 * </ul>
 *
 * <p>为什么用 root 落位：模块 App 是普通应用（只有 READ_MEDIA_*），写不了
 * {@code /sdcard/DCIM/...}；而引擎跑在相册进程里，读得到 root 落下的文件。落位脚本用
 * {@code cp → chmod → chown → mv}，最后一跳是同文件系统的原子 rename，引擎永远读不到半截文件。
 *
 * <p>纯逻辑（[stagedPath]、[eligible]、[needsStage]、[parseRequest]、[publishScript]）与
 * 编码/文件系统解耦，JVM 单测用假的 [Env] + 假 [RootShell] 就能覆盖所有分支，不需要真机。
 */
class NativePreviewStager(
    private val env: Env,
    private val shell: RootShell
) {

    /** 编码与候选发现的可替换实现：真机走 [AndroidEnv]，单测走假的，逻辑本身不碰 Android。 */
    interface Env {

        /** 编码中转目录（App 自己的缓存，root 可读） */
        fun cacheDir(): File

        /** 按请求挑出候选原图；实现方负责权限与媒体库查询 */
        fun candidates(request: Request): List<Candidate>

        /**
         * 把 [candidate] 压进 [output]：HEIC 原图必须继续产出 HEIC 容器，其余转 JPEG。
         *
         * @return 成功编码出非空文件时返回 true；不支持/解码失败返回 false（调用方只记失败，不抛）
         */
        fun encode(candidate: Candidate, output: File, maxEdge: Int, quality: Int): Boolean
    }

    /** 一张候选原图。[heic] 决定编码分支（见类注释第三条）。 */
    data class Candidate(val path: String, val size: Long, val modified: Long, val heic: Boolean)

    /**
     * 一轮预置请求。默认值与引擎侧 {@code slim} 节的默认策略一致，避免两边各写一套数字。
     */
    data class Request(
        val minAgeDays: Int = DEFAULT_MIN_AGE_DAYS,
        val minBytes: Long = DEFAULT_MIN_BYTES,
        val maxFiles: Int = DEFAULT_MAX_FILES,
        val maxEdge: Int = DEFAULT_MAX_EDGE,
        val quality: Int = DEFAULT_QUALITY,
        val roots: List<String> = DEFAULT_ROOTS
    )

    /** 一轮结果：只记数字与失败原因，界面按它拼一行摘要 */
    data class Result(
        val staged: Int,
        val skipped: Int,
        val failed: Int,
        val bytes: Long,
        val reason: String?
    ) {
        val attempted: Int get() = staged + skipped + failed
        val ok: Boolean get() = reason == null
    }

    /**
     * 跑一轮：挑候选 → 编码到缓存 → root 落位。
     *
     * <p>不做并发：编码是重 IO/CPU，一次跑 [Request.maxFiles] 张，引擎那边也是按批推进。
     */
    fun stage(request: Request = Request(), now: Long = System.currentTimeMillis()): Result {
        val candidates = try {
            env.candidates(request)
        } catch (t: Throwable) {
            Logger.w("preview_stage_candidates_failed", t)
            return Result(0, 0, 0, 0L, REASON_CANDIDATES)
        }
        var staged = 0
        var skipped = 0
        var failed = 0
        var bytes = 0L
        var cacheFilled = false
        for (candidate in candidates.sortedByDescending { it.modified }) {
            // maxFiles=0 means unlimited, matching the engine's max_files/max_bytes convention
            if (request.maxFiles > 0 && staged >= request.maxFiles) break
            if (!eligible(now, candidate.modified, candidate.size, request)) {
                skipped++
                continue
            }
            val target = File(stagedPath(candidate.path))
            if (!needsStage(target, candidate)) {
                skipped++
                continue
            }
            if (!cacheFilled) {
                cacheFilled = true
                val cache = env.cacheDir()
                if (!cache.isDirectory && !cache.mkdirs()) {
                    return Result(staged, skipped, failed, bytes, REASON_CACHE)
                }
            }
            val tmp = File(env.cacheDir(), TMP_PREFIX + candidate.path.hashCode().toUInt() + TMP_SUFFIX)
            try {
                if (tmp.exists() && !tmp.delete()) {
                    failed++
                    continue
                }
                if (!env.encode(candidate, tmp, request.maxEdge, request.quality)) {
                    failed++
                    continue
                }
                if (tmp.length() < MIN_STAGED_BYTES) {
                    // 引擎侧同样拒收 < 1024 字节的预置文件，这里提前拦掉，别让它白跑一趟
                    failed++
                    tmp.delete()
                    continue
                }
                if (publish(tmp, stagedPath(candidate.path))) {
                    staged++
                    bytes += tmp.length()
                } else {
                    failed++
                }
            } catch (t: Throwable) {
                Logger.w("preview_stage_failed path=" + candidate.path, t)
                failed++
            }
        }
        Logger.i(
            "preview_stage staged=" + staged + " skipped=" + skipped + " failed=" + failed +
                " bytes=" + bytes + " cache=" + env.cacheDir().absolutePath
        )
        return Result(staged, skipped, failed, bytes, null)
    }

    /** 用 root 把缓存里的成品搬到原图旁边：cp → chmod → chown → mv（同文件系统原子） */
    private fun publish(staged: File, targetPath: String): Boolean {
        // 落位脚本里要写"设备上的目标路径"，不能拿 File.absolutePath：主机侧单测会带上盘符前缀
        val result = try {
            shell.exec(publishScript(staged.absolutePath, targetPath))
        } catch (unavailable: RootUnavailableException) {
            Logger.w("preview_stage_root_unavailable")
            return false
        }
        staged.delete()
        if (!result.ok) {
            Logger.w("preview_stage_publish_failed exit=" + result.exitCode)
            return false
        }
        return true
    }

    /**
     * 候选发现与编码的真机实现：媒体库查询 + ImageDecoder / [HeicPreviewEncoder]。
     *
     * <p>候选来自 {@code MediaStore.Images}（App 只被授予 READ_MEDIA_IMAGES）：目录里有什么、
     * 哪些是老照片由媒体库回答，比自己 walk {@code /sdcard} 既快又不越权。
     */
    class AndroidEnv(private val context: Context) : Env {

        override fun cacheDir(): File = File(context.cacheDir, CACHE_DIR)

        override fun candidates(request: Request): List<Candidate> {
            val roots = request.roots.filter { it.isNotBlank() }
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE
            )
            val out = ArrayList<Candidate>()
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val modifiedIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                while (cursor.moveToNext() &&
                    (request.maxFiles <= 0 || out.size.toLong() < request.maxFiles.toLong() * CANDIDATE_FACTOR)
                ) {
                    val rawPath = cursor.getString(dataIdx) ?: continue
                    // MediaStore can report /sdcard or /storage/self/primary; the engine walks
                    // /storage/emulated/0 and derives staged paths from that prefix. Use the same
                    // canonical form so the handoff file lands where the engine looks for it.
                    val path = normalizeStoragePath(rawPath)
                    if (!isCandidatePath(path)) continue
                    if (!matchesRoot(path, roots)) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    out.add(
                        Candidate(
                            path = path,
                            size = cursor.getLong(sizeIdx),
                            modified = cursor.getLong(modifiedIdx) * 1000L,
                            heic = isHeic(mime, path)
                        )
                    )
                }
            }
            return out
        }

        override fun encode(candidate: Candidate, output: File, maxEdge: Int, quality: Int): Boolean {
            val source = File(candidate.path)
            if (candidate.heic) {
                // HEIC 必须继续产出 HEIC 容器并保留 Exif 盒：引擎会校验 preview_container / heic_exif
                return HeicPreviewEncoder.encode(source, output, maxEdge, quality, true)
            }
            return encodeJpeg(source, output, maxEdge, quality)
        }

        private fun encodeJpeg(source: File, output: File, maxEdge: Int, quality: Int): Boolean {
            val bitmap = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.isMutableRequired = false
                        val width = info.size.width
                        val height = info.size.height
                        val sample = sampleSizeFor(width, height, maxEdge)
                        if (sample > 1) decoder.setTargetSampleSize(sample)
                    }
                } else {
                    BitmapFactory.decodeFile(source.absolutePath)
                }
            } catch (t: Throwable) {
                Logger.w("preview_stage_decode_failed path=" + source.absolutePath, t)
                null
            } ?: return false
            val scaled = scaleToEdge(bitmap, maxEdge)
            val ok = try {
                FileOutputStream(output).use { sink ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), sink)
                }
                true
            } catch (io: IOException) {
                Logger.w("preview_stage_encode_failed path=" + source.absolutePath, io)
                false
            } finally {
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
            }
            return ok
        }

        private fun scaleToEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
            val longEdge = maxOf(bitmap.width, bitmap.height)
            if (longEdge <= maxEdge) return bitmap
            val ratio = maxEdge.toFloat() / longEdge
            val width = (bitmap.width * ratio).toInt().coerceAtLeast(1)
            val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, width, height, true)
        }

        private companion object {
            const val CACHE_DIR = "preview-staging"
            const val CANDIDATE_FACTOR = 4L
        }
    }

    companion object {

        private const val TAG = "MgsPreviewStager"

        /** 引擎按 {@code src_path + SUFFIX} 找交接物，别改 */
        const val SUFFIX = ".mgs-preview-src"

        /** 引擎拒收小于这个字节数的预置文件（{@code no_staged_preview}） */
        const val MIN_STAGED_BYTES = 1024L

        /** 引擎的过期容忍：{@code staged_mtime + 5s < src_mtime} 才判 stale */
        const val STALE_SLACK_MS = 5_000L

        const val DEFAULT_MIN_AGE_DAYS = 7
        const val DEFAULT_MIN_BYTES = 4L shl 20
        const val DEFAULT_MAX_FILES = 50
        const val DEFAULT_MAX_EDGE = 2560
        const val DEFAULT_QUALITY = 85

        /** 引擎的 storage_root（slim_engine.cpp） */
        const val STORAGE_ROOT = AlbumScope.STORAGE_ROOT

        /** 默认上传/优化范围：DCIM / Pictures / Movies（与引擎扫描默认值和相册勾选对齐） */
        val DEFAULT_ROOTS = AlbumScope.DEFAULT_ROOTS

        const val REASON_CANDIDATES = "candidates_failed"
        const val REASON_CACHE = "cache_failed"

        private const val TMP_PREFIX = "preview-"
        private const val TMP_SUFFIX = ".jpg"

        /** 交接物路径：与原图同目录、同名 + [SUFFIX] */
        fun stagedPath(originalPath: String): String = originalPath + SUFFIX

        /** 是否还需要预置：不存在，或者比原图旧（引擎会判 stale 并删掉） */
        fun needsStage(staged: File, candidate: Candidate): Boolean {
            if (!staged.isFile) return true
            return staged.lastModified() + STALE_SLACK_MS < candidate.modified
        }

        /** 候选过滤：太新（可能还在拍/刚改）或太小（省不下多少）的不碰 */
        fun eligible(now: Long, modified: Long, size: Long, request: Request): Boolean {
            if (size < request.minBytes) return false
            if (modified <= 0L) return false
            val ageDays = (now - modified) / MILLIS_PER_DAY
            return ageDays >= request.minAgeDays
        }

        /**
         * 从 config.json 的 slim 节读一轮请求：策略键由 App 与人共用，缺键落默认值。
         *
         * <p>roots 与引擎 slim_run 的范围对齐：优先显式传入；否则继承上传范围
         * （scan.albums > scan.dirs > 默认 DCIM/Pictures/Movies），slim.albums 只做交集，
         * 不会比上传范围更宽；明确空范围就一张都不预置，不再回退整库。
         */
        fun parseRequest(document: Map<String, Any?>?, roots: List<String>? = null): Request {
            val slim = document?.get("slim") as? Map<*, *>
            val configured = roots?.let { raw ->
                raw.mapNotNull { entry ->
                    AlbumScope.normalizeStoragePath(entry.trim()).trimEnd('/')
                        .takeIf { isSafeCoverageRoot(it) }
                }.distinct()
            } ?: AlbumScope.effectiveSlimRoots(document).filter { isSafeCoverageRoot(it) }
            return Request(
                minAgeDays = intOf(slim, "min_age_days", DEFAULT_MIN_AGE_DAYS).coerceIn(0, 3650),
                minBytes = longOf(slim, "min_bytes", DEFAULT_MIN_BYTES).coerceAtLeast(0L),
                maxFiles = intOf(slim, "max_files", DEFAULT_MAX_FILES).coerceIn(0, 10_000),
                maxEdge = intOf(slim, "preview_max_edge", DEFAULT_MAX_EDGE).coerceIn(320, 8192),
                quality = intOf(slim, "preview_quality", DEFAULT_QUALITY).coerceIn(1, 100),
                roots = configured
            )
        }

        /** MediaStore 路径归一到引擎 storage_root 的写法（/sdcard、/storage/self/primary 等）。 */
        fun normalizeStoragePath(path: String): String = AlbumScope.normalizeStoragePath(path)

        /** 只接受 storage_root 之下的绝对路径：别的卷/相对路径/.. 不进预置范围。 */
        private fun isSafeCoverageRoot(path: String): Boolean =
            isUnderStorageRoot(path) && !path.contains("..")

        private fun isUnderStorageRoot(path: String): Boolean =
            path == STORAGE_ROOT || path.startsWith(STORAGE_ROOT + "/")

        /**
         * 候选必须是引擎会扫的照片：JPEG/HEIC，且不是隐藏/中间/预置文件名。
         * 引擎只认 jpg/jpeg/heic/heif；PNG/WebP 等就算压了也只会被跳过，白耗电还留垃圾。
         */
        fun isCandidatePath(path: String): Boolean {
            val name = path.substringAfterLast('/')
            if (name.isEmpty() || name.startsWith('.')) return false
            if (name.contains(".mgs-") || name.contains(".part-") ||
                name.contains(".exif-") || name.contains(".tmp")
            ) return false
            val lower = name.lowercase()
            return lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".heic") || lower.endsWith(".heif")
        }

        /**
         * 落位脚本：缓存文件 → 原图旁边。
         *
         * <p>不用 {@code cat >} 是因为预置文件是二进制，走 stdin 的字符串通道会毁掉字节；
         * 不用 App 直接写是因为普通应用没有 {@code /sdcard/DCIM} 的写权限。
         * 权限位沿用目录属主并固定 0600：预置图只是中间产物，不该对同机其它应用可读。
         */
        fun publishScript(cachePath: String, targetPath: String): String {
            require(isSafeCachePath(cachePath)) { "unsafe cache path" }
            require(isSafePath(targetPath)) { "unsafe target path" }
            val cache = quote(cachePath)
            val target = quote(targetPath)
            val part = quote(targetPath + PART_SUFFIX)
            val directory = quote(targetPath.substringBeforeLast('/').ifEmpty { "/" })
            return """
                set -e
                cp -f $cache $part || exit $EXIT_COPY
                chmod 0600 $part || exit $EXIT_CHMOD
                chown "@@D@@(stat -c %u $directory)":"@@D@@(stat -c %g $directory)" $part || exit $EXIT_CHOWN
                mv -f $part $target || exit $EXIT_MV
                rm -f $cache 2>/dev/null || true
            """.trimIndent().replace("@@D@@", "$") + "\n"
        }

        const val EXIT_COPY = 21
        const val EXIT_CHMOD = 22
        const val EXIT_CHOWN = 23
        const val EXIT_MV = 24

        private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
        private const val PART_SUFFIX = ".part"
        private const val MAX_PATH_LENGTH = 1024
        private val SAFE_PATH = Regex("""^/[A-Za-z0-9._/\- \u4e00-\u9fff]*$""")

        /**
         * 缓存路径只来自本进程（{@code context.cacheDir}），但仍然过一遍"没有引号/反引号/换行/.."，
         * 因为它是拼进 shell 的实参。不强制 POSIX 前缀：主机侧单测的临时目录是 Windows 路径，
         * 设备上则必然是 {@code /data/user/0/<pkg>/cache} 形式。
         */
        fun isSafeCachePath(path: String): Boolean =
            path.length in 2..MAX_PATH_LENGTH &&
                !path.contains("..") &&
                !path.contains('"') &&
                !path.contains('\'') &&
                !path.contains('`') &&
                !path.contains('$') &&
                !path.contains('\n') &&
                !path.contains('\r') &&
                !path.contains('\t') &&
                path.isNotBlank()

        /** 只接受绝对 POSIX 路径，且不允许控制字符/引号/反斜杠/“..”：拼进 shell 之前先自证干净 */
        fun isSafePath(path: String): Boolean =
            path.length in 2..MAX_PATH_LENGTH &&
                SAFE_PATH.matches(path) &&
                !path.contains("..") &&
                !path.contains('"') &&
                !path.contains('\n') &&
                !path.contains('\r')

        private fun quote(value: String): String = "\"" + value + "\""

        private fun matchesRoot(path: String, roots: List<String>): Boolean {
            if (roots.isEmpty()) return false
            val normalized = normalizeStoragePath(path)
            return roots.any { raw ->
                val root = normalizeStoragePath(raw).trimEnd('/')
                root.isNotEmpty() && (normalized == root || normalized.startsWith(root + "/"))
            }
        }

        private fun isHeic(mime: String?, path: String): Boolean {
            val type = mime?.lowercase()
            if (type != null) return type.contains("heic") || type.contains("heif")
            val lower = path.lowercase()
            return lower.endsWith(".heic") || lower.endsWith(".heif")
        }

        private fun intOf(section: Map<*, *>?, key: String, fallback: Int): Int =
            (section?.get(key) as? Number)?.toInt() ?: fallback

        private fun longOf(section: Map<*, *>?, key: String, fallback: Long): Long =
            (section?.get(key) as? Number)?.toLong() ?: fallback

        /** 采样倍率：长边缩到 maxEdge 以内，2 的幂（ImageDecoder 只吃 2 的幂的采样） */
        fun sampleSizeFor(width: Int, height: Int, maxEdge: Int): Int {
            if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
            var sample = 1
            while (maxOf(width, height) / (sample * 2) >= maxEdge) sample *= 2
            return sample
        }
    }
}
