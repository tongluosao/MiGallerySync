package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * STATUS-API v1 的解析：字段缺失当"未启用"、未知字段忽略、api/engine 不匹配即拒绝。
 *
 * <p>这些用例在 JVM 上真跑：报文读取走 [NativeJson]，不经过 android.jar 打桩的 org.json。
 */
class NativeStatusParserTest {

    private fun status(json: String): NativeEngineStatus {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应解析成功，实际 $parsed", parsed is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        return (parsed as NativeStatusParse.Ok<NativeEngineStatus>).value
    }

    private fun rejection(json: String): NativeStatusRejection {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应被拒绝，实际 $parsed", parsed is NativeStatusParse.Rejected)
        return (parsed as NativeStatusParse.Rejected).reason
    }

    @Test
    fun parsesEveryField() {
        val status = status(
            """
            {
              "engine": "mgs-native",
              "api": 1,
              "pid": 1234,
              "started_at": 1765000000,
              "mode": "read_only",
              "scan": {"state": "running", "files": 12, "queued": 3, "dup": 4, "errors": 1,
                       "budget_hit": true, "updated_at": 1765000123},
              "queue": {"pending": 2, "uploading": 1, "done": 900, "failed": 3,
                        "bytes_total": 4194304, "bytes_sent": 1048576, "updated_at": 1765000123},
              "webdav": {"reachable": true, "quota_used": -1, "quota_available": 107374182400,
                         "last_ok_at": 1765000100, "last_error": ""},
              "patch": {"synced_count": 42, "cloud_space_used": 1073741824, "cloud_space_total": -1}
            }
            """.trimIndent()
        )
        assertEquals(NativeStatusParser.ENGINE, status.engine)
        assertEquals(1, status.api)
        assertEquals(1234, status.pid)
        assertEquals(1765000000L, status.startedAt)
        assertEquals("read_only", status.mode)
        assertEquals("running", status.scan?.state)
        assertEquals(12L, status.scan?.files)
        assertEquals(3L, status.scan?.queued)
        assertEquals(4L, status.scan?.dup)
        assertEquals(1L, status.scan?.errors)
        assertEquals(true, status.scan?.budgetHit)
        assertEquals(2L, status.queue?.pending)
        assertEquals(1L, status.queue?.uploading)
        assertEquals(900L, status.queue?.done)
        assertEquals(3L, status.queue?.failed)
        assertEquals(4194304L, status.queue?.bytesTotal)
        assertEquals(1048576L, status.queue?.bytesSent)
        assertEquals(true, status.webdav?.reachable)
        assertEquals(-1L, status.webdav?.quotaUsed)
        assertEquals(107374182400L, status.webdav?.quotaAvailable)
        assertEquals("", status.webdav?.lastError)
        assertEquals(42L, status.patch?.syncedCount)
        assertEquals(1073741824L, status.patch?.cloudSpaceUsed)
        assertEquals(-1L, status.patch?.cloudSpaceTotal)
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val status = status(
            """
            {"engine": "mgs-native", "api": 1, "mode": "upload",
             "future_object": {"anything": [1, 2, 3]}, "future_scalar": "x", "future_bool": false}
            """.trimIndent()
        )
        assertEquals("upload", status.mode)
        assertNull(status.scan)
    }

    @Test
    fun missingSubsystemsAreNull() {
        val status = status("""{"engine": "mgs-native", "api": 1}""")
        assertNull(status.pid)
        assertNull(status.startedAt)
        assertNull(status.mode)
        assertNull(status.scan)
        assertNull(status.queue)
        assertNull(status.webdav)
        assertNull(status.patch)
    }

    @Test
    fun negativeNumbersAreKept() {
        val status = status(
            """{"engine": "mgs-native", "api": 1, "webdav": {"quota_used": -1, "quota_available": -1}}"""
        )
        assertEquals(-1L, status.webdav?.quotaUsed)
        assertEquals(-1L, status.webdav?.quotaAvailable)
    }

    @Test
    fun fractionalCountIsTreatedAsUnknown() {
        val status = status("""{"engine": "mgs-native", "api": 1, "scan": {"files": 1.5}}""")
        assertNull(status.scan?.files)
    }

    @Test
    fun stringEscapesSurvive() {
        val status = status(
            """{"engine": "mgs-native", "api": 1, "webdav": {"last_error": "a\"b\\c\u4e2d"}}"""
        )
        assertEquals("a\"b\\c中", status.webdav?.lastError)
    }

