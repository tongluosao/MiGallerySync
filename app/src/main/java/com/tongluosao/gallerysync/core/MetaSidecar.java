package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.function.LongSupplier;

/**
 * WebDAV access for mgs-meta/2 sidecars (spec 7.1 / 10.1):
 * read raw bytes, ensure an upload sidecar exists with retries, and verify a written sidecar.
 * Uses the existing WebDavClient primitives (PROPFIND/GET/PUT/MKCOL) with their timeout policy.
 */
public final class MetaSidecar {

    /** Spec 7.1: three PUT attempts with 1s / 5s / 15s backoff. */
    static final long[] PUT_RETRY_DELAYS_MS = {1_000L, 5_000L, 15_000L};

    /** Result of an ensure attempt. */
    public static final class EnsureResult {
        public final boolean ok;
        public final String reason;
        public final boolean pending;
        /** True when an existing valid sidecar binds different bytes: never overwrite (spec 8.4). */
        public final boolean conflict;
        /** "v1"/"v2" when conflict was caused by an existing valid sidecar, else null (F18). */
        public final String sidecarSchema;

        EnsureResult(boolean ok, String reason, boolean pending) {
            this(ok, reason, pending, false, null);
        }

        EnsureResult(boolean ok, String reason, boolean pending, boolean conflict) {
            this(ok, reason, pending, conflict, null);
        }

        EnsureResult(boolean ok, String reason, boolean pending, boolean conflict,
                String sidecarSchema) {
            this.ok = ok;
            this.reason = reason;
            this.pending = pending;
            this.conflict = conflict;
            this.sidecarSchema = sidecarSchema;
        }
    }

    /** Raw read result used by DownloadQueue. */
    public static final class ReadResult {
        public final byte[] bytes;
        public final String status; // ok|missing|invalid_size|failed
        public final String reason;

        ReadResult(byte[] bytes, String status, String reason) {
            this.bytes = bytes;
            this.status = status;
            this.reason = reason;
        }
    }

    interface Sleeper {
        boolean sleep(long ms);
    }

    private MetaSidecar() {
    }

    public static boolean isHiddenRel(String rel) {
        if (rel == null || rel.isEmpty()) return false;
        for (String part : rel.replace('\\', '/').split("/")) {
            if (part.startsWith(".") && !part.isEmpty()) return true;
        }
        return false;
    }

    /**
     * Root-relative path (no leading '/'), or null when the path is outside the configured root.
     *
     * <p>{@link RemoteHashes#relativeOf} returns the path unchanged (with its leading '/') when it
     * is outside the root — that keeps hash sidecars from colliding. Sidecar paths must never be
     * computed for outside paths, so a leading '/' here means "not under the root".
     */
    public static String relOf(String remoteRoot, String remotePath) {
        String rel = RemoteMeta.relFromRoot(remoteRoot, remotePath);
        if (rel == null || rel.isEmpty()) return null;
        return rel;
    }

