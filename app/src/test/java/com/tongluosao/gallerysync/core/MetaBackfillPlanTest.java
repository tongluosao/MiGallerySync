package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Backfill state machine (spec 8): SHA gate, v1 merge, conflict no-overwrite, no re-upload,
 * idempotent 0 PUT, resume cursor, cancel, throttle.
 */
public class MetaBackfillPlanTest {
    @Test
    public void oldBackfillCacheMustNotMaskMissingDimensions() {
        String raw = "{\"version\":2,\"target\":\"t\",\"cursor\":\"x\",\"done\":[\"x|sha\"]}";
        MetaBackfillPlanner.State state = MetaBackfillPlanner.parseState(raw.getBytes(StandardCharsets.UTF_8));
        assertTrue(state.done.isEmpty());
        assertEquals("", state.cursor);
        assertEquals("t", state.target);
    }


    private static final class FakeRemote implements MetaBackfillPlanner.Remote {
        final Map<String, Long> sizes = new HashMap<>();
        final Map<String, byte[]> sidecars = new HashMap<>();
        final Map<String, String> hashes = new HashMap<>();
        final Map<String, MetaBackfillPlanner.SidecarRead> readOverrides = new HashMap<>();
        final List<String> putRels = new ArrayList<>();
        final List<String> originals = new ArrayList<>();
        String streamSha;

        @Override public long originalSize(String rel) {
            Long s = sizes.get(rel);
            long v = s == null ? -1L : s;
            return v;
        }

        @Override public long sidecarSize(String rel) {
            byte[] b = sidecars.get(rel);
            return b == null ? -1L : b.length;
        }

        @Override public MetaBackfillPlanner.SidecarRead readSidecar(String rel) {
            MetaBackfillPlanner.SidecarRead override = readOverrides.get(rel);
            if (override != null) return override;
            byte[] b = sidecars.get(rel);
            return b == null ? MetaBackfillPlanner.SidecarRead.missing()
                    : MetaBackfillPlanner.SidecarRead.ok(b);
        }

        @Override public String trustedHashSha(String rel, long remoteSize) {
            return hashes.get(rel);
        }

        @Override public String streamRemoteSha(String rel) {
            return streamSha != null ? streamSha : hashes.get(rel);
        }

        @Override public boolean putSidecar(String rel, byte[] body) {
            sidecars.put(rel, body);
            putRels.add(rel);
            return true;
        }

        @Override public List<String> listRemoteOriginals(String cursor, int limit) {
            List<String> out = new ArrayList<>();
            for (String rel : originals) {
                if (cursor != null && !cursor.isEmpty() && rel.compareTo(cursor) <= 0) continue;
                out.add(rel);
                if (out.size() >= limit) break;
            }
            return out;
        }
    }

    private static final class FakeLocal implements MetaBackfillPlanner.Local {
        final Map<String, File> files = new HashMap<>();

        @Override public File resolveLocalOriginal(String rel) {
            return files.get(rel);
        }

        @Override public long lastModified(File file) {
            return file.lastModified();
        }
    }

