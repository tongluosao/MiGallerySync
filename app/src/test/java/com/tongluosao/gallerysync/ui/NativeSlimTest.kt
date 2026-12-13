package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus
import com.tongluosao.gallerysync.core.NativeStatusParse
import com.tongluosao.gallerysync.core.NativeStatusParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2.8 空间优化卡片的展示模型（纯函数）。
 *
 * <p>这里只测"读出来该显示什么、按钮能不能点"，不测渲染：卡片的第一职责是
 * 在引擎没上报 / 开关没开 / 正在跑 时**不要**让人以为已经在改文件。
 */
class NativeSlimTest {

    private fun status(json: String): NativeEngineStatus {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应解析成功，实际 \$parsed", parsed is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        return (parsed as NativeStatusParse.Ok<NativeEngineStatus>).value
    }

    private fun ready(json: String): NativeEngineStatus = status("""{"engine":"mgs-native","api":2,"slim":""" + json + "}")

    @Test
    fun hintSeparatesOfflineOldEngineAndMissingSection() {
        assertEquals(NativeSlim.Hint.OFFLINE, NativeSlim.hint(null))
        assertEquals(
            NativeSlim.Hint.OLD_ENGINE,
            NativeSlim.hint(status("""{"engine":"mgs-native","api":1}"""))
        )
        assertEquals(
            NativeSlim.Hint.NO_SLIM,
            NativeSlim.hint(status("""{"engine":"mgs-native","api":2}"""))
        )
        assertEquals(
            NativeSlim.Hint.READY,
            NativeSlim.hint(ready("""{"enabled":false,"dry_run":true}"""))
        )
    }

    @Test
    fun absentStatusHasNothingClickable() {
        val view = NativeSlim.of(null)
        assertFalse(view.available)
        assertFalse(view.supported)
        assertFalse(view.canSlimNow)
        assertFalse(view.canRestore)
        assertFalse(view.hasStats)
        assertTrue(view.rows.isEmpty())
        // 缺省按演练算：没读到 dry_run 时不能让人以为已经在真改文件
        assertTrue(view.dryRun)
    }

    @Test
    fun readyStatusExposesCountersAndEnablesButtons() {
        val view = NativeSlim.of(
            ready(
                """
                {"enabled":true,"dry_run":false,"state":"done","scanned":40,"candidates":6,
                 "planned":0,"slimmed":4,"skipped":2,"failed":0,"restored":1,
                 "bytes_before":41943040,"bytes_after":10485760,"reclaimed":31457280,
                 "updated_at":1765000700,"err":"",
                 "items":[{"path_hash":"d41d8cd9","state":"SLIMMED","orig_size":10485760,
                           "preview_size":262144,"saved":10223616,"reason":"",
                           "updated_at":1765000800}]}
                """.trimIndent()
            )
        )
        assertTrue(view.available)
        assertTrue(view.enabled)
        assertFalse(view.dryRun)
        assertEquals("done", view.state)
        assertFalse(view.running)
        assertEquals(40L, view.scanned)
        assertEquals(6L, view.candidates)
        assertEquals(4L, view.slimmed)
        assertEquals(2L, view.skipped)
        assertEquals(0L, view.failed)
        assertEquals(1L, view.restored)
        assertEquals(31457280L, view.reclaimed)
        assertEquals(41943040L, view.bytesBefore)
        assertEquals("", view.error)
        assertTrue(view.canSlimNow)
        assertTrue(view.canRestore)
        assertTrue(view.hasStats)
        val row = view.rows.single()
        assertEquals("d41d8cd9", row.pathHash)
        assertEquals("SLIMMED", row.state)
        assertEquals(10485760L, row.origSize)
        assertEquals(262144L, row.previewSize)
        assertEquals(10223616L, row.saved)
        assertEquals(1765000800L, row.updatedAt)
    }

    @Test
    fun runningBlocksBothButtons() {
        val view = NativeSlim.of(ready("""{"enabled":true,"dry_run":false,"state":"running"}"""))
        assertTrue(view.running)
        assertFalse(view.canSlimNow)
        assertFalse(view.canRestore)
    }

    @Test
    fun disabledEngineKeepsButtonsOffButStillShowsState() {
        val view = NativeSlim.of(
            ready("""{"enabled":false,"dry_run":true,"state":"disabled","slimmed":7}""")
        )
        assertTrue(view.available)
        assertFalse(view.enabled)
        assertTrue(view.dryRun)
        assertEquals("disabled", view.state)
        assertFalse(view.canSlimNow)
        assertFalse(view.canRestore)
        // 已瘦身的历史记录仍要显示（关掉开关不该让"已释放多少"消失）
        assertEquals(7L, view.slimmed)
        assertTrue(view.hasStats)
    }

    @Test
    fun missingDryRunIsShownAsDryRun() {
        val view = NativeSlim.of(ready("""{"enabled":true,"state":"idle"}"""))
        assertTrue(view.dryRun)
        assertTrue(view.canSlimNow)
    }

    @Test
    fun emptyCountersMeanNoStatsLine() {
        val view = NativeSlim.of(ready("""{"enabled":true,"dry_run":false,"state":"idle"}"""))
        assertFalse(view.hasStats)
    }

    @Test
    fun plannedItemsCountAsStats() {
        val view = NativeSlim.of(ready("""{"enabled":true,"dry_run":true,"planned":3}"""))
        assertTrue(view.hasStats)
        assertTrue(view.dryRun)
    }

    @Test
    fun shortHashKeepsBothEndsAndLeavesShortHashesAlone() {
        // 引擎的 slim_path_hash 是 8 位 hex（FNV-1a 高 32 位）：整串都留着，正好认得出
        assertEquals("d41d8cd9", NativeSlim.Row("d41d8cd9", null, null, null, null, null, null).shortHash)
        assertEquals(
            "0123…cdef",
            NativeSlim.Row("0123456789abcdef", null, null, null, null, null, null).shortHash
        )
        assertEquals("abc", NativeSlim.Row("abc", null, null, null, null, null, null).shortHash)
        assertEquals("", NativeSlim.Row("", null, null, null, null, null, null).shortHash)
    }

    @Test
    fun restoreTargetTrimsAndValidatesShape() {
        assertEquals(
            "/sdcard/DCIM/Camera/IMG_20240101_120000.jpg",
            NativeSlim.restoreTarget("  /sdcard/DCIM/Camera/IMG_20240101_120000.jpg  ")
        )
        assertEquals("/sdcard/DCIM/Camera", NativeSlim.restoreTarget("/sdcard/DCIM/Camera"))
        assertNull(NativeSlim.restoreTarget(""))
        assertNull(NativeSlim.restoreTarget("   "))
        // 相对路径 / 目录穿越 / 结尾斜杠一律不接受：引擎侧还会再校验一次 storage_root
        assertNull(NativeSlim.restoreTarget("DCIM/Camera"))
        assertNull(NativeSlim.restoreTarget("/sdcard/../data/mgs/config.json"))
        assertNull(NativeSlim.restoreTarget("/sdcard/DCIM/"))
    }
}
