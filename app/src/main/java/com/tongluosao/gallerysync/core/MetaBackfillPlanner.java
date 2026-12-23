package com.tongluosao.gallerysync.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure planner/state machine for the legacy remote sidecar backfill (spec section 8/9).
 * IO (HTTP, file hashing) is injected so the whole state machine runs on the JVM.
 */
public final class MetaBackfillPlanner {

    public interface Remote {
        /** Size of the remote original; -1 missing, -2 unknown (error). */
        long originalSize(String remoteRel);

        /** Size of the existing sidecar; -1 missing, -2 unknown. */
        long sidecarSize(String remoteRel);

        /**
         * Existing sidecar read result (F23): explicit four-state MISSING / READ_ERROR /
         * INVALID / OK. Never null; a missing sidecar is {@link SidecarRead#missing()}, not
         * a null byte array (which used to conflate read errors, broken content and absence).
         */
        SidecarRead readSidecar(String remoteRel);

        /** Trusted .mgs-hashes full-file sha for the remote original, or null. */
        String trustedHashSha(String remoteRel, long remoteSize);

        /** Full remote original sha256 (read back); null on failure. */
        String streamRemoteSha(String remoteRel);

        /** Upload the v2 sidecar; true on success. */
        boolean putSidecar(String remoteRel, byte[] body);

        /** Enumerate remote original rels under root (bounded). */
        List<String> listRemoteOriginals(String cursor, int limit);
    }

    /** Explicit state of the existing remote sidecar read (F23). */
    public enum SidecarState { MISSING, READ_ERROR, INVALID, OK }

    /**
     * Result of reading the existing remote sidecar. Only {@link SidecarState#MISSING} may
     * lead to generating and PUTting a new v2; READ_ERROR and INVALID never PUT/overwrite.
     */
    public static final class SidecarRead {
        public final SidecarState state;
        public final byte[] bytes;
        public final String reason;

        private SidecarRead(SidecarState state, byte[] bytes, String reason) {
            this.state = state;
            this.bytes = bytes;
            this.reason = reason;
        }

        public static SidecarRead missing() {
            return new SidecarRead(SidecarState.MISSING, null, "not_found");
        }

        public static SidecarRead ok(byte[] bytes) {
            return new SidecarRead(SidecarState.OK, bytes, null);
        }

        public static SidecarRead readError(String reason) {
            return new SidecarRead(SidecarState.READ_ERROR, null,
                    reason == null || reason.isEmpty() ? "io" : reason);
        }

        public static SidecarRead invalid(String reason) {
            return new SidecarRead(SidecarState.INVALID, null,
                    reason == null || reason.isEmpty() ? "bad_field" : reason);
        }
    }

    public interface Local {
        /** Resolved local original file for rel, or null. */
        File resolveLocalOriginal(String rel);

        /** Last-modified snapshot used as baseline; 0 when unknown. */
        long lastModified(File file);
    }

    public static final class State {
        public int version = 2;
        public String target = "";
        public String cursor = "";
        public final List<String> done = new ArrayList<>();
        public final Map<String, String> failed = new LinkedHashMap<>();
        public long lastRunMs;
        public final List<Pending> pendingMetaWrites = new ArrayList<>();

        public static final class Pending {
            public String rel;
            public String sha256;
            public long length;
            public long since;
        }
    }

    public static final class Outcome {
        public final String rel;
        public final String action;   // written | upgraded | idempotent | conflict | stale | invalid | no_local_original | mismatch_length | mismatch_sha256 | orphan_sidecar | failed | skipped_cancelled | skipped_done
        public final String reason;

        Outcome(String rel, String action, String reason) {
            this.rel = rel;
            this.action = action;
            this.reason = reason;
        }
    }

    public static final class RunResult {
        public int puts;
        public int processed;
        public int cancelled;
        public final List<Outcome> outcomes = new ArrayList<>();
        public final Map<String, Integer> counts = new LinkedHashMap<>();
    }

    private static final int ZSTD_LIMIT_DONE = 5000;
    private static final int PENDING_LIMIT = 10000;

