package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * config.json 的写入侧：转义、嵌套、以及"写下去还能读回来"的往返。
 *
 * <p>往返这一条最要紧：写入器与读取器是两个实现，任何一边的转义规则变了，
 * 用户手改过的配置就会在保存后变成不合法的 JSON，而引擎那边是一票否决。
 */
class NativeJsonWriterTest {

    @Test
    fun writesScalars() {
        assertEquals("null", NativeJsonWriter.encode(null))
        assertEquals("true", NativeJsonWriter.encode(true))
        assertEquals("false", NativeJsonWriter.encode(false))
        assertEquals("42", NativeJsonWriter.encode(42))
        assertEquals("42", NativeJsonWriter.encode(42L))
        assertEquals("1765500000", NativeJsonWriter.encode(1765500000L))
        assertEquals("1.5", NativeJsonWriter.encode(1.5))
        assertEquals("\"mgs-native\"", NativeJsonWriter.encode("mgs-native"))
    }

    @Test
    fun escapesQuotesBackslashAndControls() {
        assertEquals("\"a\\\"b\"", NativeJsonWriter.encode("a\"b"))
        assertEquals("\"a\\\\b\"", NativeJsonWriter.encode("a\\b"))
        assertEquals("\"a\\nb\\tc\"", NativeJsonWriter.encode("a\nb\tc"))
        assertEquals("\"\\u0001\"", NativeJsonWriter.encode("\u0001"))
        assertEquals("\"\\u001f\"", NativeJsonWriter.encode("\u001f"))
    }

    @Test
    fun keepsChineseReadable() {
        // 中文原样写出去，不转成 \uXXXX：config.json 是给人排查用的
        assertEquals("\"相册原路径\"", NativeJsonWriter.encode("相册原路径"))
    }

    @Test
    fun writesObjectsAndArrays() {
        val value = linkedMapOf<String, Any?>(
            "restore" to linkedMapOf<String, Any?>("enabled" to true, "mode" to "album", "max_files" to 50),
            "list" to listOf(1, "two", null)
        )
        assertEquals(
            "{\"restore\":{\"enabled\":true,\"mode\":\"album\",\"max_files\":50},\"list\":[1,\"two\",null]}",
            NativeJsonWriter.encode(value)
        )
    }

    @Test
    fun roundTripsThroughReader() {
        val value = linkedMapOf<String, Any?>(
            "version" to 1L,
            "mode" to "restore_dcim",
            "restore" to linkedMapOf<String, Any?>(
                "enabled" to true,
                "mode" to "album",
                "allow_album" to true,
                "dry_run" to false,
                "max_files" to 50L,
                "max_bytes" to 0L
            ),
            "note" to "含引号 \" 与换行\n与反斜杠 \\"
        )
        val decoded = NativeJson.read(NativeJsonWriter.encode(value))
        assertEquals(value, decoded)
    }

    @Test
    fun rejectsNonFiniteNumbers() {
        try {
            NativeJsonWriter.encode(Double.NaN)
            fail("NaN 不是合法 JSON")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("non-finite"))
        }
    }

    @Test
    fun rejectsNonStringKey() {
        try {
            NativeJsonWriter.encode(mapOf(1 to "x"))
            fail("JSON 对象的键必须是字符串")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("key"))
        }
    }
}
