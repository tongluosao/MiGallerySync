package com.tongluosao.gallerysync.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shared mgs-meta/2 state, sidecar reader and upload sidecar hook (spec 7.1 / 7.3 / 9).
 *
 * <p>Pure Java on purpose: UploadQueue, DownloadQueue and MetadataRestoreJob all run inside the
 * gallery process and the JVM tests exercise the same code without Android.
 */
public final class MetaV2Support {

    /** Sidecar read result: status = ok | missing | invalid | unknown | failed. */
    public static final class ReadResult {
        public final byte[] bytes;
        public final String status;
        public final String reason;
        public final MetaV2.Envelope envelope;

        ReadResult(byte[] bytes, String status, String reason, MetaV2.Envelope envelope) {
            this.bytes = bytes;
            this.status = status;
            this.reason = reason;
            this.envelope = envelope;
        }
    }

    private final WebDavClient mClient;
    private final String mRoot;
    private final File mStateFile;
    private final File mTmpDir;
    private final String mTarget;
    private final Object mStateLock = new Object();
    private MetaBackfillPlanner.State mState;

    public MetaV2Support(WebDavClient client, String root, File stateFile, File tmpDir,
            String target) {
        mClient = client;
        mRoot = root;
        mStateFile = stateFile;
        mTmpDir = tmpDir;
        mTarget = target;
    }

    /** Default state file under <data>/webdav_sync (spec 7.3). */
    public static File stateFile(File dataDir) {
        if (dataDir == null) return null;
        return new File(new File(dataDir, "webdav_sync"), "metadata_v2_state.json");
    }

    // ------------------------------------------------------------------ state

    public MetaBackfillPlanner.State state() {
        synchronized (mStateLock) {
            if (mState == null) {
                mState = loadState();
            }
            return mState;
        }
    }

    private MetaBackfillPlanner mBinder;

    /** Shared planner instance for mutating state helpers (pending list etc.). */
    private MetaBackfillPlanner planner() {
        synchronized (mStateLock) {
            if (mBinder == null) {
                mBinder = new MetaBackfillPlanner();
            }
            mBinder.state = state();
            return mBinder;
        }
    }