    public State state = new State();
    private int mSincePersist;
    private long mLastPersistAt;

    public void setState(State s) {
        state = s == null ? new State() : s;
    }

    public boolean isDone(String rel, String sha) {
        if (rel == null || sha == null) return false;
        return state.done.contains(rel + "|" + sha);
    }

    public void markDone(String rel, String sha) {
        String key = rel + "|" + sha;
        if (!state.done.contains(key)) {
            state.done.add(key);
        }
        while (state.done.size() > ZSTD_LIMIT_DONE) {
            state.done.remove(0);
        }
        state.failed.remove(rel);
    }

    /** Add a pending meta write (dedupe by rel+sha, LRU <=10000). */
    public void addPending(String rel, String sha, long length, long now) {
        for (int i = 0; i < state.pendingMetaWrites.size(); i++) {
            State.Pending p = state.pendingMetaWrites.get(i);
            if (rel.equals(p.rel) && sha != null && sha.equals(p.sha256)) {
                state.pendingMetaWrites.remove(i);
                state.pendingMetaWrites.add(p);
                return;
            }
        }
        State.Pending p = new State.Pending();
        p.rel = rel;
        p.sha256 = sha;
        p.length = length;
        p.since = now;
        state.pendingMetaWrites.add(p);
        while (state.pendingMetaWrites.size() > PENDING_LIMIT) {
            state.pendingMetaWrites.remove(0);
        }
    }

    public void removePending(String rel, String sha) {
        for (int i = state.pendingMetaWrites.size() - 1; i >= 0; i--) {
            State.Pending p = state.pendingMetaWrites.get(i);
            if (p.rel.equals(rel) && (sha == null || sha.equals(p.sha256))) {
                state.pendingMetaWrites.remove(i);
            }
        }
    }

    /**
     * Decide what to do for one rel. Pure: no IO. Returns null when nothing to do.
     *
     * @param remoteSize     remote original length or -1 missing
     * @param localExists    local original exists and equal size checked by caller
     * @param sidecarPresent whether sidecar bytes were fetched
     */
    /**
     * Field-level completeness (F14, mirrors C++ sidecar_complete): when the local probe embedded
     * block is known, a v2 sidecar is complete only when it covers every exif/mp4/xmp/icc field
     * and digest the local original carries. An older sidecar that is richer than the local probe
     * is kept (never downgraded).
     *
     * <p>F23: the existing sidecar state is explicit. Only MISSING yields "written"; READ_ERROR
     * yields "failed" and INVALID (bad JSON/fields/size/unknown schema) yields "invalid" — neither
     * may generate or PUT. OK requires the parsed sidecar; a null sidecar is invalid, never
     * treated as absent.
     */
    public static Planned plan(String rel, long remoteSize, boolean localOriginalUsable,
            boolean localSizeMatches, String localSha, SidecarState sidecarState, MetaV2 sidecar,
            MetaV2.Embedded localEmbedded) {
        if (remoteSize < 0L) {
            return new Planned("orphan_sidecar", "not_found");
        }
        if (!localOriginalUsable) {
            return new Planned("no_local_original", "no_local_original");
        }
        if (!localSizeMatches) {
            return new Planned("mismatch_length", "mismatch_length");
        }
        if (sidecarState == null || sidecarState == SidecarState.READ_ERROR) {
            return new Planned("failed", "read_failed");
        }
        if (sidecarState == SidecarState.INVALID) {
            return new Planned("invalid", "bad_field");
        }
        if (sidecarState == SidecarState.MISSING) {
            return new Planned("written", null);
        }
        // OK: parsed sidecar must be present; never fall through to the "written" path.
        if (sidecar == null) {
            return new Planned("invalid", "bad_field");
        }
        if (MetaV2.SCHEMA.equals(sidecar.schema)) {
            boolean binds = sidecar.bindsTo(remoteSize, localSha);
            if (binds) {
                // Field-level completeness (F14/F20). With a local probe, compare what the
                // original actually carries; without one, keep the legacy presence check
                // (unreadable formats are complete by definition, J7). A complete v2 sidecar is
                // always idempotent (0 PUT) regardless of generator/writtenAtMs/mtime/taken/
                // gallery differences, matching C++ sidecar_complete (spec §4.4/§8.2).
                boolean complete;
                if (localEmbedded != null) {
                    complete = MetaSidecarBuilder.embeddedComplete(sidecar.embedded,
                            localEmbedded);
                } else {
                    boolean readable = MetaSidecarBuilder.isEmbeddedReadable(
                            sidecar.media == null ? null : sidecar.media.format);
                    complete = sidecar.embedded != null || !"image".equals(sidecar.kind)
                            || !readable;
                }
                return complete ? new Planned("idempotent", null)
                        : new Planned("upgraded", null);
            }
            String why = sidecar.length != remoteSize ? "mismatch_length" : "mismatch_sha256";
            return new Planned("conflict", why);
        }
        // v1 sidecar: upgrade only when the binding agrees; otherwise never overwrite.
        if (sidecar.length != remoteSize) {
            return new Planned("conflict", "mismatch_length");
        }
        if (sidecar.sha256 != null && !sidecar.sha256.equalsIgnoreCase(localSha)) {
            return new Planned("conflict", "mismatch_sha256");
        }
        return new Planned("upgraded", null);
    }

