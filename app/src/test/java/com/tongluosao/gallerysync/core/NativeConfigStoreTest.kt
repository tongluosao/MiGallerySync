package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * config.json 的读写门面：假 shell 覆盖"文件缺失 / 半截 JSON / 没有 root / 写失败"。
 *
 * <p>这些分支在真机上很难复现（要 root、要弄坏一个系统文件），但它们恰好是
 * "会不会把用户配置写丢"的关键路径，所以必须在这里真跑一遍。
 */
class NativeConfigStoreTest {

    private class FakeShell(
        private val respond: (script: String) -> ShellResult
    ) : RootShell {

        var lastScript: String? = null

        var lastStdin: String? = null

        override fun exec(script: String, stdin: String?): ShellResult {
            lastScript = script
            lastStdin = stdin
            return respond(script)
        }
    }

    private fun reader(output: String, exitCode: Int = 0) = NativeConfigStore(
        shell = FakeShell { ShellResult(exitCode, output) }
    )

    @Test
    fun parsesExistingDocument() {
        val store = reader("{\"mode\":\"upload\",\"upload\":{\"concurrency\":3}}")
        val read = store.read()
        assertTrue(read is NativeConfigStore.Read.Present)
        val document = (read as NativeConfigStore.Read.Present).document
        assertEquals("upload", document["mode"])
        // 读取器把 JSON 数字一律读成 Long，比较时也得用 Long
        assertEquals(linkedMapOf<String, Any?>("concurrency" to 3L), document["upload"])
    }

    @Test
    fun missingFileIsNotAnError() {
        assertEquals(NativeConfigStore.Read.Missing, reader("" + NativeConfigScript.MISSING_MARKER + "\n").read())
    }

    @Test
    fun invalidJsonIsUnavailableNotOverwritable() {
        assertEquals(
            NativeConfigStore.Read.Unavailable(NativeConfigStore.REASON_CONFIG_INVALID),
            reader("{\"mode\":").read()
        )
        // 是合法 JSON 但不是对象：同样当不可用，不能拿它当底稿写回去
        assertEquals(
            NativeConfigStore.Read.Unavailable(NativeConfigStore.REASON_CONFIG_INVALID),
            reader("[1,2,3]").read()
        )
    }

    @Test
    fun failedReadReportsTheFailingStep() {
        assertEquals(
            NativeConfigStore.Read.Unavailable(NativeConfigScript.reasonOf(NativeConfigScript.EXIT_WRITE)),
            reader("", NativeConfigScript.EXIT_WRITE).read()
        )
    }

    @Test
    fun missingSuIsReportedAsNoRoot() {
        val store = NativeConfigStore(
            shell = object : RootShell {
                override fun exec(script: String, stdin: String?): ShellResult =
                    throw RootUnavailableException("su_missing")
            }
        )
        assertEquals(NativeConfigStore.Read.Unavailable("su_missing"), store.read())
        assertEquals(NativeConfigStore.Write.Failed("su_missing"), store.write("{}"))
    }

    @Test
    fun writePipesJsonThroughStdin() {
        val shell = FakeShell { ShellResult(0, "") }
        val store = NativeConfigStore(shell = shell)
        assertEquals(NativeConfigStore.Write.Ok, store.write("{\"a\":1}"))
        assertEquals("{\"a\":1}", shell.lastStdin)
        assertTrue(shell.lastScript!!.contains("mv -f"))
    }

    @Test
    fun writeFailureKeepsTheFailingStep() {
        val store = NativeConfigStore(shell = FakeShell { ShellResult(NativeConfigScript.EXIT_CHMOD, "") })
        assertEquals(
            NativeConfigStore.Write.Failed("chmod_failed"),
            store.write("{}")
        )
    }

    @Test
    fun saveMergesRestoreIntoScratchDocument() {
        val shell = FakeShell { ShellResult(0, "") }
        val store = NativeConfigStore(shell = shell)
        val base = linkedMapOf<String, Any?>(
            "version" to 1L,
            "mode" to "upload",
            "upload" to linkedMapOf<String, Any?>("concurrency" to 3),
            "user_added" to "keep me"
        )
        val merged = RestoreConfig(enabled = true, mode = RestoreMode.ALBUM, allowAlbum = true)
        assertEquals(NativeConfigStore.Write.Ok, store.save(merged, base))
        val written = shell.lastStdin!!
        // 顶层 mode 必须跟着变成 restore_dcim，否则引擎仍在 restore_test（强制镜像落点）
        assertTrue(written.contains("\"mode\":\"restore_dcim\""))
        assertTrue(written.contains("\"allow_album\":true"))
        assertTrue(written.contains("\"dry_run\":false"))
        assertTrue(written.contains("\"concurrency\":3"))
        assertTrue(written.contains("\"user_added\":\"keep me\""))
    }

    @Test
    fun saveWithoutBaseStartsFromEmptyDocument() {
        val shell = FakeShell { ShellResult(0, "") }
        val store = NativeConfigStore(shell = shell)
        assertEquals(NativeConfigStore.Write.Ok, store.save(RestoreConfig(), null))
        val written = shell.lastStdin!!
        assertTrue(written.contains("\"restore\""))
        assertTrue(written.contains("\"mode\":\"test\""))
        assertFalse(written.contains("user_added"))
    }

    @Test
    fun updateNeverWritesOnInvalidReadOrNoChange() {
        for (value in listOf("{", "{}", NativeConfigScript.MISSING_MARKER)) {
            val shell = FakeShell { ShellResult(0, value) }
            val result = NativeConfigStore(shell).update { it }
            if (value == "{") assertTrue(result is NativeConfigStore.Read.Unavailable)
            assertEquals(null, shell.lastStdin)
        }
    }

    @Test
    fun firstWriteUsesGalleryOwnerAndReturnsTheMergedDocument() {
        val shell = FakeShell { ShellResult(0, NativeConfigScript.MISSING_MARKER) }
        val result = NativeConfigStore(shell).update { mapOf("mode" to "read_only") }
        assertEquals("read_only", (result as NativeConfigStore.Read.Present).document["mode"])
        assertTrue(shell.lastScript!!.contains("stat -c %u:%g /data/data/com.miui.gallery"))
        assertTrue(shell.lastStdin!!.contains("read_only"))
    }
}