    private MetaBackfillPlanner.State loadState() {
        if (mStateFile != null && mStateFile.isFile()) {
            try (FileInputStream in = new FileInputStream(mStateFile)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 1_000_000) out.write(buf, 0, n);
                MetaBackfillPlanner.State s = MetaBackfillPlanner.parseState(out.toByteArray());
                if (s != null) return s;
            } catch (IOException e) {
                // corrupt -> start empty (spec 7.3)
            }
        }
        MetaBackfillPlanner.State fresh = new MetaBackfillPlanner.State();
        fresh.version = 2;
        fresh.target = mTarget;
        return fresh;
    }

    public void save(MetaBackfillPlanner.State state) {
        if (mStateFile == null || state == null) return;
        try {
            byte[] bytes = MetaBackfillPlanner.serializeState(state)
                    .getBytes(StandardCharsets.UTF_8);
            MetaSidecar.atomicWrite(mStateFile, bytes);
        } catch (RuntimeException e) {
            Logger.d("event=meta_state_write_failed");
        }
    }

    /** Record a sidecar that could not be written after an upload (spec 9). */
    public void recordPending(String rel, String sha256, long length) {
        if (rel == null || rel.isEmpty() || !MetaV2.isSha256(sha256)) return;
        synchronized (mStateLock) {
            MetaBackfillPlanner.State s = state();
            String sha = sha256.toLowerCase(java.util.Locale.ROOT);
            for (int i = 0; i < s.pendingMetaWrites.size(); i++) {
                MetaBackfillPlanner.State.Pending p = s.pendingMetaWrites.get(i);
                if (rel.equals(p.rel) && sha.equals(p.sha256)) {
                    s.pendingMetaWrites.remove(i);
                    break;
                }
            }
            MetaBackfillPlanner.State.Pending p = new MetaBackfillPlanner.State.Pending();
            p.rel = rel;
            p.sha256 = sha;
            p.length = length;
            p.since = System.currentTimeMillis();
            s.pendingMetaWrites.add(p);
            while (s.pendingMetaWrites.size() > 10000) s.pendingMetaWrites.remove(0);
            save(s);
        }
        Logger.i("event=pending_meta_write path_hash=" + MetaRestore.pathHash(rel)
                + " reason=bytes_not_verified");
    }

    public void clearPending(String rel) {
        if (rel == null || rel.isEmpty()) return;
        synchronized (mStateLock) {
            MetaBackfillPlanner.State s = state();
            int before = s.pendingMetaWrites.size();
            MetaV2Support.this.planner().removePending(rel, null);
            if (s.pendingMetaWrites.size() != before) save(s);
        }
    }

    // ------------------------------------------------------------------ read (restore)

    /**
     * Read + parse one sidecar. Never throws:
     * ok (valid v1/v2 envelope), missing (404 / size 0), invalid (bad size/json/field),
     * unknown (unknown schema), failed (network/IO -> retryable).
     */
    public ReadResult read(String remotePath) {
        if (mClient == null || mRoot == null || remotePath == null || remotePath.isEmpty()) {
            return new ReadResult(null, "missing", "not_found", null);
        }
        String sidecarPath = RemoteMeta.metaPathFor(mRoot, remotePath);
        File tmp = null;
        try {
            long size = mClient.propfindSize(sidecarPath);
            File dir = mTmpDir;
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) dir = null;
            if (size == -1L || size == 0L) {
                return new ReadResult(null, "missing", "not_found", null);
            }
            if (size < 0L) {
                return new ReadResult(null, "failed", "io", null);
            }
            if (size > MetaV2.MAX_BYTES) {
                return new ReadResult(null, "invalid", "invalid_size", null);
            }
            tmp = MetaSidecar.uniqueTempFile(dir == null ? new File(System.getProperty("java.io.tmpdir")) : dir);
            mClient.get(sidecarPath, tmp, size);
            byte[] raw = readLimited(tmp, MetaV2.MAX_BYTES);
            if (raw == null) {
                return new ReadResult(null, "invalid", "invalid_size", null);
            }
            MetaV2.Envelope env = MetaV2.parse(raw);
            if (env.ok()) {
                return new ReadResult(raw, "ok", null, env);
            }
            switch (env.status) {
                case MISSING:
                    return new ReadResult(raw, "missing", "not_found", env);
                case UNKNOWN_SCHEMA:
                    return new ReadResult(raw, "unknown", env.reason == null ? "bad_schema" : env.reason, env);
                default:
                    return new ReadResult(raw, "invalid", env.reason == null ? "bad_json" : env.reason, env);
            }
        } catch (WebDavClient.HttpStatusException e) {
            if (e.code == 404 || e.code == 410) {
                return new ReadResult(null, "missing", "not_found", null);
            }
            return new ReadResult(null, "failed", "http_" + e.code, null);
        } catch (Throwable t) {
            String reason = t instanceof java.net.SocketTimeoutException ? "timeout" : "io";
            return new ReadResult(null, "failed", reason, null);
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
            if (tmp != null) {
                File leftover = new File(tmp.getAbsolutePath() + ".download.tmp");
                if (leftover.exists()) leftover.delete();
            }
        }
    }

    private static byte[] readLimited(File file, int max) throws IOException {
        long len = file.length();
        if (len < 0L || len > max) return null;
        byte[] out = new byte[(int) len];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != out.length) return null;
        }
        return out;
    }

    // ------------------------------------------------------------------ upload sidecar

    /**
     * Build and ensure the mgs-meta/2 sidecar after an upload (spec 7.1 / 7.2).
     *
     * @param bytesVerified true only after the remote bytes were read back and matched
     * @return true when the sidecar is present and bound, false when pending/failed/skipped
     */
    public boolean ensureUploadSidecar(Config config, String remotePath, File file, String sha256,
            long length, long uploadedMtime, long galleryDate, boolean bytesVerified) {
        MetaV2.Gallery gallery = GallerySnapshot.build(null, null, null, null, null, null,
                null, null, null, null, null, galleryDate);
        return ensureUploadSidecar(config, remotePath, file, sha256, length, uploadedMtime,
                gallery, bytesVerified);
    }

    /**
     * Full gallery snapshot variant (spec §7.1 / §4.8): all cloud-row fields travel in the
     * sidecar, not only the date. {@code gallery} may be null when the row has none.
     */
    public boolean ensureUploadSidecar(Config config, String remotePath, File file, String sha256,
            long length, long uploadedMtime, MetaV2.Gallery gallery, boolean bytesVerified) {
        if (config == null || !config.isMetaEnabled() || file == null || !file.isFile()
                || remotePath == null || remotePath.isEmpty() || !MetaV2.isSha256(sha256)) {
            return false;
        }
        String rel = MetaSidecar.relOf(mRoot, remotePath);
        if (rel == null || MetaSidecar.isHiddenRel(rel)) return false;
        try {
            MetaV2 meta = MetaSidecarBuilder.buildForUpload(file, sha256.toLowerCase(java.util.Locale.ROOT),
                    length, uploadedMtime, gallery, "java", com.tongluosao.gallerysync.BuildConfig.VERSION_NAME,
                    System.currentTimeMillis(), java.util.TimeZone.getDefault());
            if (meta == null) {
                Logger.w("event=meta_write_failed path_hash=" + MetaRestore.pathHash(rel)
                        + " reason=bad_field");
                notePending(rel, sha256, length, bytesVerified);
                return false;
            }
            MetaSidecar.EnsureResult result = MetaSidecar.ensureForUpload(mClient, mRoot, remotePath,
                    meta, mTmpDir, bytesVerified);
            if (result.ok) {
                clearPending(rel);
                if ("existing".equals(result.reason)) {
                    Logger.i("event=meta_write_skipped path_hash=" + MetaRestore.pathHash(rel)
                            + " reason=existing_v2");
                } else {
                    Logger.i("event=meta_v2_written path_hash=" + MetaRestore.pathHash(rel)
                            + " kind=" + meta.kind + " bytes=" + meta.format().getBytes(
                                    StandardCharsets.UTF_8).length);
                }
                return true;
            }
            if (result.conflict) {
                // Existing valid sidecar bound to different bytes: never overwrite (spec §8.4).
                Logger.w("event=meta_conflict path_hash=" + MetaRestore.pathHash(rel)
                        + " sidecar=" + (result.sidecarSchema == null ? "existing"
                                : result.sidecarSchema)
                        + " reason=" + (result.reason == null ? "mismatch" : result.reason));
                return false;
            }
            Logger.w("event=meta_write_skipped path_hash=" + MetaRestore.pathHash(rel)
                    + " reason=" + (result.reason == null ? "write_failed" : result.reason));
            notePending(rel, sha256, length, bytesVerified);
            return false;
        } catch (Throwable t) {
            Logger.w("event=meta_write_failed path_hash=" + MetaRestore.pathHash(rel)
                    + " reason=io");
            notePending(rel, sha256, length, bytesVerified);
            return false;
        }
    }

    private void notePending(String rel, String sha256, long length, boolean bytesVerified) {
        // Pending is recorded for every retryable outcome (unverified, network, bad_field) so
        // the backfill tick / next self-drive can heal it without re-uploading the original.
        recordPending(rel, sha256, length);
    }

    /**
     * Persist the local digest after EXIF/mtime restore (spec 10.4): independent file
     * <data_dir>/webdav_sync/meta_local_digests.json keyed by targetKey + remotePath.
     */
    public static synchronized void recordLocalDigest(File dataDir, String targetKey, String remotePath,
            String rawSha256, String localSha256, long localLength) {
        if (dataDir == null || remotePath == null || remotePath.isEmpty()
                || !MetaV2.isSha256(localSha256)) {
            return;
        }
        File dir = new File(dataDir, "webdav_sync");
        File file = new File(dir, "meta_local_digests.json");
        Map<String, Object> root = null;
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] raw = readLimited(file, 4 * 1024 * 1024);
                if (raw != null) {
                    Object parsed = JsonStrict.parse(new String(raw, StandardCharsets.UTF_8));
                    if (parsed instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) parsed;
                        root = m;
                    }
                }
            } catch (Throwable ignored) {
                root = null;
            }
        }
        if (root == null) root = new java.util.LinkedHashMap<>();
        String key = (targetKey == null ? "" : targetKey) + "|" + remotePath;
        Map<String, Object> entry = new java.util.LinkedHashMap<>();
        entry.put("rawSha256", rawSha256);
        entry.put("localSha256", localSha256.toLowerCase(java.util.Locale.ROOT));
        entry.put("localLength", localLength);
        root.put(key, entry);
        if (root.size() > 20000) {
            java.util.Iterator<Map.Entry<String, Object>> it = root.entrySet().iterator();
            while (it.hasNext() && root.size() > 20000) {
                it.next();
                it.remove();
            }
        }
        StringBuilder sb = new StringBuilder();
        appendObject(sb, root);
        try {
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) return;
            MetaSidecar.atomicWrite(file, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // best effort; never breaks restore
        }
    }

    /** Local digest recorded after restore, or null. */
    public static String[] readLocalDigest(File dataDir, String targetKey, String remotePath) {
        return readLocalDigest(dataDir, targetKey, remotePath, null);
    }

    /** Never reuse a local derivative from a different remote revision at the same path. */
    public static synchronized String[] readLocalDigest(File dataDir, String targetKey,
            String remotePath, String expectedRawSha) {
        if (dataDir == null || remotePath == null) return null;
        File file = new File(new File(dataDir, "webdav_sync"), "meta_local_digests.json");
        if (!file.isFile()) return null;
        try {
            byte[] raw = readLimited(file, 4 * 1024 * 1024);
            if (raw == null) return null;
            Object parsed = JsonStrict.parse(new String(raw, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map)) return null;
            Object e = ((Map<?, ?>) parsed).get((targetKey == null ? "" : targetKey) + "|" + remotePath);
            if (!(e instanceof Map)) return null;
            Map<?, ?> m = (Map<?, ?>) e;
            if (expectedRawSha != null && (!MetaV2.isSha256(expectedRawSha)
                    || !expectedRawSha.equalsIgnoreCase(String.valueOf(m.get("rawSha256"))))) {
                return null;
            }
            Object localSha = m.get("localSha256");
            Object localLen = m.get("localLength");
            if (!(localSha instanceof String)) return null;
            long len = localLen instanceof Number ? ((Number) localLen).longValue() : 0L;
            return new String[]{(String) localSha, Long.toString(len)};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void appendObject(StringBuilder sb, Map<String, Object> map) {
        appendMap(sb, map);
    }

    private static void appendMap(StringBuilder sb, Map<?, ?> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            appendJsonString(sb, String.valueOf(e.getKey()));
            sb.append(':');
            Object v = e.getValue();
            if (v instanceof Map) {
                appendMap(sb, (Map<?, ?>) v);
            } else if (v instanceof java.util.List) {
                sb.append('[');
                boolean firstItem = true;
                for (Object item : (java.util.List<?>) v) {
                    if (!firstItem) sb.append(',');
                    firstItem = false;
                    if (item instanceof Map) appendMap(sb, (Map<?, ?>) item);
                    else if (item instanceof Number) sb.append(((Number) item).longValue());
                    else if (item == null) sb.append("null");
                    else appendJsonString(sb, String.valueOf(item));
                }
                sb.append(']');
            } else if (v instanceof Number) {
                sb.append(((Number) v).longValue());
            } else if (v == null) {
                sb.append("null");
            } else {
                appendJsonString(sb, String.valueOf(v));
            }
        }
        sb.append('}');
    }

    // ------------------------------------------------------------------ JSON writer

    /** Append a JSON string literal (same escaping as JsonStrict/MetaJson). */
    public static void appendJsonString(StringBuilder out, String value) {
        MetaJson.appendString(out, value);
    }

    /** Serialize a MetaBackfillPlanner.RunResult for /status style output (additive). */
    public static String describeRun(MetaBackfillPlanner.RunResult run) {
        if (run == null) return "{}";
        StringBuilder out = new StringBuilder();
        out.append("{\"puts\":").append(run.puts)
                .append(",\"processed\":").append(run.processed)
                .append(",\"cancelled\":").append(run.cancelled).append('}');
        return out.toString();
    }

    /** Parse an existing v2 sidecar and return it when it binds to (length, sha256). */
    public static MetaV2 boundMeta(byte[] raw, long length, String sha256) {
        MetaV2.Envelope env = MetaV2.parse(raw);
        if (!env.ok() || env.meta == null) return null;
        if (!MetaV2.SCHEMA.equals(env.meta.schema)) return null;
        return env.meta.bindsTo(length, sha256) ? env.meta : null;
    }

    /** Interruptible sleep helper shared by retry loops. */
    static boolean sleep(long ms) {
        try {
            TimeUnit.MILLISECONDS.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @SuppressWarnings("unused")
    private static String mapGet(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? null : String.valueOf(v);
    }

    @SuppressWarnings("unused")
    private static String join(List<String> items) {
        return String.join(",", items);
    }

    @SuppressWarnings("unused")
    private static byte[] drain(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}