    @Test
    fun brokenJsonIsRejected() {
        assertEquals(NativeStatusRejection.NOT_JSON, rejection("""{"engine": "mgs-native", "api": 1"""))
        assertEquals(NativeStatusRejection.NOT_JSON, rejection(""))
        assertEquals(NativeStatusRejection.NOT_JSON, rejection("not json at all"))
    }

    @Test
    fun trailingGarbageIsRejected() {
        assertEquals(NativeStatusRejection.NOT_JSON, rejection("""{"engine": "mgs-native", "api": 1} x"""))
    }

    @Test
    fun nonObjectRootIsRejected() {
        assertEquals(NativeStatusRejection.NOT_OBJECT, rejection("[]"))
        assertEquals(NativeStatusRejection.NOT_OBJECT, rejection("1"))
    }

    @Test
    fun apiMustBeKnownVersion() {
        // v1 与 v2 都接受（字段只增不减，旧客户端要能用新引擎的报文）；
        // 不认识的版本、缺失、非数字一律拒绝
        assertEquals(1, status("""{"engine": "mgs-native", "api": 1}""").api)
        assertEquals(2, status("""{"engine": "mgs-native", "api": 2}""").api)
        assertEquals(NativeStatusRejection.API_MISMATCH, rejection("""{"engine": "mgs-native", "api": 3}"""))
        assertEquals(NativeStatusRejection.API_MISMATCH, rejection("""{"engine": "mgs-native"}"""))
        assertEquals(NativeStatusRejection.API_MISMATCH, rejection("""{"engine": "mgs-native", "api": "1"}"""))
    }

    @Test
    fun engineMustBeOurs() {
        assertEquals(
            NativeStatusRejection.ENGINE_MISMATCH,
            rejection("""{"engine": "someone-else", "api": 1}""")
        )
        assertEquals(NativeStatusRejection.ENGINE_MISMATCH, rejection("""{"api": 1}"""))
    }

    @Test
    fun v11FieldsAreParsed() {
        val status = status(
            """
            {"engine": "mgs-native", "api": 1, "mode": "upload",
             "safe_lock": true, "config_present": false,
             "journal": {"records": 5000, "bytes": 535458}}
            """.trimIndent()
        )
        assertEquals(true, status.safeLock)
        assertEquals(false, status.configPresent)
        assertEquals(false, status.configUnreadable)
        assertEquals(5000L, status.journal?.records)
        assertEquals(535458L, status.journal?.bytes)
    }

    @Test
    fun missingV11FieldsStayUnknown() {
        val status = status("""{"engine": "mgs-native", "api": 1}""")
        assertNull(status.safeLock)
        assertNull(status.configPresent)
        assertEquals(false, status.configUnreadable)
        assertNull(status.journal)
    }

    @Test
    fun explicitNullConfigIsUnknownNotUnreadable() {
        val status = status("""{"engine": "mgs-native", "api": 1, "config_present": null}""")
        assertNull(status.configPresent)
        assertEquals(false, status.configUnreadable)
    }

    @Test
    fun nonBooleanConfigIsUnreadable() {
        val status = status("""{"engine": "mgs-native", "api": 1, "config_present": "yes"}""")
        assertNull(status.configPresent)
        assertEquals(true, status.configUnreadable)
    }

    @Test
    fun journalKeepsNegativeAndIgnoresNonObject() {
        val negative = status(
            """{"engine": "mgs-native", "api": 1, "journal": {"records": -1, "bytes": -1}}"""
        )
        assertEquals(-1L, negative.journal?.records)
        assertEquals(-1L, negative.journal?.bytes)
        assertNull(status("""{"engine": "mgs-native", "api": 1, "journal": 7}""").journal)
    }

    @Test
    fun healthIsParsed() {
        val parsed = NativeStatusParser.parseHealth(
            """{"engine": "mgs-native", "api": 1, "pid": 99, "uptime_s": 42, "mode": "read_only"}"""
        )
        assertTrue(parsed is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        val health = (parsed as NativeStatusParse.Ok<NativeHealth>).value
        assertEquals(99, health.pid)
        assertEquals(42L, health.uptimeS)
        assertEquals("read_only", health.mode)
    }
}
