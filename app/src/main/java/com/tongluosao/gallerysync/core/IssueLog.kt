package com.tongluosao.gallerysync.core

/** Only reconstructed events and typed diagnostics can reach the public file writer. */
internal class IssueLog private constructor(val text: String, val events: Int) {
    data class Snapshot(
        val native: Boolean,
        val frameworkConnected: Boolean,
        val backup: Boolean,
        val wifiOnly: Boolean,
        val serverConfigured: Boolean,
        val state: NativeStatusUiState,
        val scanEnabled: Boolean? = null,
        val restoreEnabled: Boolean? = null
    )

    enum class Source { ENGINE, NATIVE, MODULE, QUEUE }

    companion object {
        private val versions = Regex("""[0-9]{1,2}\.[0-9]{1,2}\.[0-9]{1,3}(?:\.[0-9]{1,3})?(?:-[0-9]{1,5}-cn|-rc[1-9][0-9]?)?""")
        private val modes = setOf("read_only", "upload", "restore_dcim", "restore_test")
        private val events = """
            media_scan media_scan_reconcile media_scan_storage webdav_config control_listen
            slim_preview_auto slim_preview_upload slim_finish p3_off hook_registered hook_failed
            takeover_started takeover_skipped takeover_done takeover_query_failed ui_takeover_auto_start
            upload_begin upload_bytes_verified upload_bytes_mismatch upload_retry upload_give_up
            upload_probe_rejected upload_rejected upload_skip_remote_exists upload_ledger_verify_failed
            upload_ledger_requeue upload_phase download_phase upload_guard_probe_failed upload_ledger_skip_verified
            backend_probe native_init engine_init status_listen status_listen_failed control_disabled
            control_reject control_ok frb_install frb_hook_off p1a_hook_on p1a_hook_off p1a_skip p1c_skip
            scan_start scan_done scan_skip scan_failed queue_start queue_done queue_skip queue_failed
            upload_self_drive upload_self_drive_done upload_self_drive_skip upload_skip upload_ok
            upload_start upload_done upload_fail upload_failed upload_error remote_check
            download_self_drive download_self_drive_skip download_skip download_start download_done
            download_fail download_error download_ok download_digest_mismatch download_finalize_failed
            download_payload_rejected download_gate_rejected download_list_failed download_give_up
            auto_download_session_start auto_download_session_end auto_download_done auto_download_failed
            auto_download_skip auto_download_plan_failed mi_preview_guard mi_preview_guard_miss
            restore_skip restore_fail restore_disabled restore_start restore_done pending_meta_write
            meta_applied meta_invalid meta_conflict meta_stale meta_write_failed meta_read_failed
            meta_write_skipped meta_v2_written meta_v1_upgraded meta_backfill_done meta_backfill_start
            meta_backfill_skip meta_backfill_enum_fail meta_restore_failed meta_snapshot_fail
            slim_skip slim_start slim_done slim_fail slim_preview_skip slim_preview_upload_warn
            trash_move p1c_move_failed p1c_query_failed p1c_event command_failed capability_failed
            upload_deferred media_backup_wake media_backup_schedule host_sync_requested host_sync_request_failed
            backup_list_hook_failed app_start_bootstrap_failed remote_prefs_failed ui_test_failed
            ui_quota_failed ui_write_failed ui_write_probe_failed ui_probe_cleanup_failed
            ui_takeover_failed cloud_media_provider_skip cloud_media_query cloud_media_open
        """.trim().split(Regex("""\s+""")).toSet()
        private val reasons = """
            guard_not_ready scan_disabled mode_not_upload config_invalid safe_lock crash_flag no_url
            no_wifi read_only disabled download_disabled backfill_disabled engine_unavailable
            resume periodic queue_idle media_processing media_saved startup manual upload download backfill timeout cancelled no_root
            not_found missing invalid invalid_size bad_json bad_field unknown_schema invalid_too_large
            too_large stale mismatch_sha256 conflict remote_conflict no_local_original same_size
            InvalidUrl UnsupportedScheme BadPath TlsUnavailable TlsHandshake TlsVerify ResolveFailed
            ConnectFailed Timeout SendFailed RecvFailed BadResponse HeaderTooLarge BodyTooLarge
            TooManyRedirects CrossHostRedirect HttpStatus QuotaAbsent LocalIo Cancelled
            ContentLengthMismatch InsecureRedirect RedirectLoop integrity_fail downloaded_origin
            mi_native_preview slim_ledger slim_preview slim_preview_hash slim_size_unknown no_row lookup
            local_gone local_changed remote_same mkcol_failed transport bad_schema meta_disabled
            existing_complete mismatch_length meta_conflict meta_stale orphan_sidecar propfind_failed sha_read_failed
            existing_v2 unknown_kind bytes_not_verified no_ready_context request_write_failed
            io network tls auth forbidden offline no_space failed unsupported
        """.trim().split(Regex("""\s+""")).toSet()
        private val http = setOf("200","201","204","206","207","301","302","307","308","400","401",
            "403","404","405","408","409","410","412","413","416","423","429","500","501","502","503","504","507")
        private val engine = Regex("""^t=([0-9]{10}) pid=[0-9]+ (.*)$""")
        private val native = Regex("""^\[pid=\d+ uid=\d+] (?:t=([0-9]{13}) )?(.*)$""")
        private val android = Regex("""^\s*(\d{10})\.(\d{3})\s+\d+\s+\d+\s+([VDIWEF])\s+MiGallerySync\s*:\s*(.*)$""")
        private val levels = mapOf("V" to "TRACE", "D" to "DEBUG", "I" to "INFO", "W" to "WARN", "E" to "ERROR", "F" to "FATAL")
        private val counters = setOf("dirs", "files", "cand", "queued", "dup", "err", "errors", "excl", "unstable",
            "attempted", "uploaded", "skipped", "failed", "pending", "done", "failed_total", "count",
            "batch", "concurrency", "attempt", "interval_ms", "duration_ms", "ms", "max_files", "records", "post_processing")
        private val phases = setOf("prepare_start", "prepare_done", "resolve_start", "resolve_done",
            "probe_start", "probe_done", "put_start", "put_sent", "put_response_wait", "put_done",
            "verify_start", "verify_done", "sidecar_check", "get_start", "finalize_start", "finalize_done")
        private val flags = setOf("safe_lock", "crash", "config_valid", "config_present", "wifi_only",
            "wifi_blocked", "overwrite", "more", "budget", "byte_budget", "cancel", "ok", "dry_run", "hooked")
        private val number = Regex("""[0-9]{1,7}""")
        private fun validTime(value: Long?) = value?.takeIf { it in 946684800000L..4102444799999L }
        private fun reason(value: String) = when {
            value in reasons || (value.startsWith("http_") && value.drop(5) in http) -> value
            else -> "other"
        }

        private data class Entry(val time: Long?, val level: String, val source: Source, val action: String, val fields: String)

        private fun inferred(action: String, fields: Map<String, String>): String = when {
            action.endsWith("_fail") || action.endsWith("_failed") || action.endsWith("_error") ||
                action.endsWith("_give_up") || fields["ok"] == "0" || fields["config_valid"] == "0" ||
                listOf("err", "failed", "errors").any { (fields[it]?.toIntOrNull() ?: 0) > 0 } -> "ERROR*"
            action.endsWith("_retry") || action.endsWith("_invalid") || action.endsWith("_conflict") ||
                action.endsWith("_rejected") || fields["safe_lock"] == "1" || fields["crash"] == "1" ||
                fields["reason"] in setOf("no_wifi", "no_url", "timeout", "config_invalid", "safe_lock") ||
                fields["reason"]?.startsWith("http_") == true ||
                listOf("http", "code", "status").any { (fields[it]?.toIntOrNull() ?: 0) >= 400 } -> "WARN*"
            else -> "INFO*"
        }

        fun hasModuleEvent(text: String) = text.lineSequence().any { event(Source.MODULE, it) != null }

        private fun event(source: Source, line: String): Entry? {
            if (line.length > 4096) return null
            val stamp = when (source) {
                Source.ENGINE -> engine.matchEntire(line)
                Source.NATIVE -> native.matchEntire(line)
                Source.MODULE -> android.matchEntire(line)
                Source.QUEUE -> null
            }?.groupValues
            val millis = when (source) {
                Source.ENGINE -> stamp?.get(1)?.toLongOrNull()?.times(1000)
                Source.MODULE -> stamp?.let { (it[1] + it[2]).toLongOrNull() }
                else -> stamp?.get(1)?.toLongOrNull()
            }
            val level = if (source == Source.MODULE && stamp != null) levels[stamp[3]] else null
            val message = stamp?.last() ?: line
            val action = message.substringBefore(' ').removePrefix("event=").takeIf { it in events } ?: return null
            val isPhase = action == "upload_phase" || action == "download_phase"
            val fields = linkedMapOf<String, String>()
            for (part in message.split(' ', limit = 32).drop(1)) {
                val key = part.substringBefore('=')
                val value = part.substringAfter('=', "")
                if (key in fields) continue
                fields[key] = when {
                    isPhase && key == "name" && value in phases -> value
                    key == "reason" -> reason(value)
                    key == "mode" && value in modes -> value
                    key in setOf("http", "code", "status") && value in http -> value
                    key in flags && value in setOf("0", "1") -> value
                    key in counters && number.matches(value) -> value.toInt().toString()
                    key == "source" && value in setOf("upload", "download", "backfill", "restore") -> value
                    else -> continue
                }
            }
            val debug = source == Source.ENGINE && isPhase && message.startsWith("event=$action level=DEBUG ")
            return Entry(validTime(millis), level ?: (if (debug) "DEBUG" else inferred(action, fields)), source, action,
                fields.entries.joinToString(" ") { "${it.key}=${it.value}" })
        }

        // Only the operation and its outcome leave this function. Job numbers start fresh
        // on every export and cannot be used to identify the same file across reports.
        private fun queue(line: String, jobs: MutableMap<String, Int>): Entry? {
            if (line.length > 4096 || line.count { it == '{' || it == '[' } > 16 || !line.startsWith("{\"op\":")) return null
            val row = runCatching { org.json.JSONObject(line) }.getOrNull() ?: return null
            val op = row.optString("op")
            val action = when (op) {
                "enqueue" -> "upload_enqueue"
                "attempt" -> "upload_attempt"
                "ok" -> "upload_ok"
                "skip" -> "upload_skip"
                "fail" -> if (row.optLong("retry_at", 0) > 0) "upload_retry" else "upload_failed"
                else -> return null
            }
            val path = (row.opt("path") as? String)?.takeIf { it.isNotEmpty() } ?: return null
            val time = validTime(row.optLong("ts", 0)) ?: return null
            val job = jobs.getOrPut(path) { jobs.size + 1 }
            val detail = buildString {
                append("job=$job")
                val attempt = row.optInt("n", 0)
                if (attempt in 1..999) append(" attempt=$attempt")
                if (op == "skip" || op == "fail") {
                    append(" reason=" + reason(row.optString(if (op == "skip") "reason" else "err")))
                }
            }
            return Entry(time, inferred(action, emptyMap()), Source.QUEUE, action, detail)
        }

        fun build(snapshot: Snapshot, sdk: Int, app: String?, gallery: String?,
                  logs: Map<Source, String>): IssueLog {
            val out = StringBuilder("MiGallerySync / issue log v2\n")
            fun version(raw: String?) = raw?.takeIf { versions.matches(it) } ?: "unknown"
            fun count(value: Long?) = value?.takeIf { it in 0..9_999_999 }?.toString() ?: "?"
            out.appendLine("app=${version(app)} gallery=${version(gallery)} sdk=$sdk")
            with(snapshot) {
                out.appendLine("backend=${if (native) "native" else "java"} framework=$frameworkConnected")
                out.appendLine("backup=$backup wifi_only=$wifiOnly server_configured=$serverConfigured")
                out.appendLine("scan_enabled=$scanEnabled restore_enabled=$restoreEnabled status=${state.phase.name}")
                state.status?.let { s ->
                    out.appendLine("mode=${s.mode?.takeIf { it in modes } ?: "unknown"} safe_lock=${s.safeLock} config=${s.configPresent} webdav_reachable=${s.webdav?.reachable}")
                    s.scan?.run { out.appendLine("scan files=${count(files)} queued=${count(queued)} recorded=${count(dup)} errors=${count(errors)} budget_hit=$budgetHit") }
                    s.queue?.run { out.appendLine("queue pending=${count(pending)} uploading=${count(uploading)} done=${count(done)} failed=${count(failed)}") }
                    s.upload?.run { out.appendLine("upload done=${count(done)} skipped=${count(skipped)} failed=${count(failed)}") }
                    s.download?.run { out.appendLine("download enabled=$enabled paused=$paused done=${count(counters?.done)} failed=${count(counters?.failed)}") }
                }
            }
            val entries = mutableListOf<Entry>()
            val jobs = mutableMapOf<String, Int>()
            for (source in Source.entries) {
                val rows = logs[source]?.lineSequence()?.mapNotNull {
                    if (source == Source.QUEUE) queue(it, jobs) else event(source, it)
                }?.toList()?.takeLast(160).orEmpty()
                // Old native logs duplicate the engine stream and lack timestamps.
                // Keep a short startup trace rather than burying the latest timed events.
                if (source == Source.NATIVE) {
                    entries.addAll(rows.filter { it.time != null })
                    entries.addAll(rows.filter { it.time == null }.takeLast(16))
                } else entries.addAll(rows)
            }
            val format = java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
                .withZone(java.time.ZoneId.systemDefault())
            out.appendLine("\nLocal time               Level   Source   Event                         Details")
            out.appendLine("-".repeat(92))
            var undated = false
            for (row in entries.sortedBy { it.time ?: Long.MAX_VALUE }) {
                if (row.time == null && !undated) {
                    out.appendLine("\n[Undated events]")
                    undated = true
                }
                val time = row.time?.let { format.format(java.time.Instant.ofEpochMilli(it)) }
                    ?: "---- -- -- --:--:--.---"
                out.appendLine("$time  ${row.level.padEnd(6)}  ${row.source.name.padEnd(7)}  ${row.action.padEnd(28)}  ${row.fields}".trimEnd())
            }
            out.appendLine("\n* inferred level | ---- timestamp unavailable")
            return IssueLog(out.toString(), entries.size)
        }
    }
}