    /** Read the raw sidecar bytes for a remote original; never throws. */
    public static ReadResult readRaw(WebDavClient client, String remoteRoot, String remotePath, File tmpDir) {
        if (client == null || remoteRoot == null || remotePath == null || remotePath.isEmpty()) {
            return new ReadResult(null, "failed", "io");
        }
        String sidecarPath = RemoteMeta.metaPathFor(remoteRoot, remotePath);
        File tmp = null;
        try {
            long size = client.propfindSize(sidecarPath);
            // WebDavClient.propfindSize: -1=明确缺失; 0=存在但大小未知; -2=问不出来.
            // Only -1 means missing. A 0 must still GET (with unknown object size), otherwise an
            // existing sidecar whose PROPFIND omitted content-length would be overwritten (F25).
            if (size == -1L) {
                return new ReadResult(null, "missing", "not_found");
            }
            if (size < 0L) {
                return new ReadResult(null, "failed", "io");
            }
            if (size > MetaV2.MAX_BYTES) {
                return new ReadResult(null, "invalid_size", "invalid_size");
            }
            File dir = tmpDir;
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) dir = null;
            tmp = uniqueTempFile(dir == null ? new File(System.getProperty("java.io.tmpdir")) : dir);
            client.get(sidecarPath, tmp, size == 0L ? -1L : size);
            long fetched = tmp.length();
            if (fetched <= 0L || fetched > MetaV2.MAX_BYTES) {
                return new ReadResult(null, "invalid_size", "invalid_size");
            }
            byte[] ok = readBytes(tmp);
            if (ok == null || ok.length <= 0 || ok.length > MetaV2.MAX_BYTES) {
                return new ReadResult(null, "invalid_size", "invalid_size");
            }
            return new ReadResult(ok, "ok", null);
        } catch (WebDavClient.HttpStatusException e) {
            if (e.code == 404 || e.code == 410) {
                return new ReadResult(null, "missing", "not_found");
            }
            if (e.code == 401 || e.code == 403) {
                return new ReadResult(null, "failed", "http_" + e.code);
            }
            return new ReadResult(null, "failed", "http_" + e.code);
        } catch (SocketTimeoutException e) {
            return new ReadResult(null, "failed", "timeout");
        } catch (Throwable t) {
            String msg = String.valueOf(t.getMessage());
            Logger.d("event=meta_read_failed reason=" + t.getClass().getSimpleName()
                    + (msg.contains("cannot rename") ? " at=rename"
                        : msg.contains("auth") ? " at=auth"
                        : msg.startsWith("GET ") ? " at=status"
                        : msg.contains("truncated") ? " at=truncated" : ""));
            return new ReadResult(null, "failed", "io");
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
            if (tmp != null) {
                File leftover = new File(tmp.getAbsolutePath() + ".download.tmp");
                if (leftover.exists()) leftover.delete();
            }
        }
    }

    /**
     * Ensure the remote sidecar binds to (length, sha256) (spec 7.1).
     *
     * @param allowPendingWhenUnverified when false and bytes are not verified, never PUT (returns pending)
     */
    public static EnsureResult ensureForUpload(WebDavClient client, String remoteRoot, String remotePath,
            MetaV2 meta, File tmpDir, boolean allowPendingWhenUnverified) {
        return ensureForUpload(client, remoteRoot, remotePath, meta, tmpDir,
                allowPendingWhenUnverified, MetaSidecar::sleepInterruptibly, PUT_RETRY_DELAYS_MS,
                System::currentTimeMillis);
    }

    /** Testable variant: backoff applied between PUT attempts, retry loop capped at 3 attempts. */
    static EnsureResult ensureForUpload(WebDavClient client, String remoteRoot, String remotePath,
            MetaV2 meta, File tmpDir, boolean allowPendingWhenUnverified, Sleeper sleeper,
            long[] retryDelays, LongSupplier clock) {
        if (client == null || meta == null || meta.format() == null) {
            return new EnsureResult(false, "bad_field", false);
        }
        String rel = relOf(remoteRoot, remotePath);
        String logId = rel == null ? null : rel;
        if (rel == null || isHiddenRel(rel)) {
            return new EnsureResult(false, "bad_field", false);
        }
        if (!MetaV2.isSha256(meta.sha256)) {
            return new EnsureResult(false, "bad_field", false);
        }
        WriteSpec w = writeSpecFor(meta);
        if (w == null) {
            return new EnsureResult(false, "bad_field", false);
        }
        if (!allowPendingWhenUnverified) {
            // Upload path without a verified byte comparison: 只有已有侧车能证明绑定才跳过，否则挂起待回填
            ReadResult existing = readRaw(client, remoteRoot, remotePath, tmpDir);
            if (existing.bytes != null && existing.bytes.length > 0) {
                MetaV2.Envelope env = MetaV2.parse(existing.bytes);
                if (env.ok() && env.meta.length == meta.length
                        && meta.sha256.equalsIgnoreCase(env.meta.sha256)) {
                    return new EnsureResult(true, "existing", false);
                }
            }
            Logger.i("event=meta_write_skipped reason=bytes_not_verified path_hash=" + MetaRestore.pathHash(rel));
            return new EnsureResult(false, "bytes_not_verified", true);
        }
        // Spec 7.1: read the existing sidecar first. An existing v2 bound to the same
        // (length, sha256) is idempotent (0 PUT) and its absolute time fields are never
        // re-derived from the local file (spec 4.7.7). An existing v1 bound to the same
        // bytes is upgraded with the v1 time baseline preserved (spec 5.3).
        MetaV2 toWrite = meta;
        ReadResult existing = readRaw(client, remoteRoot, remotePath, tmpDir);
        // An existing sidecar that is present but unreadable/empty/oversized must never be
        // overwritten: keep pending so backfill/retry can inspect it (spec 7.1 rule 4, F25).
        if ("invalid_size".equals(existing.status)) {
            return new EnsureResult(false, "invalid", true);
        }
        if ("failed".equals(existing.status)) {
            String why = existing.reason == null || existing.reason.isEmpty() ? "read_failed" : existing.reason;
            return new EnsureResult(false, why, true);
        }
        if (existing.bytes != null && existing.bytes.length > 0) {
            MetaV2.Envelope env = MetaV2.parse(existing.bytes);
            if (!env.ok()) {
                // A broken/unknown existing sidecar is never replaced blindly: fail soft and
                // keep the pending record so the metadata is retried, not lost.
                return new EnsureResult(false,
                        env.status == MetaV2.Status.UNKNOWN_SCHEMA ? "unknown_schema" : "invalid",
                        true);
            }
            boolean sameLength = env.meta.length == meta.length;
            boolean v1NoSha = MetaV2.SCHEMA_V1.equals(env.meta.schema) && env.meta.sha256 == null;
            boolean sameSha = v1NoSha
                    || (env.meta.sha256 != null && meta.sha256.equalsIgnoreCase(env.meta.sha256));
            if (sameLength && sameSha) {
                if (MetaV2.SCHEMA.equals(env.meta.schema)) {
                    return new EnsureResult(true, "existing", false);
                }
                if (MetaV2.SCHEMA_V1.equals(env.meta.schema)) {
                    toWrite = MetaRestore.mergeV1Baseline(env.meta, meta);
                }
            } else if (MetaV2.SCHEMA.equals(env.meta.schema)
                    || MetaV2.SCHEMA_V1.equals(env.meta.schema)) {
                // Existing valid sidecar bound to different bytes: conflict, 0 PUT, no overwrite.
                String why = !sameLength ? "mismatch_length" : "mismatch_sha256";
                String schema = MetaV2.SCHEMA.equals(env.meta.schema) ? "v2" : "v1";
                return new EnsureResult(false, why, false, true, schema);
            }
        }
        String body = toWrite.format();
        if (body == null) return new EnsureResult(false, "bad_field", false);
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        String sidecarPath = RemoteMeta.metaPathFor(remoteRoot, remotePath);
        String lastReason = "write_failed";
        for (int attempt = 0; attempt <= retryDelays.length; attempt++) {
            try {
                String parent = sidecarPath.substring(0, sidecarPath.lastIndexOf('/'));
                if (!parent.isEmpty()) client.ensureCollection(parent);
                client.putBytes(sidecarPath, payload);
                ReadResult verify = readRaw(client, remoteRoot, remotePath, tmpDir);
                if (java.util.Arrays.equals(payload, verify.bytes)) {
                    return new EnsureResult(true, null, false);
                }
                // An unexpected body may belong to another writer. Never overwrite it.
                if (verify.bytes != null || "invalid_size".equals(verify.status)) {
                    lastReason = "verify_content";
                    break;
                }
                lastReason = "io";
            } catch (WebDavClient.HttpStatusException e) {
                lastReason = e.code == 404 ? "not_found" : "http_" + e.code;
                if (e.code == 401 || e.code == 403) break;
            } catch (SocketTimeoutException e) {
                lastReason = "timeout";
            } catch (Throwable t) {
                lastReason = classifyWriteFailure(t);
                if ("auth_failed".equals(lastReason)) break;
            }
            if (attempt < retryDelays.length) {
                long ms = retryDelays[attempt];
                if (sleeper != null && !sleeper.sleep(ms)) return new EnsureResult(false, "cancelled", true);
            }
        }
        return new EnsureResult(false, lastReason, true);
    }

    /** Map a WebDavClient write exception to a status token (no paths or credentials in it). */
    static String classifyWriteFailure(Throwable t) {
        if (t == null) return "write_failed";
        String msg = String.valueOf(t.getMessage());
        if (msg.startsWith("auth failed")) return "auth_failed";
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("code=([0-9]{3})").matcher(msg);
        if (code.find()) {
            int c = Integer.parseInt(code.group(1));
            if (c == 404) return "not_found";
            if (c == 401 || c == 403) return "auth_failed";
            return "http_" + c;
        }
        if (msg.contains("cannot resolve remote directory")) return "no_parent";
        if (msg.contains("has no such file")) return "not_stored";
        if (msg.contains("cannot rename")) return "io";
        return "write_failed";
    }

    private static WriteSpec writeSpecFor(MetaV2 meta) {
        return new WriteSpec();
    }

    private static final class WriteSpec {
    }

    private static boolean sleepInterruptibly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static byte[] readBytes(File file) throws IOException {
        long len = file.length();
        if (len < 0 || len > MetaV2.MAX_BYTES) return null;
        byte[] out = new byte[(int) len];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != len) return null;
        }
        return out;
    }

    /** A temp path that does NOT exist yet (WebDavClient.get renames into dest and refuses to overwrite on Windows). */
    static File uniqueTempFile(File dir) {
        for (int i = 0; i < 32; i++) {
            File f = new File(dir, "mgs-meta-read-" + System.nanoTime() + "-" + i + ".json");
            if (!f.exists()) return f;
        }
        return new File(dir, "mgs-meta-read-" + System.nanoTime() + ".json");
    }

    /** Atomically write bytes to a file (temp + rename); returns false on failure. */
    static boolean atomicWrite(File target, byte[] bytes) {
        if (target == null || bytes == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            return false;
        }
        File tmp = new File(parent, "." + target.getName() + ".tmp-" + Thread.currentThread().getId());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            return false;
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException atomic) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException e) {
                tmp.delete();
                return false;
            }
        }
    }
}