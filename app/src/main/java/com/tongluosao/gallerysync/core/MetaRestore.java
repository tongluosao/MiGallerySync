package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure decision engine for the mgs-meta/2 download/restore path (spec sections 5.4, 10, 13).
 *
 * <p>No Android classes. The Android side (DownloadQueue) only supplies:
 * a sidecar reader (HTTP), a file-level writer ({@link ExifWriter}), and a DB writer.
 */
public final class MetaRestore {

    /** State-API style counters (additive). */
    public static final class Stats {
        public final java.util.concurrent.atomic.AtomicLong v2Written = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong v1Upgraded = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong writeFailed = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong readFailed = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong invalid = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong backfillRuns = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong backfillDone = new java.util.concurrent.atomic.AtomicLong();
        public final java.util.concurrent.atomic.AtomicLong backfillFailed = new java.util.concurrent.atomic.AtomicLong();
        public volatile long lastBackfillMs;
        public final java.util.concurrent.atomic.AtomicLong pendingWrites = new java.util.concurrent.atomic.AtomicLong();
    }

    public interface SidecarReader {
        /** Read the sidecar for remotePath. Never throws; returns bytes or null (missing/error). */
        byte[] read(String remotePath);
    }

    /** File-level writer used to restore EXIF whitelist fields into JPEG originals. */
    public interface ExifWriter {
        /** Result tokens: APPLIED / NOOP / NOT_SUPPORTED / FAILED. */
        String write(File file, MetaV2.Exif exif);
    }

    /**
     * Apply a parsed metadata block to a landed file: length+sha256 binding, then the file-level
     * restore in spec order (EXIF before mtime so the mtime write is last).
     */
    public static final class FileOutcome {
        public final String status;      // ok | missing | invalid | unknown_schema | stale | sha_unknown | failed
        public final String reason;
        public final boolean fileWritten; // EXIF writer changed the bytes
        public final String applied;      // comma-joined applied fields (mtime, exif, ...)
        public final boolean retryable;

        FileOutcome(String status, String reason, boolean fileWritten, String applied, boolean retryable) {
            this.status = status;
            this.reason = reason;
            this.fileWritten = fileWritten;
            this.applied = applied;
            this.retryable = retryable;
        }
    }

    private MetaRestore() {
    }

    // ------------------------------------------------------------------ gating (J1)

    /**
     * True when the sidecar restore path may run for this config. restore_enabled=false
     * disables all sidecar-driven restore (sidecar read, mtime, EXIF, gallery rows, retry)
     * and keeps the legacy download behaviour; a missing config is treated as enabled.
     */
    public static boolean restoreEnabled(Config config) {
        return config == null || config.isMetaRestoreEnabled();
    }

    /** True when planMetaRestore should read the sidecar (config ready + restore enabled). */
    public static boolean shouldPlanSidecar(Config config) {
        return config != null && config.isReady() && restoreEnabled(config);
    }

    /** True when FinalizeTask may write sidecar-derived gallery fields to the cloud row. */
    public static boolean shouldApplyGalleryToRow(Config config, boolean sidecarOk) {
        return sidecarOk && restoreEnabled(config);
    }

    /** True when a meta-only retry should be enqueued after a file-level restore failure. */
    public static boolean shouldEnqueueMetaRetry(Config config) {
        return restoreEnabled(config);
    }

    // ------------------------------------------------------------------ normalization

    public static String normalizeRemotePath(String path) {
        if (path == null) return "";
        return path.replace('\\', '/');
    }

