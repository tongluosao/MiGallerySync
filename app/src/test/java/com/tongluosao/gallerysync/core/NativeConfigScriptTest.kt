package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 写 config.json 的那几条 shell：路径必须加引号、权限位与属主必须显式设、
 * 必须"临时文件 + mv"而不是直接截断。
 */
class NativeConfigScriptTest {

    @Test
    fun readScriptCatsFileOrPrintsMarker() {
        val script = NativeConfigScript.readScript()
        assertTrue(script.contains("cat \"" + NativeConfigScript.CONFIG_PATH + "\""))
        assertTrue(script.contains(NativeConfigScript.MISSING_MARKER))
        assertTrue(script.startsWith("if [ -f "))
    }

    @Test
    fun writeScriptStagesThenRenames() {
        val script = NativeConfigScript.writeScript()
        val path = NativeConfigScript.CONFIG_PATH
        assertTrue(script.contains("set -e"))
        assertTrue(script.contains("mkdir -p \"" + path.substringBeforeLast('/') + "\""))
        assertTrue(script.contains("cat > \"" + path + ".new\""))
        assertTrue(script.contains("chmod 0640 \"" + path + ".new\""))
        assertTrue(script.contains("mv -f \"" + path + ".new\" \"" + path + "\""))
        // 属主跟随目录，不能让 config.json 变成 root:root 让相册读不了
        assertTrue(script.contains("chown \"\$(stat -c %u"))
        assertTrue(script.contains("restorecon \"" + path + "\""))
        // 直接截断原文件是不允许的：中途被杀会留下半截 JSON
        assertFalse(script.contains("> \"" + path + "\""))
    }

    @Test
    fun rejectsUnsafePaths() {
        assertTrue(NativeConfigScript.isSafePath(NativeConfigScript.CONFIG_PATH))
        assertFalse(NativeConfigScript.isSafePath("/data/data/com.miui.gallery/files/mgs/a\"b"))
        assertFalse(NativeConfigScript.isSafePath("/data/data/../etc/passwd"))
        assertFalse(NativeConfigScript.isSafePath("relative/config.json"))
        assertFalse(NativeConfigScript.isSafePath(""))
        try {
            NativeConfigScript.writeScript("/tmp/a;rm -rf /")
            throw AssertionError("应当拒绝带分号的路径")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("unsafe"))
        }
    }

    @Test
    fun mapsExitCodesToShortReasons() {
        assertEquals("mkdir_failed", NativeConfigScript.reasonOf(NativeConfigScript.EXIT_MKDIR))
        assertEquals("write_failed", NativeConfigScript.reasonOf(NativeConfigScript.EXIT_WRITE))
        assertEquals("chmod_failed", NativeConfigScript.reasonOf(NativeConfigScript.EXIT_CHMOD))
        assertEquals("chown_failed", NativeConfigScript.reasonOf(NativeConfigScript.EXIT_CHOWN))
        assertEquals("rename_failed", NativeConfigScript.reasonOf(NativeConfigScript.EXIT_RENAME))
        assertEquals("exit_1", NativeConfigScript.reasonOf(1))
    }
}
