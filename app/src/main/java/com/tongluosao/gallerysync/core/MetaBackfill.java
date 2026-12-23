package com.tongluosao.gallerysync.core;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Backfill runtime for old remote originals (spec 7.3 / 8):
 * enumerates remote originals, SHA-gates against a local original, merges v1 sidecars and
 * writes mgs-meta/2. Runs on its own thread/connection and never touches the original bytes.
 */
public final class MetaBackfill {

    /** Progress/log callback (no credentials, no absolute paths). */
    public interface Listener {
        void onEvent(String event, String rel, String reason);

        /**
         * Richer event hook aligned with the C++ event tokens (F18/F22/F24): meta_v2_written
         * carries action=written|upgraded (a v1 upgrade uses action=upgraded),
         * meta_write_skipped carries reason=existing_complete, invalid existing sidecars emit
         * meta_invalid with reason=bad_json|bad_schema|bad_field|invalid_size|invalid_too_large.
         * Defaults to {@link #onEvent} so simple listeners keep working.
         */
        default void onAction(String event, String rel, String action, String reason) {
            onEvent(event, rel, reason);
        }
    }

    /** Minimal settings bundle so the runtime is pure-Java testable. */
    public static final class Settings {
        public boolean enabled = true;
        public boolean backfillEnabled = true;
        public long intervalMs = 3_600_000L;
        public int maxFiles = 200;
        public int throttleMs = 200;
        public String target;
    }

    private final WebDavClient mClient;
    private final String mRemoteRoot;
    private final File mStateFile;
    private final File mTmpDir;
    private final MetaBackfillPlanner mPlanner = new MetaBackfillPlanner();
    private final Settings mSettings;
    private final LocalOriginals mLocal;
    private final Listener mListener;
    private volatile boolean mCancelled;
    private volatile long mLastRunAt;
    private Thread mThread;
    private final Object mThreadLock = new Object();

    /** Resolves relative remote path -> local original file. */
    public interface LocalOriginals {
        File resolve(String rel);

        /** Optional album row snapshot for this rel (cloud row evidence, F13). */
        default MetaV2.Gallery gallery(String rel) {
            return null;
        }
    }

    public MetaBackfill(WebDavClient client, String remoteRoot, File stateFile, File tmpDir,
            Settings settings, LocalOriginals local, Listener listener) {
        mClient = client;
        mRemoteRoot = remoteRoot;
        mStateFile = stateFile;
        mTmpDir = tmpDir;
        mSettings = settings == null ? new Settings() : settings;
        mLocal = local;
        mListener = listener;
    }

    public MetaBackfillPlanner.State state() {
        return mPlanner.state;
    }

    public MetaBackfillPlanner planner() {
        return mPlanner;
    }

    /** Load persisted state (tolerates corrupt/missing files). */
    public void load() {
        if (mStateFile == null || !mStateFile.isFile()) return;
        try {
            byte[] raw = readAll(mStateFile);
            MetaBackfillPlanner.State loaded = MetaBackfillPlanner.parseState(raw);
            if (loaded != null) {
                mPlanner.state = loaded;
            }
        } catch (IOException e) {
            Logger.d("event=meta_backfill_state_read_failed");
        }
        if (mSettings.target != null && mPlanner.state.target != null
                && !mSettings.target.equals(mPlanner.state.target)
                && !mSettings.target.equalsIgnoreCase(mPlanner.state.target)) {
            mPlanner.state = new MetaBackfillPlanner.State();
            mPlanner.state.target = mSettings.target;
        }
        if (mSettings.target != null) mPlanner.state.target = mSettings.target;
    }

    public void save() {
        if (mStateFile == null) return;
        byte[] bytes = MetaBackfillPlanner.serializeState(mPlanner.state)
                .getBytes(StandardCharsets.UTF_8);
        if (!MetaSidecar.atomicWrite(mStateFile, bytes)) {
            Logger.w("event=meta_backfill_state_write_failed");
        }
    }

    public void requestCancel() {
        mCancelled = true;
    }

