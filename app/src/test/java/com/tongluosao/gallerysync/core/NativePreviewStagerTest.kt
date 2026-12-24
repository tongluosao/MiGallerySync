package com.tongluosao.gallerysync.core

import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2.8 App 侧压图器的纯逻辑单测。
 *
 * <p>不碰真机：编码与文件系统都走假的 [NativePreviewStager.Env]，root 走假的 [RootShell]。
 * 这里锁死的是"引擎侧那三条约束"（路径后缀、时间戳新鲜度、最小体积）以及失败路径不吞异常。
 */
class NativePreviewStagerTest {

    private class FakeShell(
        private val result: ShellResult = ShellResult(0, ""),
        private val failure: Throwable? = null
    ) : RootShell {
        val scripts = ArrayList<String>()
        override fun exec(script: String, stdin: String?): ShellResult {
            scripts += script
            failure?.let { throw it }
            return result
        }
    }

    private class FakeEnv(
        private val candidates: List<NativePreviewStager.Candidate>,
        private val cache: File,
        private val bytes: Int = 2048,
        private val failCandidates: Throwable? = null,
        private val failEncode: Throwable? = null
    ) : NativePreviewStager.Env {
        val encoded = ArrayList<String>()
        override fun cacheDir(): File = cache
        override fun candidates(request: NativePreviewStager.Request): List<NativePreviewStager.Candidate> {
            failCandidates?.let { throw it }
            return candidates
        }
        override fun encode(
            candidate: NativePreviewStager.Candidate,
            output: File,
            maxEdge: Int,
            quality: Int
        ): Boolean {
            failEncode?.let { throw it }
            encoded += candidate.path
            FileOutputStream(output).use { it.write(ByteArray(bytes)) }
            return true
        }
    }