    public static final class Planned {
        public final String action;
        public final String reason;

        Planned(String action, String reason) {
            this.action = action;
            this.reason = reason;
        }
    }

    /** Deterministic JSON serialization of metadata_v2_state.json. */
    public static String serializeState(State s) {
        StringBuilder out = new StringBuilder(256);
        out.append("{\"version\":2,\"target\":").append(MetaV2.quote(s.target == null ? "" : s.target));
        out.append(",\"cursor\":").append(MetaV2.quote(s.cursor == null ? "" : s.cursor));
        out.append(",\"mediaCheck\":1,\"done\":[");
        for (int i = 0; i < s.done.size(); i++) {
            if (i > 0) out.append(',');
            out.append(MetaV2.quote(s.done.get(i)));
        }
        out.append("],\"failed\":{");
        boolean first = true;
        for (Map.Entry<String, String> e : s.failed.entrySet()) {
            if (!first) out.append(',');
            first = false;
            out.append(MetaV2.quote(e.getKey())).append(':').append(MetaV2.quote(e.getValue()));
        }
        out.append("},\"lastRunMs\":").append(s.lastRunMs);
        out.append(",\"pendingMetaWrites\":[");
        for (int i = 0; i < s.pendingMetaWrites.size(); i++) {
            State.Pending p = s.pendingMetaWrites.get(i);
            if (i > 0) out.append(',');
            out.append("{\"rel\":").append(MetaV2.quote(p.rel))
                    .append(",\"sha256\":").append(MetaV2.quote(p.sha256))
                    .append(",\"length\":").append(p.length)
                    .append(",\"since\":").append(p.since).append('}');
        }
        out.append("]}\n");
        return out.toString();
    }