    public boolean isRunning() {
        synchronized (mThreadLock) {
            return mThread != null && mThread.isAlive();
        }
    }

    /** Start one background run if enabled and not already running. */
    public boolean triggerAsync() {
        if (!mSettings.enabled || !mSettings.backfillEnabled) {
            Logger.d("event=meta_backfill_skipped reason=disabled");
            return false;
        }
        long now = System.currentTimeMillis();
        if (mLastRunAt > 0 && now - mLastRunAt < mSettings.intervalMs) {
            Logger.d("event=meta_backfill_skipped reason=interval");
            return false;
        }
        synchronized (mThreadLock) {
            if (mThread != null && mThread.isAlive()) {
                return false;
            }
            mCancelled = false;
            mLastRunAt = now;
            Thread t = new Thread(this::runOnce, "MiGallerySync-meta-backfill");
            t.setDaemon(true);
            mThread = t;
            t.start();
            return true;
        }
    }

    /** Run one pass synchronously (used by tests and the background thread). */
    public MetaBackfillPlanner.RunResult runPass(java.util.Set<String> onlyRels) {
        load();
        MetaBackfillPlanner.GallerySource gallerySource = rel -> {
            try {
                return mLocal == null ? null : mLocal.gallery(rel);
            } catch (Throwable t) {
                return null;
            }
        };
        MetaBackfillPlanner.RunResult result = mPlanner.run(remote(), local(), onlyRels,
                new MetaBackfillPlanner.AtomicCancel() {
                    @Override public boolean cancelled() { return mCancelled; }
                    @Override public boolean sleep(int ms) {
                        try {
                            Thread.sleep(ms);
                            return !mCancelled;
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                }, mSettings.throttleMs, mSettings.maxFiles, System.currentTimeMillis(),
                System::currentTimeMillis, gallerySource);
        if (mListener != null) {
            for (MetaBackfillPlanner.Outcome o : result.outcomes) {
                emitOutcome(mListener, o);
            }
        }
        save();
        return result;
    }

    private void runOnce() {
        try {
            writePending();
            runPass(null);
            Logger.i("event=meta_backfill_done processed=" + mPlanner.state.done.size());
        } catch (Throwable t) {
            Logger.w("event=meta_backfill_failed reason=" + t.getClass().getSimpleName());
        }
    }

    /** Retry pendingMetaWrites items (spec 7.1 / 8). */
    public int writePending() {
        int ok = 0;
        List<MetaBackfillPlanner.State.Pending> pending = new ArrayList<>(mPlanner.state.pendingMetaWrites);
        for (MetaBackfillPlanner.State.Pending p : pending) {
            if (mCancelled) break;
            if (p == null || p.rel == null || p.sha256 == null || !MetaV2.isSha256(p.sha256)) continue;
            MetaV2.Gallery gallery = null;
            try {
                gallery = mLocal == null ? null : mLocal.gallery(p.rel);
            } catch (Throwable t) {
                gallery = null;
            }
            MetaBackfillPlanner.Outcome o = mPlanner.processOne(p.rel, remote(), local(),
                    System.currentTimeMillis(), p.sha256, true, false, gallery);
            if ("written".equals(o.action) || "upgraded".equals(o.action)) ok++;
            if (mListener != null) emitOutcome(mListener, o);
        }
        return ok;
    }

    /**
     * Event tokens aligned with the C++ backfill (meta_backfill.cpp:1008-1084, F22/F24): writes
     * and v1 upgrades are both meta_v2_written with action=written|upgraded (C++ detail uses
     * "upgraded" for v1); an unchanged complete sidecar is
     * meta_write_skipped reason=existing_complete; conflicts use meta_conflict
     * reason=meta_conflict (stale uses meta_stale reason=meta_stale); skip classes (no local
     * original / length or sha mismatch / orphan sidecar / remote missing) use
     * meta_backfill_skip with the matching reason; existing sidecars that are broken, oversized,
     * have bad fields or an unknown schema use meta_invalid with the parse reason (bad_json,
     * bad_schema, bad_field, invalid_size, invalid_too_large); read/network/write errors use
     * meta_write_failed. Backfill never emits meta_unknown_schema (download/restore context may).
     */
    static void emitOutcome(Listener listener, MetaBackfillPlanner.Outcome o) {
        String action = o.action == null ? "" : o.action;
        if ("written".equals(action)) {
            listener.onAction("meta_v2_written", o.rel, "written", null);
        } else if ("upgraded".equals(action)) {
            listener.onAction("meta_v2_written", o.rel, "upgraded", null);
        } else if ("idempotent".equals(action)) {
            listener.onAction("meta_write_skipped", o.rel, null, "existing_complete");
        } else if ("conflict".equals(action)) {
            listener.onAction("meta_conflict", o.rel, null, "meta_conflict");
        } else if ("stale".equals(action)) {
            listener.onAction("meta_stale", o.rel, null, "meta_stale");
        } else if ("invalid".equals(action)) {
            String reason = o.reason == null || o.reason.isEmpty() ? "bad_field" : o.reason;
            listener.onAction("meta_invalid", o.rel, null, reason);
        } else if ("no_local_original".equals(action) || "mismatch_length".equals(action)
                || "mismatch_sha256".equals(action) || "orphan_sidecar".equals(action)) {
            listener.onAction("meta_backfill_skip", o.rel, null, action);
        } else if ("failed".equals(action)) {
            String reason = o.reason == null ? "" : o.reason;
            if ("no_local_original".equals(reason) || "mismatch_length".equals(reason)
                    || "mismatch_sha256".equals(reason) || "orphan_sidecar".equals(reason)
                    || "remote_missing".equals(reason)) {
                listener.onAction("meta_backfill_skip", o.rel, null, reason);
            } else {
                listener.onAction("meta_write_failed", o.rel, null, o.reason);
            }
        }
    }

    private MetaBackfillPlanner.Remote remote() {
        return new MetaBackfillPlanner.Remote() {
            @Override public long originalSize(String rel) {
                try {
                    String path = RemoteMeta.joinRemote(mRemoteRoot, rel);
                    long size = mClient.propfindSize(path);
                    if (size == -1L || size == 0L) return -1L;
                    if (size < 0L) return -2L;
                    return size;
                } catch (Throwable t) {
                    return -2L;
                }
            }

            @Override public long sidecarSize(String rel) {
                try {
                    long size = mClient.propfindSize(RemoteMeta.metaPathFor(mRemoteRoot,
                            RemoteMeta.joinRemote(mRemoteRoot, rel)));
                    return size < 0L ? -1L : size;
                } catch (Throwable t) {
                    return -2L;
                }
            }

            @Override public MetaBackfillPlanner.SidecarRead readSidecar(String rel) {
                String original = RemoteMeta.joinRemote(mRemoteRoot, rel);
                MetaSidecar.ReadResult r = MetaSidecar.readRaw(mClient, mRemoteRoot, original, mTmpDir);
                if ("missing".equals(r.status)) {
                    if (mListener != null) mListener.onEvent("meta_missing", rel, "not_found");
                    return MetaBackfillPlanner.SidecarRead.missing();
                }
                if ("ok".equals(r.status)) {
                    return MetaBackfillPlanner.SidecarRead.ok(r.bytes);
                }
                if ("invalid_size".equals(r.status)) {
                    // Oversized existing sidecar: invalid, never overwritten (F23/F24).
                    return MetaBackfillPlanner.SidecarRead.invalid(
                            r.reason == null || r.reason.isEmpty() ? "invalid_size" : r.reason);
                }
                if (mListener != null) mListener.onEvent("meta_read_failed", rel, r.reason);
                return MetaBackfillPlanner.SidecarRead.readError(r.reason);
            }

            @Override public String trustedHashSha(String rel, long remoteSize) {
                try {
                    RemoteHashes hashes = new RemoteHashes(mRemoteRoot,
                            RemoteHashes.forClient(mClient, mTmpDir));
                    RemoteHashes.Entry entry = hashes.readOrNull(RemoteMeta.joinRemote(mRemoteRoot, rel));
                    if (entry == null) return null;
                    if (entry.length != remoteSize) return null;
                    if (!MetaV2.isSha256(entry.sha256)) return null;
                    return entry.sha256;
                } catch (Throwable t) {
                    return null;
                }
            }

            @Override public String streamRemoteSha(String rel) {
                File tmp = null;
                try {
                    if (mTmpDir != null && !mTmpDir.isDirectory()) mTmpDir.mkdirs();
                    File dir = mTmpDir != null ? mTmpDir : new File(System.getProperty("java.io.tmpdir"));
                    tmp = MetaSidecar.uniqueTempFile(dir);
                    mClient.get(RemoteMeta.joinRemote(mRemoteRoot, rel), tmp);
                    return sha256File(tmp);
                } catch (Throwable t) {
                    return null;
                } finally {
                    if (tmp != null) tmp.delete();
                }
            }

            @Override public boolean putSidecar(String rel, byte[] body) {
                try {
                    if (body == null || body.length > MetaV2.MAX_BYTES) return false;
                    String path = RemoteMeta.metaPathFor(mRemoteRoot, RemoteMeta.joinRemote(mRemoteRoot, rel));
                    String parent = path.substring(0, path.lastIndexOf('/'));
                    if (!parent.isEmpty()) mClient.ensureCollection(parent);
                    mClient.putBytes(path, body);
                    MetaSidecar.ReadResult stored = MetaSidecar.readRaw(mClient, mRemoteRoot,
                            RemoteMeta.joinRemote(mRemoteRoot, rel), mTmpDir);
                    return java.util.Arrays.equals(body, stored.bytes);
                } catch (Throwable t) {
                    return false;
                }
            }

            @Override public List<String> listRemoteOriginals(String cursor, int limit) {
                List<String> out = new ArrayList<>();
                try {
                    walk(mRemoteRoot, "", cursor, limit, out);
                } catch (Throwable t) {
                    Logger.d("event=meta_backfill_scan_failed");
                }
                return out;
            }
        };
    }

    private void walk(String remoteDir, String relDir, String cursor, int limit, List<String> out)
            throws IOException {
        if (out.size() >= limit) return;
        String remoteRel = RemoteMeta.relativeFromRoot(mRemoteRoot, remoteDir);
        String prefix = remoteRel == null ? "" : remoteRel;
        List<WebDavClient.RemoteEntry> entries = mClient.list(remoteDir);
        List<WebDavClient.RemoteEntry> sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> a.name.compareTo(b.name));
        for (WebDavClient.RemoteEntry e : sorted) {
            if (out.size() >= limit) return;
            if (e.name == null || e.name.startsWith(".")) continue;
            String rel = relDir.isEmpty() ? e.name : relDir + "/" + e.name;
            if (e.dir) {
                walk(RemoteMeta.joinRemote(remoteDir, e.name), rel, cursor, limit, out);
                continue;
            }
            if (cursor != null && !cursor.isEmpty() && rel.compareTo(cursor) <= 0) continue;
            if (MetaV2.kindOfFileName(e.name) == null) continue;
            if (isHiddenRel(rel)) continue;
            out.add(rel);
        }
    }

    private MetaBackfillPlanner.Local local() {
        return new MetaBackfillPlanner.Local() {
            @Override public File resolveLocalOriginal(String rel) {
                return mLocal == null ? null : mLocal.resolve(rel);
            }

            @Override public long lastModified(File file) {
                return file == null ? 0L : file.lastModified();
            }
        };
    }

    private static boolean isHiddenRel(String rel) {
        for (String part : rel.split("/")) {
            if (!part.isEmpty() && part.startsWith(".")) return true;
        }
        return false;
    }

    private static String sha256File(File file) {
        if (file == null || !file.isFile()) return null;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
            return MetaV2.hex(digest.digest());
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(File file) throws IOException {
        long len = file.length();
        if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("state too large");
        byte[] out = new byte[(int) len];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        return out;
    }
}