    private fun tempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "stager-test-" + System.nanoTime())
        dir.mkdirs()
        return dir
    }

    @Test
    fun stagedPathIsSiblingWithEngineSuffix() {
        // 引擎按 src_path + ".mgs-preview-src" 找交接物，路径差一个字符它就当作没有
        assertEquals(
            "/sdcard/DCIM/Camera/IMG_1.jpg.mgs-preview-src",
            NativePreviewStager.stagedPath("/sdcard/DCIM/Camera/IMG_1.jpg")
        )
    }

    @Test
    fun eligibleRequiresOldEnoughAndBigEnough() {
        val now = 10_000_000_000L
        val day = 86_400_000L
        val request = NativePreviewStager.Request(minAgeDays = 7, minBytes = 4L shl 20)
        assertTrue(NativePreviewStager.eligible(now, now - 8 * day, 8L shl 20, request))
        // 太新：可能还在拍，压了就是和相册抢同一张图
        assertFalse(NativePreviewStager.eligible(now, now - 2 * day, 8L shl 20, request))
        // 太小：省不下多少，白花一次 root
        assertFalse(NativePreviewStager.eligible(now, now - 8 * day, 1L shl 20, request))
        // 时间戳缺失的条目直接跳过，否则 age 会算成几十天
        assertFalse(NativePreviewStager.eligible(now, 0L, 8L shl 20, request))
    }

    @Test
    fun needsStageWhenMissingOrOlderThanSource() {
        val dir = tempDir()
        val staged = File(dir, "x.jpg.mgs-preview-src")
        val candidate = NativePreviewStager.Candidate("/sdcard/x.jpg", 8L shl 20, 2_000_000L, false)
        assertTrue("不存在时要压", NativePreviewStager.needsStage(staged, candidate))

        staged.writeBytes(ByteArray(2048))
        staged.setLastModified(1_000_000L)
        // 比原图旧：引擎会判 staged_stale 并删掉，等于这次预置白做
        assertTrue(NativePreviewStager.needsStage(staged, candidate))

        staged.setLastModified(3_000_000L)
        assertFalse("比原图新就可以直接复用", NativePreviewStager.needsStage(staged, candidate))
    }

    @Test
    fun parseRequestFollowsEngineDefaultsAndConfigOverrides() {
        val defaults = NativePreviewStager.parseRequest(null)
        assertEquals(7, defaults.minAgeDays)
        assertEquals(2560, defaults.maxEdge)
        assertEquals(85, defaults.quality)
        assertEquals(NativePreviewStager.DEFAULT_ROOTS, defaults.roots)

        val document = mapOf(
            "scan" to mapOf("albums" to listOf("DCIM/Camera", "Pictures", "DCIM/Screenshots")),
            "slim" to mapOf(
                "min_age_days" to 3,
                "min_bytes" to 2_000_000,
                "max_files" to 12,
                "preview_max_edge" to 1280,
                "preview_quality" to 70,
                // 上传选了三册、优化只选两册：优化取交集，不能更宽
                "albums" to listOf("DCIM/Camera", "/sdcard/Pictures")
            )
        )
        val request = NativePreviewStager.parseRequest(document)
        assertEquals(3, request.minAgeDays)
        assertEquals(2_000_000L, request.minBytes)
        assertEquals(12, request.maxFiles)
        assertEquals(1280, request.maxEdge)
        assertEquals(70, request.quality)
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/Pictures"),
            request.roots
        )

        // slim 想包含未上传的 Screenshots 时被上传范围裁掉
        val widerSlim = NativePreviewStager.parseRequest(
            mapOf(
                "scan" to mapOf("albums" to listOf("DCIM/Camera")),
                "slim" to mapOf("albums" to listOf("DCIM/Camera", "DCIM/Screenshots"))
            )
        )
        assertEquals(listOf("/storage/emulated/0/DCIM/Camera"), widerSlim.roots)

        // 显式一个都不选 = 空范围，不再回退整库；max_files=0 必须保持 0（不限）
        val none = NativePreviewStager.parseRequest(
            mapOf(
                "scan" to mapOf("albums" to emptyList<String>()),
                "slim" to mapOf("albums" to emptyList<String>(), "max_files" to 0)
            )
        )
        assertTrue(none.roots.isEmpty())
        assertEquals(0, none.maxFiles)

        // 旧配置只有 scan.dirs：优化范围继承它，不能偷偷放大到整库
        val legacy = NativePreviewStager.parseRequest(
            mapOf(
                "scan" to mapOf("dirs" to listOf("/sdcard/Download")),
                "slim" to mapOf("albums" to emptyList<String>())
            )
        )
        assertEquals(listOf("/storage/emulated/0/Download"), legacy.roots)

        // 越界值要夹住：quality=900 会让编码器抛，"用户改坏一个数字"不该变成崩溃
        val clamped = NativePreviewStager.parseRequest(
            mapOf("slim" to mapOf("preview_quality" to 900, "preview_max_edge" to 1))
        )
        assertEquals(100, clamped.quality)
        assertEquals(320, clamped.maxEdge)
    }

    @Test
    fun mediaStorePathsAndRootsNormalizeToEngineStorageRoot() {
        assertEquals("/storage/emulated/0/DCIM/Camera/a.jpg",
            NativePreviewStager.normalizeStoragePath("/sdcard/DCIM/Camera/a.jpg/"))
        assertEquals("/storage/emulated/0/DCIM/a.jpg",
            NativePreviewStager.normalizeStoragePath("/storage/self/primary/DCIM/a.jpg"))
        assertEquals("/storage/ABCD-1234/DCIM/a.jpg",
            NativePreviewStager.normalizeStoragePath("/storage/ABCD-1234/DCIM/a.jpg"))
        val request = NativePreviewStager.parseRequest(
            mapOf("slim" to mapOf("albums" to listOf("/sdcard/DCIM/Camera", "Pictures/WeChat")))
        )
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/Pictures/WeChat"),
            request.roots
        )
    }

    @Test
    fun candidatePathMatchesEnginePhotoRules() {
        listOf(
            "/storage/emulated/0/DCIM/Camera/a.jpg",
            "/storage/emulated/0/DCIM/Camera/a.JPEG",
            "/storage/emulated/0/DCIM/Camera/a.heic",
            "/storage/emulated/0/DCIM/Camera/a.HEIF"
        ).forEach { assertTrue(it, NativePreviewStager.isCandidatePath(it)) }
        listOf(
            "/storage/emulated/0/DCIM/Screenshots/s.png",
            "/storage/emulated/0/DCIM/Camera/a.webp",
            "/storage/emulated/0/DCIM/Camera/a.gif",
            "/storage/emulated/0/DCIM/Camera/.hidden.jpg",
            "/storage/emulated/0/DCIM/Camera/a.jpg.mgs-preview-src",
            "/storage/emulated/0/DCIM/Camera/a.part-1.jpg"
        ).forEach { assertFalse(it, NativePreviewStager.isCandidatePath(it)) }
    }

    @Test
    fun publishScriptIsSafeAndAtomic() {
        val script = NativePreviewStager.publishScript(
            "/data/data/com.tongluosao.gallerysync/cache/preview-staging/p.jpg",
            "/sdcard/DCIM/Camera/IMG_1.jpg.mgs-preview-src"
        )
        // 二进制不能走 stdin（RootShell 的 stdin 是字符串），必须先从磁盘 cp 出来
        assertTrue(script.contains("cp -f"))
        assertTrue(script.contains("mv -f"))
        assertTrue(script.contains("/sdcard/DCIM/Camera/IMG_1.jpg.mgs-preview-src"))
        // 落位用同目录临时名 + rename：引擎永远读不到半截文件
        assertTrue(script.contains(".part"))
        assertTrue("最后一跳必须是 mv", script.indexOf("mv -f") > script.indexOf("cp -f"))
        assertTrue(script.contains("chown"))
    }

    @Test
    fun publishScriptAcceptsHostCachePath() {
        val cache = tempDir()
        val tmp = File(cache, "preview-1.part")
        val script = NativePreviewStager.publishScript(tmp.absolutePath, "/sdcard/DCIM/Camera/old.jpg")
        assertTrue("script=" + script, script.contains("mv -f"))
        assertTrue("cache=" + tmp.absolutePath + " safe=" + NativePreviewStager.isSafeCachePath(tmp.absolutePath), NativePreviewStager.isSafeCachePath(tmp.absolutePath))
    }

    @Test
    fun cachePathValidationAllowsHostTempButNotShellMetacharacters() {
        // 主机侧单测用 Windows 临时目录、设备上是 /data/user/0/<pkg>/cache，两者都必须放行；
        // 但只要带 shell 元字符就要拒，因为这段路径会直接拼进 sh 实参。
        assertTrue(NativePreviewStager.isSafeCachePath("C:/Users/x/AppData/Local/Temp/stager-test-1/preview-1.part"))
        assertTrue(NativePreviewStager.isSafeCachePath("/data/user/0/com.tongluosao.gallerysync/cache/preview-1.part"))
        listOf(
            "/cache/x\" ; rm -rf / #",
            "/cache/" + '$' + "(id)",
            "/cache/`id`",
            "/cache/a\nb",
            "/cache/../x",
            ""
        ).forEach { path ->
            assertFalse("应拒绝缓存路径: $path", NativePreviewStager.isSafeCachePath(path))
        }
    }

    @Test
    fun publishScriptRejectsUnsafePaths() {
        val unsafe = listOf(
            "/sdcard/DCIM/\" ; rm -rf / #",
            "/sdcard/../data/x.jpg",
            "sdcard/DCIM/x.jpg",
            "/sdcard/DCIM/\$(id).jpg",
            ""
        )
        unsafe.forEach { path ->
            var rejected = false
            try {
                NativePreviewStager.publishScript("/cache/x.jpg", path)
            } catch (expected: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("应拒绝 $path", rejected)
        }
    }

    @Test
    fun stageEncodesIntoCacheAndPublishesThroughRoot() {
        val cache = tempDir()
        val shell = FakeShell()
        val env = FakeEnv(
            candidates = listOf(
                NativePreviewStager.Candidate("/sdcard/DCIM/Camera/old.jpg", 8L shl 20, 1_000_000L, false)
            ),
            cache = cache
        )
        val result = NativePreviewStager(env, shell).stage(NativePreviewStager.Request(), now = 900_000_000_000L)

        assertEquals("result=" + result + " scripts=" + shell.scripts.size, 1, result.staged)
        assertEquals("result=" + result + " scripts=" + shell.scripts.size, 0, result.failed)
        assertTrue(result.ok)
        assertEquals(1, shell.scripts.size)
        assertTrue(shell.scripts[0].contains("/sdcard/DCIM/Camera/old.jpg.mgs-preview-src"))
        // 缓存里的中间文件在落位后要清掉，否则每次优化都会攒一堆几 MB 的临时图
        val leftovers = cache.listFiles()?.filter { it.name.startsWith("preview-") } ?: emptyList()
        assertTrue("缓存应被清理：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun maxFilesZeroStagesEveryCandidateLikeEngineUnlimited() {
        val shell = FakeShell()
        val candidates = listOf("a.jpg", "b.jpg", "c.jpg").map { name ->
            NativePreviewStager.Candidate(
                "/storage/emulated/0/DCIM/Camera/" + name, 8L shl 20, 1_000_000L, false
            )
        }
        val result = NativePreviewStager(FakeEnv(candidates = candidates, cache = tempDir()), shell)
            .stage(NativePreviewStager.Request(maxFiles = 0), now = 900_000_000_000L)
        assertEquals("result=" + result + " scripts=" + shell.scripts.size, 3, result.staged)
        assertEquals(0, result.skipped)
        assertEquals(0, result.failed)
        assertEquals(3, shell.scripts.size)
    }

    @Test
    fun stageSkipsFreshCandidatesAndStopsAtMaxFiles() {
        val dir = tempDir()
        val source = File(dir, "fresh.jpg")
        source.writeBytes(ByteArray(4096))
        val now = 900_000_000_000L
        val fresh = NativePreviewStager.Candidate(source.absolutePath, 8L shl 20, now - 60_000L, false)
        val staged = File(NativePreviewStager.stagedPath(source.absolutePath))
        staged.writeBytes(ByteArray(2048))
        staged.setLastModified(now)

        val shell = FakeShell()
        val env = FakeEnv(candidates = listOf(fresh), cache = tempDir())
        val result = NativePreviewStager(env, shell)
            .stage(NativePreviewStager.Request(minAgeDays = 7), now = now)
        // 太新 → 连编码都不进
        assertEquals(0, result.staged)
        assertEquals(1, result.skipped)
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun stageReportsEncodedFileThatIsTooSmallAsFailure() {
        val shell = FakeShell()
        val env = FakeEnv(
            candidates = listOf(
                NativePreviewStager.Candidate("/sdcard/DCIM/x.jpg", 8L shl 20, 1_000_000L, false)
            ),
            cache = tempDir(),
            bytes = 10
        )
        val result = NativePreviewStager(env, shell)
            .stage(NativePreviewStager.Request(), now = 900_000_000_000L)
        // 引擎拒收 < 1024 字节，提前拦掉：既不浪费 root，也不会在引擎侧变成 skipped
        assertEquals(0, result.staged)
        assertEquals(1, result.failed)
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun stageSurvivesCandidateQueryFailure() {
        val shell = FakeShell()
        val env = FakeEnv(candidates = emptyList(), cache = tempDir(),
            failCandidates = IllegalStateException("media store boom"))
        val result = NativePreviewStager(env, shell)
            .stage(NativePreviewStager.Request(), now = 900_000_000_000L)
        assertEquals(NativePreviewStager.REASON_CANDIDATES, result.reason)
        assertFalse(result.ok)
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun stageSurvivesRootFailure() {
        val shell = FakeShell(failure = RootUnavailableException("su_missing"))
        val env = FakeEnv(
            candidates = listOf(
                NativePreviewStager.Candidate("/sdcard/DCIM/x.jpg", 8L shl 20, 1_000_000L, false)
            ),
            cache = tempDir()
        )
        val result = NativePreviewStager(env, shell)
            .stage(NativePreviewStager.Request(), now = 900_000_000_000L)
        // 没有 root 就是压不进 /sdcard：记失败，不抛给界面
        assertEquals(0, result.staged)
        assertEquals(1, result.failed)
    }

    @Test
    fun sampleSizeKeepsDecodeBudgetBounded() {
        assertEquals(1, NativePreviewStager.sampleSizeFor(2560, 1440, 2560))
        assertEquals(2, NativePreviewStager.sampleSizeFor(5120, 2880, 2560))
        assertEquals(4, NativePreviewStager.sampleSizeFor(10240, 5760, 2560))
        assertEquals(1, NativePreviewStager.sampleSizeFor(0, 0, 2560))
    }
}