    /** Section 4.1: reject empty, > 4096 bytes, leading/trailing separators, controls, ., .., empty components. */
    public static boolean isSafeRel(String rel) {
        if (rel == null) return false;
        String value = rel.replace('\\', '/');
        if (value.isEmpty() || value.length() > 4096) return false;
        if (value.startsWith("/") || value.endsWith("/")) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    /** Any component starting with '.' (and not . / ..) is hidden. */
    public static boolean isHiddenRel(String rel) {
        if (rel == null || rel.isEmpty()) return true;
        for (String part : rel.replace('\\', '/').split("/", -1)) {
            if (part.startsWith(".") && !".".equals(part) && !"..".equals(part)) return true;
        }
        return false;
    }

    /** relative rel of remotePath under remoteRoot; null when the path is not under the root or has unsafe components. */
    public static String relativeRel(String remoteRoot, String remotePath) {
        if (remotePath == null || remotePath.isEmpty()) return null;
        String rel = RemoteHashes.relativeOf(remoteRoot, normalizeRemotePath(remotePath));
        if (rel == null) return null;
        if (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty() || !isSafeRel(rel)) return null;
        if (isHiddenRel(rel)) return null;
        return rel;
    }

    /** restore_path_hash = sha256(rel)[:8] (spec section 6). */
    public static String pathHash(String rel) {
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = d.digest(normalizeRemotePath(rel).getBytes(StandardCharsets.UTF_8));
            return MetaV2.hex(h).substring(0, 8);
        } catch (Exception e) {
            return "00000000";
        }
    }

    // ------------------------------------------------------------------ time merge

    /** Time evidence from sidecar + embedded file content with conflict resolution (spec 4.7/5.4). */
    public static final class TimeMerge {
        public final long mtimeMs;
        public final CaptureTime.Source mtimeSource;
        public final long takenMs;
        public final CaptureTime.Source takenSource;
        public final boolean conflict;

        TimeMerge(long mtimeMs, CaptureTime.Source mtimeSource, long takenMs,
                CaptureTime.Source takenSource, boolean conflict) {
            this.mtimeMs = mtimeMs;
            this.mtimeSource = mtimeSource;
            this.takenMs = takenMs;
            this.takenSource = takenSource;
            this.conflict = conflict;
        }
    }

    /**
     * Merge times: sidecar evidence first, then file content (sidecar wins on conflict),
     * optional gallery fallback, then registry mtime. Never uses writtenAtMs.
     */
    public static TimeMerge mergeTimes(File landed, String displayName, MetaV2 meta,
            long registryMtimeMs, TimeZone zone) {
        TimeZone z = zone == null ? TimeZone.getDefault() : zone;
        boolean v2 = meta != null && MetaV2.SCHEMA.equals(meta.schema);
        long mtime = meta != null ? meta.mtimeMs : 0L;
        CaptureTime.Source mtimeSource = mtime > 0L ? sourceOf(meta.mtimeSource) : CaptureTime.Source.UNKNOWN;
        if (mtime > 0L && !CaptureTimePriority.plausible(mtime)) mtime = 0L;

        long taken = 0L;
        CaptureTime.Source takenSource = CaptureTime.Source.UNKNOWN;
        if (meta != null && meta.takenMs > 0L) {
            taken = meta.takenMs;
            takenSource = v2 ? sourceOf(meta.takenSource) : CaptureTime.Source.SIDECAR;
        }
        if (taken <= 0L && meta != null && meta.gallery != null) {
            Long g = meta.gallery.dateTakenMs != null && CaptureTimePriority.plausible(meta.gallery.dateTakenMs)
                    ? meta.gallery.dateTakenMs : null;
            if (g == null && meta.gallery.mixedDateTimeMs != null
                    && CaptureTimePriority.plausible(meta.gallery.mixedDateTimeMs)) {
                g = meta.gallery.mixedDateTimeMs;
            }
            if (g != null) {
                taken = g;
                takenSource = CaptureTime.Source.CLOUD_ROW;
            }
        }
        long embedded = CaptureTimePriority.fromContent(landed);
        boolean conflict = false;
        if (taken > 0L) {
            if (CaptureTimePriority.plausible(embedded) && embedded != taken) {
                conflict = true;
            }
        } else if (CaptureTimePriority.plausible(embedded)) {
            taken = embedded;
            takenSource = CaptureTimePriority.contentSource(landed);
        }
        if (taken <= 0L) {
            long named = CaptureTimePriority.fromFileName(displayName, z);
            if (CaptureTimePriority.plausible(named)) {
                taken = named;
                takenSource = CaptureTime.Source.FILENAME;
            }
        }
        if (taken <= 0L && meta != null && meta.takenMs > 0L && !v2) {
            taken = meta.takenMs;
            takenSource = CaptureTime.Source.SIDECAR;
        }
        if (mtime <= 0L) {
            if (CaptureTimePriority.plausible(embedded)) {
                mtime = embedded;
                mtimeSource = CaptureTimePriority.contentSource(landed);
            } else if (!v2 && taken > 0L) {
                // Only legacy sidecars used capture time as a modification-time hint.
                mtime = taken;
                mtimeSource = takenSource;
            } else {
                long named = CaptureTimePriority.fromFileName(displayName, z);
                if (CaptureTimePriority.plausible(named)) {
                    mtime = named;
                    mtimeSource = CaptureTime.Source.FILENAME;
                } else if (CaptureTimePriority.plausible(registryMtimeMs)) {
                    mtime = registryMtimeMs;
                    mtimeSource = CaptureTime.Source.REGISTRY;
                }
            }
        }
        return new TimeMerge(mtime, mtimeSource, taken, takenSource, conflict);
    }