    /** Parse state file; corrupt input yields an empty state (spec 7.3). */
    @SuppressWarnings("unchecked")
    public static State parseState(byte[] raw) {
        State s = new State();
        if (raw == null || raw.length == 0) return s;
        Object root;
        try {
            root = JsonStrict.parseUtf8(raw);
        } catch (RuntimeException bad) {
            return s;
        }
        if (!(root instanceof Map)) return s;
        Map<String, Object> m = (Map<String, Object>) root;
        Object target = m.get("target");
        if (target instanceof String) s.target = (String) target;
        Object cursor = m.get("cursor");
        if (cursor instanceof String) s.cursor = (String) cursor;
        Object done = m.get("done");
        // Revisit files marked done by older probes that missed JPEG dimensions.
        Object revision = m.get("mediaCheck");
        boolean current = revision instanceof Number && ((Number) revision).intValue() == 1;
        if (!current) s.cursor = "";
        if (current && done instanceof List) {
            for (Object o : (List<Object>) done) {
                if (o instanceof String && s.done.size() < ZSTD_LIMIT_DONE) s.done.add((String) o);
            }
        }
        Object failed = m.get("failed");
        if (failed instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) failed).entrySet()) {
                if (e.getValue() instanceof String) s.failed.put(e.getKey(), (String) e.getValue());
            }
        }
        Object lastRun = m.get("lastRunMs");
        if (lastRun instanceof Number) s.lastRunMs = ((Number) lastRun).longValue();
        Object pending = m.get("pendingMetaWrites");
        if (pending instanceof List) {
            for (Object o : (List<Object>) pending) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> pm = (Map<String, Object>) o;
                State.Pending p = new State.Pending();
                Object rel = pm.get("rel");
                if (!(rel instanceof String)) continue;
                p.rel = (String) rel;
                Object sha = pm.get("sha256");
                p.sha256 = sha instanceof String ? (String) sha : null;
                Object len = pm.get("length");
                p.length = len instanceof Number ? ((Number) len).longValue() : 0L;
                Object since = pm.get("since");
                p.since = since instanceof Number ? ((Number) since).longValue() : 0L;
                s.pendingMetaWrites.add(p);
            }
        }
        return s;
    }

    /**
     * Drive a backfill run over the remote enumeration.
     *
     * @param cancel cancellation probe (checked every step)
     * @param throttleMs sleep between items (0 in tests); honors cancellation
     * @param maxFiles  0 = unlimited
     * @param clock     now millis provider
     */
    /** Optional per-rel album row snapshot (cloud row) used when (re)generating a sidecar (F13). */
    public interface GallerySource {
        MetaV2.Gallery gallery(String rel);
    }

    public RunResult run(Remote remote, Local local, Set<String> onlyRels, AtomicCancel cancel,
            int throttleMs, int maxFiles, long clockNow, java.util.function.LongSupplier clock) {
        return run(remote, local, onlyRels, cancel, throttleMs, maxFiles, clockNow, clock, null);
    }

    public RunResult run(Remote remote, Local local, Set<String> onlyRels, AtomicCancel cancel,
            int throttleMs, int maxFiles, long clockNow, java.util.function.LongSupplier clock,
            GallerySource gallerySource) {
        RunResult result = new RunResult();
        long now0 = clock == null ? clockNow : clock.getAsLong();
        List<String> rels;
        try {
            rels = remote.listRemoteOriginals(state.cursor == null ? "" : state.cursor, 200);
        } catch (RuntimeException e) {
            rels = new ArrayList<>();
        }
        if (onlyRels != null) {
            List<String> filtered = new ArrayList<>();
            for (String r : rels) {
                if (onlyRels.contains(r)) filtered.add(r);
            }
            rels = filtered;
        }
        int limit = maxFiles <= 0 ? Integer.MAX_VALUE : maxFiles;
        for (String rel : rels) {
            if (cancel != null && cancel.cancelled()) {
                result.cancelled = 1;
                break;
            }
            if (result.processed >= limit) break;
            result.processed++;
            long stepNow = clock == null ? clockNow : Math.max(clockNow, clock.getAsLong());
            MetaV2.Gallery gallery = gallerySource == null ? null : gallerySource.gallery(rel);
            Outcome outcome = processOne(rel, remote, local, stepNow, null, true, true, gallery);
            result.outcomes.add(outcome);
            if ("written".equals(outcome.action) || "upgraded".equals(outcome.action)) {
                result.puts++;
            }
            result.counts.merge(outcome.action, 1, Integer::sum);
            state.cursor = rel;
            mSincePersist++;
            if (mSincePersist >= 50) {
                mSincePersist = 0;
            }
            if (throttleMs > 0) {
                if (cancel != null) {
                    if (!cancel.sleep(throttleMs)) {
                        result.cancelled = 1;
                        break;
                    }
                } else {
                    try {
                        Thread.sleep(throttleMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        result.cancelled = 1;
                        break;
                    }
                }
            }
        }
        state.lastRunMs = clock == null ? clockNow : Math.max(clockNow, clock.getAsLong());
        return result;
    }

    public interface AtomicCancel {
        boolean cancelled();

        boolean sleep(int ms);
    }

    Outcome processOne(String rel, Remote remote, Local local, long clock) {
        return processOne(rel, remote, local, clock, null, false, true, null);
    }

    Outcome processOne(String rel, Remote remote, Local local, long clock, String knownSha,
            boolean hasKnownLength, boolean probeRemote) {
        return processOne(rel, remote, local, clock, knownSha, hasKnownLength, probeRemote, null);
    }

    /**
     * Full single-item pass. Pending writes (knownSha non-null, probeRemote=false) still
     * PROPFIND the remote original and prove its content equals the local original (trusted
     * hash sidecar with matching length, or a streamed SHA-256) before any PUT (J3); when
     * that proof fails the pending record is kept and no sidecar is written.
     */
    Outcome processOne(String rel, Remote remote, Local local, long clock, String knownSha,
            boolean hasKnownLength, boolean probeRemote, MetaV2.Gallery gallery) {
        boolean pending = !probeRemote && knownSha != null && MetaV2.isSha256(knownSha);
        if (pending) {
            long remoteSize = remote.originalSize(rel);
            if (remoteSize < 0L) {
                state.failed.put(rel, "remote_missing");
                return new Outcome(rel, "failed", "remote_missing");
            }
            File localFile = local.resolveLocalOriginal(rel);
            if (localFile == null || !localFile.isFile()) {
                return new Outcome(rel, "no_local_original", "no_local_original");
            }
            long knownLen = knownLengthOfPending(rel);
            if (knownLen >= 0L && (localFile.length() != knownLen
                    || localFile.length() != remoteSize)) {
                state.failed.put(rel, "mismatch_length");
                return new Outcome(rel, "failed", "mismatch_length");
            }
            if (localFile.length() != remoteSize) {
                state.failed.put(rel, "mismatch_length");
                return new Outcome(rel, "failed", "mismatch_length");
            }
            String localSha = MetaV2.sha256Of(localFile);
            if (localSha == null) {
                state.failed.put(rel, "io");
                return new Outcome(rel, "failed", "io");
            }
            if (!knownSha.equalsIgnoreCase(localSha)) {
                state.failed.put(rel, "mismatch_sha256");
                return new Outcome(rel, "failed", "mismatch_sha256");
            }
            String remoteSha = remote.streamRemoteSha(rel);
            if (remoteSha == null || !MetaV2.isSha256(remoteSha)) {
                state.failed.put(rel, "io");
                return new Outcome(rel, "failed", "io");
            }
            if (!remoteSha.equalsIgnoreCase(localSha)) {
                state.failed.put(rel, "mismatch_sha256");
                return new Outcome(rel, "failed", "mismatch_sha256");
            }
            return processBound(rel, remote, local, clock, localFile, remoteSize, localSha,
                    localSha, remoteSha, gallery);
        }
        long remoteSize = remote.originalSize(rel);
        if (remoteSize < 0L) {
            return new Outcome(rel, "orphan_sidecar", "not_found");
        }
        File localFile = local.resolveLocalOriginal(rel);
        if (localFile == null || !localFile.isFile()) {
            return new Outcome(rel, "no_local_original", "no_local_original");
        }
        if (localFile.length() != remoteSize) {
            state.failed.put(rel, "mismatch_length");
            return new Outcome(rel, "mismatch_length", "mismatch_length");
        }
        return processBound(rel, remote, local, clock, localFile, remoteSize, null, null, null,
                gallery);
    }

    private long knownLengthOfPending(String rel) {
        for (int i = state.pendingMetaWrites.size() - 1; i >= 0; i--) {
            State.Pending p = state.pendingMetaWrites.get(i);
            if (rel.equals(p.rel)) return p.length;
        }
        return -1L;
    }

    private Outcome processBound(String rel, Remote remote, Local local, long clock, File localFile,
            long remoteSize, String knownSha, String verifiedLocalSha, String verifiedRemoteSha,
            MetaV2.Gallery gallery) {
        String localSha = verifiedLocalSha != null ? verifiedLocalSha : MetaV2.sha256Of(localFile);
        if (localSha == null) {
            state.failed.put(rel, "io");
            return new Outcome(rel, "failed", "io");
        }
        if (knownSha != null && !knownSha.equalsIgnoreCase(localSha)) {
            state.failed.put(rel, "mismatch_sha256");
            return new Outcome(rel, "failed", "mismatch_sha256");
        }
        if (knownSha == null && isDone(rel, localSha)) {
            return new Outcome(rel, "idempotent", null);
        }
        String remoteSha = verifiedRemoteSha;
        boolean readOriginal = verifiedRemoteSha != null;
        if (remoteSha == null) {
            remoteSha = remote.trustedHashSha(rel, remoteSize);
            boolean trusted = remoteSha != null && MetaV2.isSha256(remoteSha);
            if (!trusted) {
                readOriginal = true;
                remoteSha = remote.streamRemoteSha(rel);
            }
            if (remoteSha == null || !MetaV2.isSha256(remoteSha)) {
                state.failed.put(rel, "io");
                return new Outcome(rel, "failed", "io");
            }
            if (!remoteSha.equalsIgnoreCase(localSha)) {
                state.failed.put(rel, "mismatch_sha256");
                return new Outcome(rel, "failed", "mismatch_sha256");
            }
        } else if (!remoteSha.equalsIgnoreCase(localSha)) {
            state.failed.put(rel, "mismatch_sha256");
            return new Outcome(rel, "failed", "mismatch_sha256");
        }
        // F23: explicit four-state read. READ_ERROR / INVALID return before any generation
        // or PUT so an existing sidecar is never overwritten; the pending entry is kept.
        SidecarRead read = remote.readSidecar(rel);
        if (read == null) read = SidecarRead.readError("io");
        SidecarState sidecarState = read.state == null ? SidecarState.READ_ERROR : read.state;
        MetaV2 sidecar = null;
        String sidecarReason = read.reason;
        if (sidecarState == SidecarState.OK) {
            byte[] sidecarBytes = read.bytes;
            if (sidecarBytes == null || sidecarBytes.length == 0) {
                sidecarState = SidecarState.INVALID;
                sidecarReason = "invalid_size";
            } else {
                MetaV2.Envelope env = MetaV2.parse(sidecarBytes);
                if (env.ok()) {
                    sidecar = env.meta;
                } else {
                    sidecarState = SidecarState.INVALID;
                    sidecarReason = env.status == MetaV2.Status.MISSING ? "invalid_size"
                            : (env.reason == null || env.reason.isEmpty() ? "bad_json" : env.reason);
                }
            }
        }
        if (sidecarState == SidecarState.READ_ERROR) {
            String reason = sidecarReason == null || sidecarReason.isEmpty()
                    ? "read_failed" : sidecarReason;
            state.failed.put(rel, reason);
            return new Outcome(rel, "failed", reason);
        }
        if (sidecarState == SidecarState.INVALID) {
            String reason = sidecarReason == null || sidecarReason.isEmpty()
                    ? "bad_field" : sidecarReason;
            state.failed.put(rel, reason);
            return new Outcome(rel, "invalid", reason);
        }
        MetaV2 generated = MetaSidecarBuilder.buildForUpload(localFile, localSha, remoteSize,
                local.lastModified(localFile), gallery, "java", com.tongluosao.gallerysync.BuildConfig.VERSION_NAME, clock);
        if (generated == null) {
            // Local build failure is an invalid-sidecar-class result (C++ Action::Invalid).
            state.failed.put(rel, "bad_field");
            return new Outcome(rel, "invalid", "bad_field");
        }
        // F20: an existing v2 sidecar with the same length+sha256 binding that is complete at
        // the field level is idempotent 0 PUT, regardless of generator backend/version,
        // writtenAtMs, mtime/taken or gallery differences (mirrors C++ sidecar_complete).
        if (sidecar != null && MetaV2.SCHEMA.equals(sidecar.schema)
                && sidecar.bindsTo(remoteSize, localSha)
                && MetaSidecarBuilder.sidecarComplete(sidecar, generated.embedded)
                && !needsMediaUpdate(sidecar.media, generated.media)) {
            markDone(rel, localSha);
            removePending(rel, localSha);
            return new Outcome(rel, "idempotent", null);
        }
        // Field-level completeness compares the local probe with the existing sidecar (F14).
        Planned plan = plan(rel, remoteSize, true, true, localSha, sidecarState, sidecar,
                generated.embedded);
        if ("failed".equals(plan.action) || "invalid".equals(plan.action)) {
            String reason = plan.reason == null ? "bad_field" : plan.reason;
            state.failed.put(rel, reason);
            return new Outcome(rel, plan.action, reason);
        }
        if ("conflict".equals(plan.action)) {
            state.failed.put(rel, plan.reason == null ? "mismatch_sha256" : plan.reason);
            return new Outcome(rel, "conflict", plan.reason == null ? "mismatch_sha256" : plan.reason);
        }
        if (sidecar != null && MetaV2.SCHEMA_V1.equals(sidecar.schema)) {
            generated = MetaRestore.mergeV1Baseline(sidecar, generated);
        } else if (sidecar != null && sidecar.schema.equals(MetaV2.SCHEMA)) {
            // Re-generating an incomplete v2 keeps its absolute time fields (never re-derived
            // from the local file, spec §4.7.7), its gallery snapshot and previousSchema (J7).
            generated.previousSchema = sidecar.previousSchema;
            if (sidecar.hasMtime()) {
                generated.mtimeMs = sidecar.mtimeMs;
                generated.mtimeSource = sidecar.mtimeSource;
            }
            if (sidecar.hasTaken()) {
                generated.takenMs = sidecar.takenMs;
                generated.takenSource = sidecar.takenSource;
                generated.takenLocal = sidecar.takenLocal;
                generated.tzOffsetMinutes = sidecar.tzOffsetMinutes;
            }
            if (generated.gallery == null && sidecar.gallery != null) {
                generated.gallery = sidecar.gallery;
            }
            if (generated.embedded == null && sidecar.embedded != null) {
                generated.embedded = sidecar.embedded;
            } else if (generated.embedded != null) {
                // Keep any richer fields the older sidecar carried (never downgrade, F14).
                MetaSidecarBuilder.mergeEmbedded(generated.embedded, sidecar.embedded);
            }
        }
        String body = generated.format();
        if (body == null) {
            // Encode/size failure is invalid-class (C++ Action::Invalid invalid_too_large).
            state.failed.put(rel, "invalid_too_large");
            return new Outcome(rel, "invalid", "invalid_too_large");
        }
        // A matching hash file may outlive an in-place remote replacement.
        if ((!readOriginal && !localSha.equalsIgnoreCase(remote.streamRemoteSha(rel)))
                || !localSha.equalsIgnoreCase(MetaV2.sha256Of(localFile))) {
            state.failed.put(rel, "mismatch_sha256");
            return new Outcome(rel, "failed", "mismatch_sha256");
        }
        if (!remote.putSidecar(rel, body.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            state.failed.put(rel, "write_failed");
            return new Outcome(rel, "failed", "write_failed");
        }
        markDone(rel, localSha);
        removePending(rel, localSha);
        String action = sidecar != null && MetaV2.SCHEMA_V1.equals(sidecar.schema)
                ? "upgraded" : "written";
        return new Outcome(rel, action, null);
    }

    static boolean needsMediaUpdate(MetaV2.Media previous, MetaV2.Media current) {
        if (current == null) return false;
        if (current.width != null && current.height != null && (previous == null
                || !current.width.equals(previous.width) || !current.height.equals(previous.height))) {
            return true;
        }
        return Boolean.TRUE.equals(current.video) && current.rot != null
                && (previous == null || !current.rot.equals(previous.rot));
    }
}