    private static File tempFile(byte[] body, String suffix) throws Exception {
        File f = File.createTempFile("meta-backfill-", suffix);
        f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(body);
        }
        return f;
    }

    private static MetaBackfillPlanner.AtomicCancel never(final int[] sleepMs) {
        return new MetaBackfillPlanner.AtomicCancel() {
            @Override public boolean cancelled() { return false; }
            @Override public boolean sleep(int ms) {
                if (sleepMs != null) sleepMs[0] += ms;
                return true;
            }
        };
    }

    private static String describe(MetaBackfillPlanner.RunResult r) {
        StringBuilder sb = new StringBuilder();
        for (MetaBackfillPlanner.Outcome o : r.outcomes) {
            sb.append(o.rel).append("=").append(o.action).append("/").append(o.reason).append(";");
        }
        return sb.toString();
    }

    private static final String SHA_MISMATCH = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";

    private static String v1Json(long length, String sha, long mtime, long taken) {
        return "{\"schema\":\"mgs-meta/1\",\"length\":" + length + ",\"sha256\":\"" + sha
                + "\",\"mtimeMs\":" + mtime + ",\"mtimeSource\":\"filename\","
                + "\"takenMs\":" + taken + ",\"takenSource\":\"filename\",\"tzOffsetMinutes\":480,"
                + "\"video\":false}";
    }

    @Test public void runWritesAndIsIdempotentAcrossRuns() throws Exception {
        byte[] body = "hello-original-image".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        String rel = "DCIM/Camera/IMG_1.jpg";
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);

        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult run = planner.run(remote, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(describe(run), 1, run.puts);
        assertEquals(1, remote.putRels.size());
        MetaV2.Envelope envW = MetaV2.parse(remote.sidecars.get(rel));
        assertTrue("parse status=" + envW.status + " reason=" + envW.reason + " json="
                + new String(remote.sidecars.get(rel), StandardCharsets.UTF_8), envW.ok());
        MetaV2 written = envW.meta;
        assertTrue(written.bindsTo(body.length, sha));
        assertEquals("image", written.kind);
        assertFalse(written.isVideo());

        // second pass: done state + sidecar binds -> idempotent, 0 PUT
        MetaBackfillPlanner.RunResult run2 = planner.run(remote, localMap, null, never(null), 0, 200,
                2000L, () -> 2000L);
        assertEquals(describe(run2), 0, run2.puts);
        assertEquals(1, remote.putRels.size());

        // fresh planner (process restart) also 0 PUT: persisted state + idempotent probe
        MetaBackfillPlanner.State state = MetaBackfillPlanner.parseState(
                MetaBackfillPlanner.serializeState(planner.state).getBytes(StandardCharsets.UTF_8));
        assertNotNull(state);
        assertTrue(state.done.contains(rel + "|" + sha));
        MetaBackfillPlanner planner2 = new MetaBackfillPlanner();
        planner2.state = state;
        MetaBackfillPlanner.RunResult run3 = planner2.run(remote, localMap, null, never(null), 0, 200,
                3000L, () -> 3000L);
        assertEquals(describe(run3), 0, run3.puts);
        assertEquals(1, remote.putRels.size());
    }

    @Test public void v1UpgradeMergeAndMissingLocalSkip() throws Exception {
        byte[] body = "upgrade-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "Pictures/up.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);
        remote.sidecars.put(rel, v1Json(body.length, sha, 1699000000000L, 1699000000000L)
                .getBytes(StandardCharsets.UTF_8));

        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult run = planner.run(remote, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(describe(run), 1, run.puts);
        MetaV2 upgraded = MetaV2.parse(remote.sidecars.get(rel)).meta;
        assertEquals(MetaV2.SCHEMA, upgraded.schema);
        assertEquals("mgs-meta/1", upgraded.previousSchema);
        assertEquals(1699000000000L, upgraded.mtimeMs);
        assertEquals(1699000000000L, upgraded.takenMs);
        assertEquals(480, (int) upgraded.tzOffsetMinutes);
        assertEquals("2023-11-03 16:26:40", upgraded.takenLocal);
        assertFalse(upgraded.isVideo());

        // remote original without a local original: skipped, never downloaded or uploaded
        FakeRemote remote2 = new FakeRemote();
        remote2.originals.add("Pictures/absent.jpg");
        remote2.sizes.put("Pictures/absent.jpg", 5L);
        remote2.hashes.put("Pictures/absent.jpg", sha);
        MetaBackfillPlanner planner2 = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult skip = planner2.run(remote2, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(0, skip.puts);
        assertEquals("no_local_original", skip.outcomes.get(0).action);
        assertFalse(remote2.putRels.contains("Pictures/absent.jpg"));
    }

    @Test public void unprovenShaOrConflictNeverWrites() throws Exception {
        byte[] body = "bytes-v1".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/a.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, SHA_MISMATCH);
        localMap.files.put(rel, local);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult mismatch = planner.run(remote, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(describe(mismatch), 0, mismatch.puts);
        assertEquals(0, remote.putRels.size());

        // conflicting sidecar with a different sha: never overwritten
        byte[] conflictSidecar = v1Json(body.length, SHA_MISMATCH, 1699000000000L, 0L)
                .getBytes(StandardCharsets.UTF_8);
        remote.hashes.put(rel, sha);
        remote.sidecars.put(rel, conflictSidecar);
        MetaBackfillPlanner planner2 = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult conflict = planner2.run(remote, localMap, null, never(null), 0, 200,
                2000L, () -> 2000L);
        assertEquals(describe(conflict), 0, conflict.puts);
        assertEquals(conflictSidecar, remote.sidecars.get(rel));

        // no trusted hash: falls back to full read-back sha, and a matching one still writes
        FakeRemote remote3 = new FakeRemote();
        remote3.originals.add(rel);
        remote3.sizes.put(rel, (long) body.length);
        remote3.streamSha = sha;
        MetaBackfillPlanner planner3 = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult readback = planner3.run(remote3, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(describe(readback), 1, readback.puts);
        assertTrue(MetaV2.parse(remote3.sidecars.get(rel)).meta.bindsTo(body.length, sha));
    }

    @Test public void cancelThrottleAndResumeCursor() throws Exception {
        byte[] body = "throttle".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        for (int i = 0; i < 3; i++) {
            String rel = "DCIM/Camera/t" + i + ".jpg";
            remote.originals.add(rel);
            remote.sizes.put(rel, (long) body.length);
            remote.hashes.put(rel, sha);
            localMap.files.put(rel, local);
        }
        final int[] sleeps = {0};
        final int[] count = {0};
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult cancelled = planner.run(remote, localMap, null,
                new MetaBackfillPlanner.AtomicCancel() {
                    @Override public boolean cancelled() { return count[0] >= 1; }
                    @Override public boolean sleep(int ms) {
                        sleeps[0] += ms;
                        count[0]++;
                        return true;
                    }
                }, 123, 200, 1000L, () -> 1000L);
        assertEquals(describe(cancelled), 1, cancelled.puts);
        assertTrue(cancelled.cancelled >= 1);
        assertTrue(sleeps[0] >= 123);
        assertEquals("DCIM/Camera/t0.jpg", planner.state.cursor);

        MetaBackfillPlanner.RunResult resumed = planner.run(remote, localMap, null, never(null), 0, 200,
                2000L, () -> 2000L);
        assertEquals(describe(resumed), 2, resumed.puts);
        assertEquals(3, remote.putRels.size());

        FakeRemote remote2 = new FakeRemote();
        for (int i = 0; i < 3; i++) {
            String rel = "DCIM/Camera/t" + i + ".jpg";
            remote2.originals.add(rel);
            remote2.sizes.put(rel, (long) body.length);
            remote2.hashes.put(rel, sha);
        }
        MetaBackfillPlanner planner3 = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult capped = planner3.run(remote2, localMap, null, never(null), 0, 2,
                1000L, () -> 1000L);
        assertEquals(describe(capped), 2, capped.puts);
        MetaBackfillPlanner.RunResult rest = planner3.run(remote2, localMap, null, never(null), 0, 2,
                2000L, () -> 2000L);
        assertEquals(describe(rest), 1, rest.puts);
        assertEquals(3, remote2.putRels.size());
    }

    @Test public void pendingRequiresRemoteProofBeforePut() throws Exception {
        byte[] body = "pending-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/pending.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        localMap.files.put(rel, local);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        planner.addPending(rel, sha, body.length, 1000L);

        // Remote original missing: no PUT, pending retained.
        MetaBackfillPlanner.Outcome missing = planner.processOne(rel, remote, localMap, 2000L, sha,
                true, false);
        assertEquals("failed", missing.action);
        assertEquals("remote_missing", missing.reason);
        assertEquals(0, remote.putRels.size());
        assertEquals(1, planner.state.pendingMetaWrites.size());

        // Remote length differs from pending/local: no PUT, pending retained.
        remote.sizes.put(rel, (long) body.length + 5);
        remote.hashes.put(rel, sha);
        MetaBackfillPlanner.Outcome length = planner.processOne(rel, remote, localMap, 2000L, sha,
                true, false);
        assertEquals("failed", length.action);
        assertEquals("mismatch_length", length.reason);
        assertEquals(0, remote.putRels.size());
        assertEquals(1, planner.state.pendingMetaWrites.size());

        // Remote SHA differs (trusted hash): no PUT, pending retained.
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, SHA_MISMATCH);
        MetaBackfillPlanner.Outcome shaMismatch = planner.processOne(rel, remote, localMap, 2000L,
                sha, true, false);
        assertEquals("failed", shaMismatch.action);
        assertEquals("mismatch_sha256", shaMismatch.reason);
        assertEquals(0, remote.putRels.size());
        assertEquals(1, planner.state.pendingMetaWrites.size());

        // Streamed proof matches: 1 PUT and pending removed.
        remote.hashes.clear();
        remote.streamSha = sha;
        MetaBackfillPlanner.Outcome ok = planner.processOne(rel, remote, localMap, 2000L, sha,
                true, false);
        assertEquals("written", ok.action);
        assertEquals(1, remote.putRels.size());
        assertEquals(0, planner.state.pendingMetaWrites.size());
    }

    @Test public void validDifferentBindingIsConflictNotOverwrite() throws Exception {
        byte[] body = "conflict-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/c.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);
        // Existing valid v2 sidecar with a different binding (other sha).
        MetaV2 other = MetaSidecarBuilder.buildForUpload(local, SHA_MISMATCH, body.length,
                local.lastModified(), null, "native", "1.3.0", 1000L);
        byte[] existing = other.format().getBytes(StandardCharsets.UTF_8);
        remote.sidecars.put(rel, existing);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.Outcome conflict = planner.processOne(rel, remote, localMap, 2000L);
        assertEquals("conflict", conflict.action);
        assertEquals(0, remote.putRels.size());
        assertArrayEquals(existing, remote.sidecars.get(rel));
        assertEquals("conflict", planner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.OK, other, null).action);
        // v1 with same length but different sha -> conflict mismatch_sha256.
        MetaV2 v1 = MetaV2.parse(v1Json(body.length, SHA_MISMATCH, 1699000000000L, 0L)
                .getBytes(StandardCharsets.UTF_8)).meta;
        MetaBackfillPlanner.Planned p = MetaBackfillPlanner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.OK, v1, null);
        assertEquals("conflict", p.action);
        assertEquals("mismatch_sha256", p.reason);
    }

    @Test public void pngAndNoExifJpegSecondPassZeroPut() throws Exception {
        // Minimal PNG header (signature + IHDR) with no embedded block.
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
                0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 0, 16, 0, 0, 0, 32, 8, 2, 0, 0, 0};
        File pngFile = tempFile(png, ".png");
        String pngSha = MetaV2.sha256Of(pngFile);
        String rel = "Pictures/a.png";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) png.length);
        remote.hashes.put(rel, pngSha);
        localMap.files.put(rel, pngFile);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult first = planner.run(remote, localMap, null, never(null), 0,
                200, 1000L, () -> 1000L);
        assertEquals(describe(first), 1, first.puts);
        MetaBackfillPlanner.RunResult second = planner.run(remote, localMap, null, never(null), 0,
                200, 2000L, () -> 2000L);
        assertEquals(describe(second), 0, second.puts);

        // No-EXIF JPEG second pass: 0 PUT.
        byte[] jpg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
        File jpgFile = tempFile(jpg, ".jpg");
        String jpgSha = MetaV2.sha256Of(jpgFile);
        String jrel = "Pictures/b.jpg";
        FakeRemote r2 = new FakeRemote();
        r2.originals.add(jrel);
        r2.sizes.put(jrel, (long) jpg.length);
        r2.hashes.put(jrel, jpgSha);
        localMap.files.put(jrel, jpgFile);
        MetaBackfillPlanner planner2 = new MetaBackfillPlanner();
        assertEquals(1, planner2.run(r2, localMap, null, never(null), 0, 200, 1000L,
                () -> 1000L).puts);
        assertEquals(0, planner2.run(r2, localMap, null, never(null), 0, 200, 2000L,
                () -> 2000L).puts);
    }

    // ------------------------------------------------------------ round-3 (F13/F14/F17/F18)

    private static MetaV2.Gallery fullGallery() {
        MetaV2.Gallery g = new MetaV2.Gallery();
        g.mediaId = 123L;
        g.serverId = "srv-1";
        g.albumId = 42L;
        g.albumName = "Camera";
        g.description = "hello";
        g.isFavorite = Boolean.TRUE;
        g.dateTakenMs = 1699000000000L;
        g.mixedDateTimeMs = 1699000000001L;
        g.width = 4000;
        g.height = 3000;
        g.localFlag = 7;
        return g;
    }

    @Test public void galleryCarriedOnMissingSidecarV1UpgradeAndPending() throws Exception {
        byte[] body = "gallery-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/g.jpg";
        MetaBackfillPlanner.GallerySource gs = r -> fullGallery();

        // missing sidecar: gallery snapshot is written
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult r1 = planner.run(remote, localMap, null, never(null), 0,
                200, 1000L, () -> 1000L, gs);
        assertEquals(describe(r1), 1, r1.puts);
        MetaV2 written = MetaV2.parse(remote.sidecars.get(rel)).meta;
        assertNotNull("gallery must be written", written.gallery);
        assertEquals(Long.valueOf(42L), written.gallery.albumId);
        assertEquals("Camera", written.gallery.albumName);
        assertEquals("hello", written.gallery.description);
        assertEquals(Boolean.TRUE, written.gallery.isFavorite);
        assertEquals(Long.valueOf(123L), written.gallery.mediaId);
        assertEquals(Integer.valueOf(4000), written.gallery.width);

        // v1 upgrade: gallery snapshot + v1 baseline merge
        FakeRemote remote2 = new FakeRemote();
        remote2.originals.add(rel);
        remote2.sizes.put(rel, (long) body.length);
        remote2.hashes.put(rel, sha);
        remote2.sidecars.put(rel, v1Json(body.length, sha, 1699000000000L, 1699000000000L)
                .getBytes(StandardCharsets.UTF_8));
        MetaBackfillPlanner planner2 = new MetaBackfillPlanner();
        assertEquals(1, planner2.run(remote2, localMap, null, never(null), 0, 200, 1000L,
                () -> 1000L, gs).puts);
        MetaV2 upgraded = MetaV2.parse(remote2.sidecars.get(rel)).meta;
        assertEquals("mgs-meta/1", upgraded.previousSchema);
        assertEquals(1699000000000L, upgraded.mtimeMs);
        assertNotNull("v1 upgrade keeps gallery", upgraded.gallery);
        assertEquals("Camera", upgraded.gallery.albumName);

        // upload pending write: gallery snapshot passed through processOne
        FakeRemote remote3 = new FakeRemote();
        remote3.originals.add(rel);
        remote3.sizes.put(rel, (long) body.length);
        remote3.hashes.put(rel, sha);
        MetaBackfillPlanner planner3 = new MetaBackfillPlanner();
        planner3.addPending(rel, sha, body.length, 1L);
        MetaBackfillPlanner.Outcome pending = planner3.processOne(rel, remote3, localMap, 1000L,
                sha, true, false, fullGallery());
        assertEquals("written", pending.action);
        assertNotNull("pending backfill carries gallery",
                MetaV2.parse(remote3.sidecars.get(rel)).meta.gallery);
        assertTrue(planner3.state.pendingMetaWrites.isEmpty());
    }

    private static byte[] segment(int marker, byte[] payload) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0xFF);
        out.write(marker);
        int len = payload.length + 2;
        out.write((len >> 8) & 0xff);
        out.write(len & 0xff);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    private static byte[] jpegWithXmpIcc() throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD8});
        byte[] xmp = "<?xpacket begin='' id='W5M0MpCehiHzreSzNTczkc9d'?><x:xmpmeta/>"
                .getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream app1 = new java.io.ByteArrayOutputStream();
        app1.write("http://ns.adobe.com/xap/1.0/".getBytes(StandardCharsets.US_ASCII));
        app1.write(0);
        app1.write(xmp);
        out.write(segment(0xE1, app1.toByteArray()));
        // ICC v2 tag table: one desc tag pointing to a NUL-terminated ASCII payload.
        byte[] profile = new byte[164];
        java.nio.ByteBuffer.wrap(profile).putInt(0, profile.length).putInt(36, 0x61637370)
                .putInt(128, 1).putInt(132, 0x64657363).putInt(136, 144).putInt(140, 20)
                .putInt(144, 0x64657363).putInt(152, 5).putInt(156, 0x73524742);
        java.io.ByteArrayOutputStream app2 = new java.io.ByteArrayOutputStream();
        app2.write("ICC_PROFILE".getBytes(StandardCharsets.US_ASCII));
        app2.write(0);
        app2.write(1);
        app2.write(1);
        app2.write(profile);
        out.write(segment(0xE2, app2.toByteArray()));
        out.write(segment(0xC0, new byte[]{8, 0, 16, 0, 32, 1, 1, 0x11, 0}));
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    @Test public void fieldLevelCompletenessRegeneratesXmpIccAndUpdatesGallery() throws Exception {
        byte[] body = jpegWithXmpIcc();
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/x.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);

        // Old v2 that binds correctly but has no embedded block: local XMP/ICC must be added.
        MetaV2 old = MetaSidecarBuilder.buildForUpload(local, sha, body.length, 1700000000000L,
                null, "java", "1.3.0", 1700000000000L);
        assertNotNull(old);
        old.embedded = null;
        old.takenMs = 0L;
        old.takenSource = null;
        old.takenLocal = null;
        old.tzOffsetMinutes = null;
        remote.sidecars.put(rel, old.format().getBytes(StandardCharsets.UTF_8));

        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.RunResult r1 = planner.run(remote, localMap, null, never(null), 0,
                200, 1000L, () -> 1000L);
        assertEquals(describe(r1), 1, r1.puts);
        MetaV2.Envelope env1 = MetaV2.parse(remote.sidecars.get(rel));
        assertTrue(env1.ok());
        assertEquals(Boolean.TRUE, env1.meta.embedded.xmpPresent);
        assertEquals(Boolean.TRUE, env1.meta.embedded.iccPresent);
        assertEquals("sRGB", env1.meta.embedded.iccProfile);

        // Same inputs: 0 PUT (writtenAtMs is volatile and ignored for comparison).
        planner.state.cursor = "";
        MetaBackfillPlanner.RunResult r2 = planner.run(remote, localMap, null, never(null), 0,
                200, 2000L, () -> 2000L);
        assertEquals(describe(r2), 0, r2.puts);

        // A complete v2 sidecar is idempotent even when gallery differs (F20): 0 PUT.
        // (Clear the done cache so the pass actually re-examines the item, as a fresh process would.)
        planner.state.done.removeIf(k -> k.startsWith(rel + "|"));
        planner.state.cursor = "";
        MetaBackfillPlanner.GallerySource gs = r -> fullGallery();
        MetaBackfillPlanner.RunResult r3 = planner.run(remote, localMap, null, never(null), 0,
                200, 3000L, () -> 3000L, gs);
        assertEquals(describe(r3), 0, r3.puts);
        assertTrue("complete sidecar must not be rewritten for gallery differences",
                MetaV2.parse(remote.sidecars.get(rel)).meta.gallery == null);
        planner.state.cursor = "";
        MetaBackfillPlanner.RunResult r4 = planner.run(remote, localMap, null, never(null), 0,
                200, 4000L, () -> 4000L, gs);
        assertEquals(describe(r4), 0, r4.puts);

        // An older sidecar richer than the local probe (extra EXIF tag) is preserved, 0 PUT.
        MetaV2 richer = MetaV2.parse(remote.sidecars.get(rel)).meta;
        if (richer.embedded.exif == null) richer.embedded.exif = new MetaV2.Exif();
        richer.embedded.exif.strings.put("make", "OldMake");
        remote.sidecars.put(rel, richer.format().getBytes(StandardCharsets.UTF_8));
        int putsBefore = remote.putRels.size();
        planner.state.done.removeIf(k -> k.startsWith(rel + "|"));
        planner.state.cursor = "";
        MetaBackfillPlanner.RunResult r5 = planner.run(remote, localMap, null, never(null), 0,
                200, 5000L, () -> 5000L, gs);
        assertEquals(describe(r5), 0, r5.puts);
        assertEquals(putsBefore, remote.putRels.size());
        MetaV2 kept = MetaV2.parse(remote.sidecars.get(rel)).meta;
        assertEquals("OldMake", kept.embedded.exif.strings.get("make"));
        assertEquals(Boolean.TRUE, kept.embedded.xmpPresent);
    }

    @Test public void pendingCompleteSidecarIsClearedWithZeroPut() throws Exception {
        byte[] body = "pending-complete".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/p.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);
        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        assertEquals(1, planner.run(remote, localMap, null, never(null), 0, 200, 1000L,
                () -> 1000L).puts);
        planner.addPending(rel, sha, body.length, 1L);
        MetaBackfillPlanner.Outcome o = planner.processOne(rel, remote, localMap, 2000L, sha,
                true, false);
        assertEquals("idempotent", o.action);
        assertEquals(1, remote.putRels.size());
        assertTrue("pending must be cleared when the complete sidecar already matches",
                planner.state.pendingMetaWrites.isEmpty());
    }

    // ------------------------------------------------------------ round-5 (F23/F24)

    private static String validV2Json(File local, String sha, long length, long now) {
        MetaV2 m = MetaSidecarBuilder.buildForUpload(local, sha, length, 1700000000000L, null,
                "native", "1.3.0", now);
        assertNotNull(m);
        return m.format();
    }

    private static List<String> captureEvents(MetaBackfillPlanner.Outcome o) {
        final List<String> events = new ArrayList<>();
        MetaBackfill.Listener l = new MetaBackfill.Listener() {
            @Override public void onEvent(String event, String rel, String reason) {
                events.add(event + "|" + reason);
            }

            @Override public void onAction(String event, String rel, String action, String reason) {
                events.add(event + "|" + action + "|" + reason);
            }
        };
        MetaBackfill.emitOutcome(l, o);
        return events;
    }

    @Test public void readErrorNeverOverwritesAndKeepsPending() throws Exception {
        byte[] body = "read-error-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/readerr.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);
        byte[] existing = validV2Json(local, sha, body.length, 1000L)
                .getBytes(StandardCharsets.UTF_8);
        remote.sidecars.put(rel, existing);
        remote.readOverrides.put(rel, MetaBackfillPlanner.SidecarRead.readError("timeout"));

        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        planner.addPending(rel, sha, body.length, 1L);
        MetaBackfillPlanner.RunResult run = planner.run(remote, localMap, null, never(null), 0, 200,
                1000L, () -> 1000L);
        assertEquals(describe(run), 0, run.puts);
        assertEquals(0, remote.putRels.size());
        assertArrayEquals("existing sidecar bytes must stay unchanged", existing,
                remote.sidecars.get(rel));
        assertEquals(1, run.outcomes.size());
        assertEquals("failed", run.outcomes.get(0).action);
        assertEquals("timeout", run.outcomes.get(0).reason);
        assertEquals("timeout", planner.state.failed.get(rel));
        assertEquals(1, planner.state.pendingMetaWrites.size());
        assertEquals(Arrays.asList("meta_write_failed|null|timeout"),
                captureEvents(run.outcomes.get(0)));

        // pending retry path (knownSha, no probe) has the same no-overwrite guarantee.
        MetaBackfillPlanner.Outcome pending = planner.processOne(rel, remote, localMap, 2000L, sha,
                true, false);
        assertEquals("failed", pending.action);
        assertEquals("timeout", pending.reason);
        assertEquals(0, remote.putRels.size());
        assertArrayEquals(existing, remote.sidecars.get(rel));
        assertEquals(1, planner.state.pendingMetaWrites.size());

        // A valid v1 existing sidecar under a read error is likewise never touched.
        byte[] v1Existing = v1Json(body.length, sha, 1699000000000L, 0L)
                .getBytes(StandardCharsets.UTF_8);
        remote.sidecars.put(rel, v1Existing);
        MetaBackfillPlanner.Outcome pendingV1 = planner.processOne(rel, remote, localMap, 3000L,
                sha, true, false);
        assertEquals("failed", pendingV1.action);
        assertEquals(0, remote.putRels.size());
        assertArrayEquals(v1Existing, remote.sidecars.get(rel));
        assertEquals(1, planner.state.pendingMetaWrites.size());
    }

    @Test public void invalidExistingSidecarNeverOverwrittenAndEmitsMetaInvalid() throws Exception {
        byte[] body = "invalid-sidecar-bytes".getBytes(StandardCharsets.UTF_8);
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/bad.jpg";
        FakeLocal localMap = new FakeLocal();
        localMap.files.put(rel, local);

        String[][] cases = {
                {"bad_json", "not-json-at-all"},
                {"bad_schema", "{\"schema\":\"mgs-meta/9\",\"length\":" + body.length + "}"},
                {"bad_field", "{\"schema\":\"mgs-meta/2\",\"length\":-1}"},
        };
        for (String[] c : cases) {
            FakeRemote remote = new FakeRemote();
            remote.originals.add(rel);
            remote.sizes.put(rel, (long) body.length);
            remote.hashes.put(rel, sha);
            byte[] existing = c[1].getBytes(StandardCharsets.UTF_8);
            remote.sidecars.put(rel, existing);
            MetaBackfillPlanner planner = new MetaBackfillPlanner();
            planner.addPending(rel, sha, body.length, 1L);
            MetaBackfillPlanner.RunResult run = planner.run(remote, localMap, null, never(null), 0,
                    200, 1000L, () -> 1000L);
            assertEquals(c[0] + ": " + describe(run), 0, run.puts);
            assertEquals(c[0], 0, remote.putRels.size());
            assertArrayEquals(c[0] + " existing sidecar must stay unchanged", existing,
                    remote.sidecars.get(rel));
            assertEquals(c[0], 1, run.outcomes.size());
            assertEquals("invalid", run.outcomes.get(0).action);
            assertEquals(c[0] + " reason", c[0], run.outcomes.get(0).reason);
            assertEquals(c[0] + " failed state", c[0], planner.state.failed.get(rel));
            assertEquals(c[0] + " pending kept", 1, planner.state.pendingMetaWrites.size());
            assertEquals(c[0] + " event", Arrays.asList("meta_invalid|null|" + c[0]),
                    captureEvents(run.outcomes.get(0)));
        }

        // Oversized existing sidecar: 0 PUT, bytes unchanged, invalid_size, pending kept.
        byte[] oversized = new byte[32769];
        Arrays.fill(oversized, (byte) 'a');
        FakeRemote big = new FakeRemote();
        big.originals.add(rel);
        big.sizes.put(rel, (long) body.length);
        big.hashes.put(rel, sha);
        big.sidecars.put(rel, oversized);
        MetaBackfillPlanner plannerBig = new MetaBackfillPlanner();
        plannerBig.addPending(rel, sha, body.length, 1L);
        MetaBackfillPlanner.RunResult runBig = plannerBig.run(big, localMap, null, never(null), 0,
                200, 1000L, () -> 1000L);
        assertEquals(describe(runBig), 0, runBig.puts);
        assertEquals(0, big.putRels.size());
        assertArrayEquals(oversized, big.sidecars.get(rel));
        assertEquals("invalid", runBig.outcomes.get(0).action);
        assertEquals("invalid_size", runBig.outcomes.get(0).reason);
        assertEquals("invalid_size", plannerBig.state.failed.get(rel));
        assertEquals(1, plannerBig.state.pendingMetaWrites.size());
        assertEquals(Arrays.asList("meta_invalid|null|invalid_size"),
                captureEvents(runBig.outcomes.get(0)));

        // readRaw reporting invalid_size directly -> invalid, not a read error.
        FakeRemote reported = new FakeRemote();
        reported.originals.add(rel);
        reported.sizes.put(rel, (long) body.length);
        reported.hashes.put(rel, sha);
        reported.readOverrides.put(rel, MetaBackfillPlanner.SidecarRead.invalid("invalid_size"));
        MetaBackfillPlanner plannerReported = new MetaBackfillPlanner();
        MetaBackfillPlanner.Outcome o = plannerReported.processOne(rel, reported, localMap, 1000L);
        assertEquals("invalid", o.action);
        assertEquals("invalid_size", o.reason);
        assertEquals(0, reported.putRels.size());

        // plan() explicit states: only MISSING may generate; OK without parsed sidecar is invalid.
        assertEquals("written", MetaBackfillPlanner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.MISSING, null, null).action);
        assertEquals("failed", MetaBackfillPlanner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.READ_ERROR, null, null).action);
        assertEquals("invalid", MetaBackfillPlanner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.INVALID, null, null).action);
        assertEquals("invalid", MetaBackfillPlanner.plan(rel, body.length, true, true, sha,
                MetaBackfillPlanner.SidecarState.OK, null, null).action);
    }

    @Test public void eventTokensMatchCpp() {
        List<String> events = new ArrayList<>();
        MetaBackfill.Listener l = new MetaBackfill.Listener() {
            @Override public void onEvent(String event, String rel, String reason) {
                events.add(event + "|" + rel + "|" + reason);
            }

            @Override public void onAction(String event, String rel, String action, String reason) {
                events.add(event + "|" + rel + "|" + action + "|" + reason);
            }
        };
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("a", "written", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("b", "upgraded", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("c", "idempotent", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("d", "conflict",
                "mismatch_sha256"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("e", "stale", "mismatch_length"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("f", "no_local_original",
                "no_local_original"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("g", "failed",
                "mismatch_length"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("h", "failed",
                "mismatch_sha256"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("i", "orphan_sidecar",
                "not_found"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("j", "failed", "write_failed"));
        assertEquals("meta_v2_written|a|written|null", events.get(0));
        assertEquals("meta_v2_written|b|upgraded|null", events.get(1));
        assertEquals("meta_write_skipped|c|null|existing_complete", events.get(2));
        assertEquals("meta_conflict|d|null|meta_conflict", events.get(3));
        assertEquals("meta_stale|e|null|meta_stale", events.get(4));
        assertEquals("meta_backfill_skip|f|null|no_local_original", events.get(5));
        assertEquals("meta_backfill_skip|g|null|mismatch_length", events.get(6));
        assertEquals("meta_backfill_skip|h|null|mismatch_sha256", events.get(7));
        assertEquals("meta_backfill_skip|i|null|orphan_sidecar", events.get(8));
        assertEquals("meta_write_failed|j|null|write_failed", events.get(9));
    }

    /**
     * Cross-end event contract: the exact tokens emitted by Java must exist in the C++ backfill
     * source (meta_backfill.cpp), not merely as Java-side constants. This reads the real C++
     * source from the repository and asserts the token lines (F22).
     */
    @Test public void eventTokensExistInCppSource() throws Exception {
        File cpp = findCppSource("meta_backfill.cpp");
        String src = new String(Files.readAllBytes(cpp.toPath()), StandardCharsets.UTF_8);
        String[] expected = {
                "\"event=meta_v2_written rel_hash=\" + rh + \" source=backfill action=\"",
                "detail = sidecar_v1 ? \"upgraded\" : \"written\"",
                "\"event=meta_write_skipped rel_hash=\" + rh + \" reason=existing_complete\"",
                "\"event=meta_backfill_skip rel_hash=\" + rh + \" reason=\"",
                "\"event=meta_conflict rel_hash=\" + rh + \" reason=meta_conflict\"",
                "\"event=meta_stale rel_hash=\" + rh + \" reason=meta_stale\"",
                "\"event=meta_write_failed rel_hash=\" + rh + \" reason=\"",
                "reason=no_local_original",
                "reason=mismatch_length",
                "reason=mismatch_sha256",
                "case Action::Invalid:",
                "\"event=meta_invalid rel_hash=\" + rh + \" reason=\"",
                "rr.reason.empty() ? \"bad_json\" : rr.reason",
                "detail.empty() ? \"invalid\" : detail",
        };
        for (String token : expected) {
            assertTrue("C++ meta_backfill.cpp must contain token: " + token,
                    src.contains(token));
        }
        // And Java must emit the same event names / actions.
        List<String> events = new ArrayList<>();
        MetaBackfill.Listener l = new MetaBackfill.Listener() {
            @Override public void onEvent(String event, String rel, String reason) {
                events.add(event);
            }

            @Override public void onAction(String event, String rel, String action, String reason) {
                events.add(event + "|" + action + "|" + reason);
            }
        };
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("a", "written", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("b", "upgraded", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("c", "idempotent", null));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("d", "conflict",
                "mismatch_sha256"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("e", "stale", "mismatch_length"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("f", "no_local_original",
                "no_local_original"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("g", "failed",
                "mismatch_length"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("h", "failed",
                "mismatch_sha256"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("i", "orphan_sidecar",
                "not_found"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("j", "failed", "write_failed"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("k", "invalid", "bad_json"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("l", "invalid", "bad_schema"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("m", "invalid", "bad_field"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("n", "invalid",
                "invalid_size"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("o", "invalid",
                "invalid_too_large"));
        MetaBackfill.emitOutcome(l, new MetaBackfillPlanner.Outcome("p", "failed", "timeout"));
        assertEquals("meta_v2_written|written|null", events.get(0));
        assertEquals("meta_v2_written|upgraded|null", events.get(1));
        assertEquals("meta_write_skipped|null|existing_complete", events.get(2));
        assertEquals("meta_conflict|null|meta_conflict", events.get(3));
        assertEquals("meta_stale|null|meta_stale", events.get(4));
        assertEquals("meta_backfill_skip|null|no_local_original", events.get(5));
        assertEquals("meta_backfill_skip|null|mismatch_length", events.get(6));
        assertEquals("meta_backfill_skip|null|mismatch_sha256", events.get(7));
        assertEquals("meta_backfill_skip|null|orphan_sidecar", events.get(8));
        assertEquals("meta_write_failed|null|write_failed", events.get(9));
        assertEquals("meta_invalid|null|bad_json", events.get(10));
        assertEquals("meta_invalid|null|bad_schema", events.get(11));
        assertEquals("meta_invalid|null|bad_field", events.get(12));
        assertEquals("meta_invalid|null|invalid_size", events.get(13));
        assertEquals("meta_invalid|null|invalid_too_large", events.get(14));
        assertEquals("meta_write_failed|null|timeout", events.get(15));
        assertFalse("backfill invalid must never emit meta_unknown_schema",
                events.get(11).startsWith("meta_unknown_schema"));
    }

    private static File findCppSource(String name) {
        String[] candidates = {
                "src/main/cpp/" + name,
                "../src/main/cpp/" + name,
                "app/app/src/main/cpp/" + name,
                "../app/app/src/main/cpp/" + name,
        };
        for (String c : candidates) {
            File f = new File(c);
            if (f.isFile()) return f;
        }
        throw new AssertionError("cannot locate C++ source " + name
                + " from " + new File(".").getAbsolutePath());
    }

    @Test public void cppNativeCompleteSidecarIsIdempotentEvenIfGalleryOrMtimeDiffer() throws Exception {
        byte[] body = jpegWithXmpIcc();
        File local = tempFile(body, ".jpg");
        String sha = MetaV2.sha256Of(local);
        String rel = "DCIM/Camera/cpp-native.jpg";
        FakeRemote remote = new FakeRemote();
        FakeLocal localMap = new FakeLocal();
        remote.originals.add(rel);
        remote.sizes.put(rel, (long) body.length);
        remote.hashes.put(rel, sha);
        localMap.files.put(rel, local);

        // A complete sidecar written by the C++ backend with a different gallery/mtime/generator.
        MetaV2 old = MetaSidecarBuilder.buildForUpload(local, sha, body.length, 1600000000000L,
                fullGallery(), "native", "1.2.9", 1600000000000L);
        assertNotNull(old);
        old.generatorBackend = "native";
        old.generatorVersion = "1.2.9";
        old.writtenAtMs = 1600000000123L;
        old.mtimeMs = 1111111111111L;
        old.mtimeSource = "filename";
        old.takenMs = 1222222222222L;
        old.takenSource = "filename";
        old.gallery.albumName = "NativeAlbum";
        old.gallery.description = "from native";
        byte[] before = old.format().getBytes(StandardCharsets.UTF_8);
        remote.sidecars.put(rel, before);

        MetaBackfillPlanner planner = new MetaBackfillPlanner();
        MetaBackfillPlanner.GallerySource gs = r -> fullGallery();
        MetaBackfillPlanner.RunResult run = planner.run(remote, localMap, null, never(null), 0,
                200, 1000L, () -> 1000L, gs);
        assertEquals(describe(run), 0, run.puts);
        assertEquals(1, run.outcomes.size());
        assertEquals("idempotent", run.outcomes.get(0).action);
        assertArrayEquals("complete native sidecar must not be rewritten",
                before, remote.sidecars.get(rel));
        assertTrue(planner.state.done.contains(rel + "|" + sha));
    }
}
