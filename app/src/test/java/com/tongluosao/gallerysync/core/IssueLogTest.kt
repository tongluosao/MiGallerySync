package com.tongluosao.gallerysync.core

import org.junit.Assert.*
import org.junit.Test

class IssueLogTest {
    private val snapshot = IssueLog.Snapshot(true, true, true, true, true, NativeStatusUiState())
    private fun build(raw: String) = IssueLog.build(snapshot, 37, "1.3.0", "5.4.2.26-1008-cn",
        mapOf(IssueLog.Source.ENGINE to raw))

    @Test fun reportsRcVersionWithoutAllowingArbitrarySuffixes() {
        fun header(version: String) = IssueLog.build(snapshot, 37, version, "5.4.3.12-1116-cn",
            emptyMap()).text.lineSequence().drop(1).first()
        assertEquals("app=1.3.2-rc1 gallery=5.4.3.12-1116-cn sdk=37", header("1.3.2-rc1"))
        assertTrue(header("1.3.2-rc1-private").startsWith("app=unknown "))
    }

    @Test fun uploadBatchProgressIsVisibleWithoutMediaDetails() {
        val report = build("""
            queue_done attempted=50 pending=3039 budget=1 byte_budget=0 batch=1 more=1 path=/private
            queue_done attempted=39 pending=0 budget=0 batch=62 more=0 name=private
            event=meta_backfill_skip reason=mismatch_length
            queue_done batch=private more=private
        """.trimIndent()).text
        assertTrue("byte_budget=0 batch=1 more=1" in report)
        assertTrue("batch=62 more=0" in report)
        assertTrue("reason=mismatch_length" in report)
        assertFalse("private" in report)
    }

    @Test fun knownDebugStagesSurviveWithoutFreeTextOrMediaKeys() {
        val report = IssueLog.build(snapshot, 37, null, null, mapOf(
            IssueLog.Source.ENGINE to """
                t=1798032031 pid=42 event=upload_phase level=DEBUG name=verify_start path=/private
                t=1798032032 pid=42 event=download_phase level=DEBUG name=get_start token=secret
                t=1798032033 pid=42 event=upload_phase level=DEBUG name=secret
            """.trimIndent(),
            IssueLog.Source.MODULE to "1798032034.123  123  456 D MiGallerySync: event=upload_phase name=probe_done key=private ms=324"
        ))
        assertEquals(4, report.events)
        assertEquals(4, report.text.lines().count { "DEBUG" in it })
        for (value in listOf("name=verify_start", "name=get_start", "name=probe_done", "ms=324")) {
            assertTrue(value, value in report.text)
        }
        assertFalse("secret" in report.text || "private" in report.text || "token" in report.text)
    }

    @Test fun neverCopiesPathsSecretsOrFreeText() {
        val raw = """
            t=1798032031 pid=24296 event=upload_self_drive_skip reason=no_wifi token=secret
            event=ui_test_failed target=https://alice:password@10.0.2.2/dav?token=sig code=401
            Authorization: Basic YTpi
            Cookie: sessionId=abc123
            event=meta_invalid reason=invalid_size name=我的照片.jpg rel_hash=deadbeef gps=25.123
            at Exception /data/user/0/com.example/stack
            event=download_fail reason=private.example path=/sdcard/DCIM/Camera/1234.mp4
            event=unknown_123456789 realName=张三
        """.trimIndent()
        assertEquals(4, build(raw).events)
        assertEquals(build("""
            t=1798032031 pid=77 event=upload_self_drive_skip reason=no_wifi
            ui_test_failed code=401
            meta_invalid reason=invalid_size
            download_fail reason=other
        """.trimIndent()).text, build(raw).text)
    }

    @Test fun rejectsInjectedValuesAndMalformedLines() {
        val raw = "event=download_fail reason=http_401x mode=upload/secret code=12345678 status=403%20ip\n" +
            "event=download_fail\tsecret\nunknown=secret\n[pid=91 uid=28] engine_init mode=upload safe_lock=0\n" +
            "scan_done uid=" + "a".repeat(8192)
        // An untrusted native-style line in the engine stream must not be attributed to ENGINE.
        assertEquals(build("download_fail reason=other").text, build(raw).text)
        val nativeOnly = IssueLog.build(snapshot, 37, null, null, mapOf(
            IssueLog.Source.NATIVE to "[pid=91 uid=28] engine_init mode=upload safe_lock=0"
        ))
        assertTrue(nativeOnly.text.contains("mode=upload safe_lock=0"))
        assertFalse(nativeOnly.text.contains("pid="))
    }

    @Test fun issuesRemainDiagnosableWithoutPersonalStatusFields() {
        val status = NativeEngineStatus("private", 2, pid = 987654, mode = "restore_dcim",
            scan = NativeEngineStatus.Scan(files = 3026, queued = 0, dup = 3026, errors = 0),
            items = listOf(NativeEngineStatus.Item(name = "private.jpg", rel = "secret", pathHash = "hash")),
            webdav = NativeEngineStatus.WebDav(lastError = "private", quotaUsed = 987654),
            queue = NativeEngineStatus.Queue(failed = 2, bytesSent = 987654))
        val report = IssueLog.build(snapshot.copy(state = NativeStatusUiState(status = status, lastError = "secret")),
            33, "1.3.0-secret", "private", emptyMap())
        assertTrue(report.text.contains("mode=restore_dcim"))
        assertTrue(report.text.contains("files=3026 queued=0 recorded=3026 errors=0"))
        assertTrue(report.text.contains("failed=2"))
        for (token in listOf("secret", "private", "987654", "hash")) assertFalse(report.text.contains(token))
        assertEquals(0, report.events)
    }