    private static CaptureTime.Source sourceOf(String wire) {
        if ("fs".equalsIgnoreCase(wire)) return CaptureTime.Source.SIDECAR;
        if ("gallery".equalsIgnoreCase(wire)) return CaptureTime.Source.CLOUD_ROW;
        if (wire == null) return CaptureTime.Source.UNKNOWN;
        for (CaptureTime.Source s : CaptureTime.Source.values()) {
            if (s.wire.equalsIgnoreCase(wire)) return s;
        }
        return CaptureTime.Source.UNKNOWN;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Read + validate + apply for one landed original.
     *
     * @param applyMtime     when false (finalize path) mtime is applied by the caller
     * @param restoreEnabled what the state file says about restore; true when absent
     */
    public static FileOutcome apply(File landed, String displayName, long actualLength,
            String actualSha256, SidecarReader reader, String remotePath, ExifWriter exifWriter,
            long registryMtimeMs, TimeZone zone, boolean applyMtime, boolean restoreEnabled) {
        if (reader == null || remotePath == null || remotePath.isEmpty()) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        byte[] raw;
        try {
            raw = reader.read(remotePath);
        } catch (RuntimeException e) {
            return new FileOutcome("failed", "io", false, "", true);
        }
        if (raw == null) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        return applyBytes(landed, displayName, actualLength, actualSha256, raw, exifWriter,
                registryMtimeMs, zone, applyMtime, restoreEnabled);
    }

    /**
     * Full restore entry (spec 10.1 steps 5-9): read sidecar with parse status, then apply.
     * A failed sidecar read (network/IO) is retryable and never treated as "missing".
     */
    public static FileOutcome applyWithStatus(File landed, String displayName, long actualLength,
            String actualSha256, MetaV2Support.ReadResult read, ExifWriter exifWriter,
            long registryMtimeMs, TimeZone zone, boolean applyMtime, boolean restoreEnabled) {
        if (read == null) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        if ("failed".equals(read.status)) {
            return new FileOutcome("failed", read.reason == null ? "io" : read.reason, false, "",
                    true);
        }
        if ("missing".equals(read.status)) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        return applyBytes(landed, displayName, actualLength, actualSha256, read.bytes, exifWriter,
                registryMtimeMs, zone, applyMtime, restoreEnabled);
    }

    /** Apply an already-read sidecar payload (finishDownload parses it once). */
    public static FileOutcome applyBytes(File landed, String displayName, long actualLength,
            String actualSha256, byte[] raw, ExifWriter exifWriter, long registryMtimeMs,
            TimeZone zone, boolean applyMtime, boolean restoreEnabled) {
        if (landed == null || !landed.isFile()) {
            return new FileOutcome("failed", "io", false, "", true);
        }
        if (raw == null) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        MetaV2.Envelope env = MetaV2.parse(raw);
        if (!env.ok()) {
            String status;
            switch (env.status) {
                case INVALID_SIZE: status = "invalid"; break;
                case INVALID_JSON: status = "invalid"; break;
                case UNKNOWN_SCHEMA: status = "unknown_schema"; break;
                case INVALID_FIELD: status = "invalid"; break;
                default: status = "missing"; break;
            }
            StatsRef.incrementInvalid();
            return new FileOutcome(status, env.reason == null ? env.status.name().toLowerCase(java.util.Locale.ROOT) : env.reason,
                    false, "", false);
        }
        MetaV2 meta = env.meta;
        if (actualLength < 0L || actualSha256 == null || !MetaV2.isSha256(actualSha256)) {
            return new FileOutcome("sha_unknown", "meta_sha_unknown", false, "", false);
        }
        if (!restoreEnabled) {
            // restore_enabled=false: never touch the landed file, not even for a v1 sidecar.
            return new FileOutcome("skipped", "readonly", false, "", false);
        }
        if (!MetaV2.SCHEMA.equals(meta.schema)) {
            // Legacy v1 weak restore: mtime/taken only when sha matches or v1 has no sha.
            if (meta.sha256 != null && !meta.sha256.equalsIgnoreCase(actualSha256)) {
                return new FileOutcome("stale", "mismatch_sha256", false, "", false);
            }
            TimeMerge tm = mergeTimes(landed, displayName, meta, registryMtimeMs, zone);
            boolean wroteMtime = false;
            if (applyMtime && tm.mtimeMs > 0L && landed.lastModified() != tm.mtimeMs) {
                if (!setMtime(landed, tm.mtimeMs)) {
                    return new FileOutcome("failed", "set_mtime", false, "", true);
                }
                wroteMtime = true;
            }
            return new FileOutcome("ok", null, false, wroteMtime ? "mtime" : "", false);
        }
        if (!meta.bindsTo(actualLength, actualSha256)) {
            return new FileOutcome("stale", "mismatch", false, "", false);
        }
        TimeMerge tm = mergeTimes(landed, displayName, meta, registryMtimeMs, zone);
        List<String> fields = new ArrayList<>();
        boolean fileWritten = false;
        String exifStatus = "not_supported";
        if (meta.embedded != null && meta.embedded.exif != null && exifWriter != null
                && isJpegName(landed.getName())) {
            try {
                exifStatus = exifWriter.write(landed, meta.embedded.exif);
            } catch (RuntimeException e) {
                exifStatus = "failed";
            }
            if ("APPLIED".equals(exifStatus)) {
                fields.add("exif");
                fileWritten = true;
            } else if ("FAILED".equals(exifStatus)) {
                return new FileOutcome("failed", "exif_write_failed", false,
                        String.join(",", fields), true);
            }
        }
        if (applyMtime && tm.mtimeMs > 0L && landed.lastModified() != tm.mtimeMs) {
            if (!setMtime(landed, tm.mtimeMs)) {
                return new FileOutcome("failed", "set_mtime", fileWritten,
                        String.join(",", fields), true);
            }
            fields.add("mtime");
        }
        if (tm.conflict) {
            fields.add("conflict");
        }
        return new FileOutcome("ok", null, fileWritten, String.join(",", fields), false);
    }

    /**
     * Apply only the remaining sidecar steps to an already restored local original (J4 retry):
     * binding is checked against the original raw length/SHA from the registry, EXIF is NOT
     * rewritten again (idempotent), only mtime/conflict are evaluated.
     */
    public static FileOutcome applyToRestored(File landed, String displayName, long rawLength,
            String rawSha256, byte[] raw, long registryMtimeMs, TimeZone zone, boolean applyMtime,
            boolean restoreEnabled) {
        if (landed == null || !landed.isFile()) {
            return new FileOutcome("failed", "io", false, "", true);
        }
        if (raw == null) {
            return new FileOutcome("missing", "not_found", false, "", false);
        }
        MetaV2.Envelope env = MetaV2.parse(raw);
        if (!env.ok()) {
            return new FileOutcome("invalid", env.reason == null ? "invalid" : env.reason, false, "",
                    false);
        }
        MetaV2 meta = env.meta;
        if (rawLength < 0L || rawSha256 == null || !MetaV2.isSha256(rawSha256)) {
            return new FileOutcome("sha_unknown", "meta_sha_unknown", false, "", false);
        }
        if (!restoreEnabled) {
            return new FileOutcome("skipped", "readonly", false, "", false);
        }
        if (!MetaV2.SCHEMA.equals(meta.schema)) {
            if (meta.sha256 != null && !meta.sha256.equalsIgnoreCase(rawSha256)) {
                return new FileOutcome("stale", "mismatch_sha256", false, "", false);
            }
        } else if (!meta.bindsTo(rawLength, rawSha256)) {
            return new FileOutcome("stale", "mismatch", false, "", false);
        }
        TimeMerge tm = mergeTimes(landed, displayName, meta, registryMtimeMs, zone);
        List<String> fields = new ArrayList<>();
        if (applyMtime && tm.mtimeMs > 0L && landed.lastModified() != tm.mtimeMs) {
            if (!setMtime(landed, tm.mtimeMs)) {
                return new FileOutcome("failed", "set_mtime", false, String.join(",", fields),
                        true);
            }
            fields.add("mtime");
        }
        if (tm.conflict) fields.add("conflict");
        return new FileOutcome("ok", null, false, String.join(",", fields), false);
    }

    /** Injectable mtime writer so JVM tests can exercise the post-EXIF failure branch (F12). */
    interface MtimeSetter {
        boolean set(File file, long ms);
    }

    static volatile MtimeSetter sMtimeSetter;

    private static boolean setMtime(File file, long ms) {
        MtimeSetter setter = sMtimeSetter;
        return setter != null ? setter.set(file, ms) : file.setLastModified(ms);
    }

    /**
     * Recompute and persist the post-write local digest after EXIF bytes were written (F12).
     * Callers must invoke this as soon as {@link FileOutcome#fileWritten} is true, even when the
     * outcome is a failure (e.g. set_mtime), so the retry can prove the restored local state.
     *
     * @return the post-write SHA-256 or null when it could not be computed
     */
    public static String persistPostWriteDigest(File landed, String rawSha256, String target,
            String remotePath, File dataDir) {
        if (landed == null || !landed.isFile()) return null;
        String sha;
        try {
            sha = MetaV2.sha256Of(landed);
        } catch (Throwable t) {
            return null;
        }
        if (sha == null || !MetaV2.isSha256(sha)) return null;
        if (dataDir != null && target != null && remotePath != null) {
            try {
                MetaV2Support.recordLocalDigest(dataDir, target, remotePath, rawSha256, sha,
                        landed.length());
            } catch (Throwable ignored) {
                // the caller still receives the sha; a later retry may recompute it
            }
        }
        return sha;
    }

    /**
     * True when the local file is the post-EXIF restored form, proven either by the in-memory
     * retry marker or by the persisted meta_local_digests entry (length must match).
     */
    public static boolean isRestoredLocal(File landed, String localSha256, long localLength,
            String[] persistedDigest) {
        if (landed == null || !landed.isFile()) return false;
        String current;
        try {
            current = MetaV2.sha256Of(landed);
        } catch (Throwable t) {
            return false;
        }
        if (current == null) return false;
        long len = landed.length();
        if (localSha256 != null && localSha256.equalsIgnoreCase(current)
                && (localLength <= 0L || localLength == len)) {
            return true;
        }
        if (persistedDigest != null && persistedDigest.length > 0 && persistedDigest[0] != null
                && persistedDigest[0].equalsIgnoreCase(current)) {
            long l = 0L;
            if (persistedDigest.length > 1 && persistedDigest[1] != null) {
                try {
                    l = Long.parseLong(persistedDigest[1]);
                } catch (NumberFormatException ignored) {
                    l = 0L;
                }
            }
            return l <= 0L || l == len;
        }
        return false;
    }

    private static boolean isJpegName(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }

    /** Simple static holder so apply() can bump the shared stats without threading a Stats param. */
    public static final class StatsRef {
        public static volatile Stats stats = new Stats();

        private StatsRef() {
        }

        public static void incrementInvalid() {
            Stats s = stats;
            if (s != null) s.invalid.incrementAndGet();
        }
    }

    // ------------------------------------------------------------------ gallery apply (pure)

    /** Result of applying gallery fields to one cloud row (spec 10.5). */
    public static final class GalleryApply {
        public final List<String> applied = new ArrayList<>();
        public final List<String> skipped = new ArrayList<>();
        public final List<String> failed = new ArrayList<>();
        public final boolean rowNotFound;
        public final boolean shaMismatch;

        GalleryApply(boolean rowNotFound, boolean shaMismatch) {
            this.rowNotFound = rowNotFound;
            this.shaMismatch = shaMismatch;
        }
    }

    /** Current cloud row state (queried by ScannerIngest). */
    public static final class RowState {
        public long dateTaken;
        public long mixedDateTime;
        public String description;
        public int isFavorite;
        public String sha1;
    }

    /**
     * Decide which gallery fields to fill; only fill blanks (never overwrite non-empty).
     */
    public static GalleryApply decideGallery(RowState row, String rowSha1, MetaV2.Gallery g,
            long takenMs) {
        if (row == null) {
            return new GalleryApply(true, false);
        }
        if (rowSha1 != null && !rowSha1.isEmpty() && row.sha1 != null && !row.sha1.isEmpty()
                && !rowSha1.equalsIgnoreCase(row.sha1)) {
            return new GalleryApply(false, true);
        }
        GalleryApply result = new GalleryApply(false, false);
        long write = CloudRowDates.decideWrite(row.dateTaken, row.mixedDateTime, takenMs);
        if (write > 0L) {
            result.applied.add("dateTaken");
            result.applied.add("mixedDateTime");
        } else {
            result.skipped.add("dateTaken");
        }
        if (g != null) {
            if (g.description != null && !g.description.isEmpty()
                    && (row.description == null || row.description.isEmpty())) {
                result.applied.add("description");
            } else if (g.description != null && !g.description.isEmpty()) {
                result.skipped.add("description");
            }
            if (Boolean.TRUE.equals(g.isFavorite) && row.isFavorite == 0) {
                result.applied.add("isFavorite");
            } else if (g.isFavorite != null) {
                result.skipped.add("isFavorite");
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ v1 -> v2 upgrade baseline

    /**
     * Merge a v1 baseline with locally generated fields (spec 5.3 / 4.7.7): local
     * embedded/media/gallery fill in, while the existing v1 mtime and takenMs are
     * absolute values that always win and are never re-derived from the local file.
     *
     * <p>v1 -> v2 upgrade time rules (§4.7.7): keep takenMs/takenSource and a valid
     * tzOffsetMinutes; when v1 carries a valid tz, takenLocal = renderUTC(takenMs +
     * tz*60000); when v1 has no tz, takenLocal is not written and the device timezone
     * is never inferred. A v1 without takenMs falls back to the locally derived value.
     */
    public static MetaV2 mergeV1Baseline(MetaV2 v1, MetaV2 local) {
        MetaV2 out = new MetaV2();
        out.schema = MetaV2.SCHEMA;
        out.length = local.length;
        out.sha256 = local.sha256;
        out.kind = local.kind;
        if (v1 != null && v1.hasMtime()) {
            out.mtimeMs = v1.mtimeMs;
            out.mtimeSource = v1.mtimeSource;
        } else if (local.hasMtime()) {
            out.mtimeMs = local.mtimeMs;
            out.mtimeSource = local.mtimeSource;
        }
        if (v1 != null && v1.hasTaken()) {
            out.takenMs = v1.takenMs;
            out.takenSource = (v1.takenSource != null && !v1.takenSource.isEmpty())
                    ? v1.takenSource : "sidecar";
            if (v1.takenLocal != null && !v1.takenLocal.isEmpty()
                    && MetaV2.parseLocalStamp(v1.takenLocal) != 0L) {
                out.takenLocal = v1.takenLocal;
            }
            if (v1.tzOffsetMinutes != null && v1.tzOffsetMinutes >= -840 && v1.tzOffsetMinutes <= 840) {
                out.tzOffsetMinutes = v1.tzOffsetMinutes;
                if (out.takenLocal == null) {
                    out.takenLocal = MetaV2.formatLocalStamp(
                            v1.takenMs + v1.tzOffsetMinutes * 60_000L, TimeZone.getTimeZone("UTC"));
                }
            }
        } else if (local.hasTaken()) {
            out.takenMs = local.takenMs;
            out.takenSource = local.takenSource;
            out.takenLocal = local.takenLocal;
            out.tzOffsetMinutes = local.tzOffsetMinutes;
        }
        out.media = local.media;
        out.embedded = local.embedded;
        out.gallery = local.gallery;
        out.generatorBackend = local.generatorBackend;
        out.generatorVersion = local.generatorVersion;
        out.writtenAtMs = local.writtenAtMs;
        out.previousSchema = v1 != null ? v1.schema : null;
        return out;
    }
}