    @Test fun originAndWindowAreBounded() {
        val log = build("event=upload_skip\n" + "event=meta_invalid reason=http_404\n".repeat(300))
        assertEquals(160, log.events)
        assertFalse(log.text.contains("upload_skip"))
        assertTrue(log.text.contains("gallery=5.4.2.26-1008-cn"))
        assertTrue(log.text.contains("reason=http_404"))
    }

    private class Fake(val response: ShellResult? = null) : RootShell {
        val scripts = mutableListOf<String>()
        override fun exec(script: String, stdin: String?): ShellResult {
            scripts.add(script)
            return response ?: throw RootUnavailableException("secret")
        }
    }

    @Test fun noRootFallsBackToModuleLogOnly() {
        val local = Fake(ShellResult(0, "event=ui_test_failed code=403\n"))
        val logs = IssueLogReader(Fake(), local).read(true)
        assertEquals(setOf(IssueLog.Source.MODULE), logs.keys)
        assertTrue(local.scripts.single().contains("-s MiGallerySync:V"))
        assertEquals(1, IssueLog.build(snapshot, 33, null, null, logs).events)
    }

    @Test fun ignoredRootBufferDoesNotHideAppEvents() {
        val local = Fake(ShellResult(0, "1798032031.231  12  34 I MiGallerySync: backend_probe reason=no_root"))
        val logs = IssueLogReader(Fake(ShellResult(0, "--------- beginning of main\n")), local).read(false)
        assertTrue(IssueLog.build(snapshot, 33, null, null, logs).text.contains("reason=no_root"))
    }

    @Test fun sourceFailureStillAllowsStatusOnly() {
        for (native in listOf(false,true)) {
            val logs = IssueLogReader(Fake(ShellResult(1,"event=upload_start")), Fake()).read(native)
            assertEquals(0, IssueLog.build(snapshot, 33, null, null, logs).events)
        }
    }

    @Test fun engineNativeAndJavaAreKeptSeparate() {
        val root = Fake(ShellResult(0, "scan_done\n__MGS_NATIVE__\n[pid=91 uid=28] native_init\n__MGS_QUEUE__\n\n__MGS_MODULE__\nbackend_probe\n"))
        val logs = IssueLogReader(root, Fake()).read(true)
        assertEquals(3, IssueLog.build(snapshot, 37, null, null, logs).events)
        assertEquals("scan_done", logs[IssueLog.Source.ENGINE])
        assertEquals("backend_probe\n", logs[IssueLog.Source.MODULE])
        for (file in listOf("config.json","control.token","journal.log","queue.snap","gallery.db"))
            assertFalse(root.scripts.single().contains(file))
    }

    @Test fun chronologicalAcrossProcessesAndRealLevelsWin() {
        val logs = mapOf(
            IssueLog.Source.MODULE to "  1798032031.231  1212  3456 W MiGallerySync: event=ui_test_failed target=private code=403",
            IssueLog.Source.NATIVE to "[pid=2 uid=3] t=1798032030123 engine_init mode=upload\n[pid=2 uid=3] native_init",
            IssueLog.Source.ENGINE to "t=1798032031 pid=24296 queue_done attempted=1 failed=1 bytes_sent=8765"
        )
        val log = IssueLog.build(snapshot, 37, null, null, logs)
        val rows = log.text.lines().filter { it.contains("  ENGINE") || it.contains("  MODULE") || it.contains("  NATIVE") }
        assertEquals(4, rows.size)
        assertTrue(rows[0].contains(".123  INFO*") && rows[0].contains("engine_init"))
        assertTrue(rows[1].contains("ERROR*") && rows[1].contains("attempted=1 failed=1"))
        assertTrue(rows[2].contains(".231  WARN ") && rows[2].contains("code=403"))
        assertTrue(rows[3].startsWith("----"))
        for (value in listOf("1212  3456", "private", "24296", "8765")) assertFalse(log.text.contains(value))
    }

    @Test fun queueTraceJoinsRetriesWithoutExposingPathOrDigest() {
        val rows = """
            {"op":"enqueue","path":"private/abc.jpg","ts":1798032031000}
            {"op":"attempt","path":"private/abc.jpg","n":1,"ts":1798032031001}
            {"op":"fail","path":"private/abc.jpg","err":"http_429","retry_at":1798032031123,"ts":1798032031002}
            {"op":"skip","path":"private/def.jpg","reason":"remote_same","ts":1798032031123}
            {"op":"ok","path":"private/abc.jpg","sha256":"abc123","ts":1798032031345}
            {"op":"fail","path":"private/def.jpg","err":"private","ts":1798032031456}
            {"op":"bad","path":"private/def.jpg","ts":1798032031456}
            {"op": invalid
        """.trimIndent()
        val log = IssueLog.build(snapshot, 33, null, null, mapOf(IssueLog.Source.QUEUE to rows))
        assertEquals(6, log.events)
        assertTrue(log.text.contains("job=1 reason=http_429"))
        assertTrue(log.text.contains("job=2 reason=remote_same"))
        assertTrue(log.text.contains("job=2 reason=other"))
        assertTrue(log.text.contains("WARN*"))
        for (token in listOf("private", "abc", "def.jpg", "sha256", "1798032031123")) assertFalse(log.text.contains(token))
    }

    @Test fun transportReasonsRemainDistinctAndUnknownTextIsDropped() {
        val events = listOf("RecvFailed", "ResolveFailed", "SendFailed", "mi_native_preview", "downloaded_origin")
        val text = build((events + "SendFailed:secret").joinToString("\n") { "event=upload_retry reason=$it" }).text
        for (reason in events) assertTrue(text.contains("reason=$reason"))
        assertTrue(text.contains("reason=other"))
        assertFalse(text.contains("secret"))
    }
}
