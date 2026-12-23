package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-Java restore decision engine (spec 10): binding, time merge, EXIF/mtime order,
 * gallery fill-blank decisions, v1 baseline merge, path normalization.
 */
public class MetaRestorePlanTest {

    private static final long TAKEN = 1704170096000L; // 2024-01-02 12:34:56 +08
    private static final long MTIME = 1704170000000L;

    private static String sha256(byte[] data) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        return MetaV2.hex(d.digest(data));
    }

    private static File tempFile(byte[] body) throws Exception {
        return tempFile(body, ".bin");
    }

    private static File tempFile(byte[] body, String suffix) throws Exception {
        File f = File.createTempFile("meta-restore-", suffix);
        f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(body);
        }
        return f;
    }

    private static MetaV2 meta(long length, String sha) {
        MetaV2 m = new MetaV2();
        m.schema = MetaV2.SCHEMA;
        m.length = length;
        m.sha256 = sha;
        m.kind = "image";
        m.mtimeMs = MTIME;
        m.mtimeSource = "fs";
        m.takenMs = TAKEN;
        m.takenSource = "exif";
        m.generatorBackend = "java";
        m.generatorVersion = "1.0";
        m.writtenAtMs = MTIME;
        return m;
    }

    private static MetaV2Support.ReadResult readOk(String json) {
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        MetaV2.Envelope env = MetaV2.parse(raw);
        return new MetaV2Support.ReadResult(raw, "ok", null, env);
    }

    @Test public void bindingMismatchIsStaleAndFileUntouched() throws Exception {
        byte[] body = new byte[]{1, 2, 3, 4};
        File f = tempFile(body);
        String sha = sha256(body);
        long before = f.lastModified();
        MetaV2 m = meta(body.length, sha);
        m.mtimeMs = 1600000000000L;
        String json = m.format();
        // wrong length
        MetaRestore.FileOutcome stale = MetaRestore.applyBytes(f, f.getName(), body.length + 1, sha,
                json.getBytes(StandardCharsets.UTF_8), null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("stale", stale.status);
        assertFalse(stale.retryable);
        assertEquals(before, f.lastModified());
        // wrong sha
        MetaRestore.FileOutcome stale2 = MetaRestore.applyBytes(f, f.getName(), body.length,
                sha256("other".getBytes(StandardCharsets.UTF_8)), json.getBytes(StandardCharsets.UTF_8),
                null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("stale", stale2.status);
    }

    @Test public void matchesAppliesMtimeAndReportsFields() throws Exception {
        byte[] body = new byte[]{9, 8, 7};
        File f = tempFile(body);
        f.setLastModified(1500000000000L);
        String sha = sha256(body);
        MetaV2 m = meta(body.length, sha);
        m.mtimeMs = MTIME;
        MetaRestore.FileOutcome ok = MetaRestore.applyBytes(f, f.getName(), body.length, sha,
                m.format().getBytes(StandardCharsets.UTF_8), null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("ok", ok.status);
        assertTrue(ok.applied.contains("mtime"));
        assertEquals(MTIME, f.lastModified());
        // restore disabled -> skipped, no mtime change (readonly)
        f.setLastModified(1500000000000L);
        MetaRestore.FileOutcome skipped = MetaRestore.applyBytes(f, f.getName(), body.length, sha,
                m.format().getBytes(StandardCharsets.UTF_8), null, 0L, TimeZone.getTimeZone("UTC"), true, false);
        assertEquals("skipped", skipped.status);
        assertEquals("readonly", skipped.reason);
        assertEquals(1500000000000L, f.lastModified());
    }

    @Test public void missingAndInvalidStatusesKeepLegacy() throws Exception {
        byte[] body = new byte[]{1};
        File f = tempFile(body);
        String sha = sha256(body);
        MetaRestore.FileOutcome missing = MetaRestore.applyWithStatus(f, f.getName(), body.length, sha,
                new MetaV2Support.ReadResult(null, "missing", "not_found", null), null, 0L,
                TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("missing", missing.status);
        assertFalse(missing.retryable);
        MetaRestore.FileOutcome failed = MetaRestore.applyWithStatus(f, f.getName(), body.length, sha,
                new MetaV2Support.ReadResult(null, "failed", "timeout", null), null, 0L,
                TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("failed", failed.status);
        assertTrue(failed.retryable);
        MetaRestore.FileOutcome bad = MetaRestore.applyWithStatus(f, f.getName(), body.length, sha,
                new MetaV2Support.ReadResult("not json".getBytes(StandardCharsets.UTF_8), "invalid",
                        "bad_json", MetaV2.parse("not json".getBytes(StandardCharsets.UTF_8))),
                null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("invalid", bad.status);
        assertFalse(bad.retryable);
        MetaRestore.FileOutcome shaUnknown = MetaRestore.applyBytes(f, f.getName(), body.length, null,
                readOk(meta(body.length, sha).format()).bytes, null, 0L, TimeZone.getTimeZone("UTC"),
                true, true);
        assertEquals("sha_unknown", shaUnknown.status);
    }

    @Test public void v1WeakRestoreUsesMtimeOnlyWhenShaMatchesOrAbsent() throws Exception {
        byte[] body = new byte[]{5, 5};
        File f = tempFile(body);
        f.setLastModified(1400000000000L);
        String sha = sha256(body);
        String v1 = "{\"schema\":\"mgs-meta/1\",\"length\":2,\"mtimeMs\":1500000000000,"
                + "\"mtimeSource\":\"filename\",\"video\":false}";
        MetaRestore.FileOutcome ok = MetaRestore.applyBytes(f, f.getName(), 2L, sha,
                v1.getBytes(StandardCharsets.UTF_8), null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("ok", ok.status);
        assertEquals(1500000000000L, f.lastModified());
        String v1WrongSha = "{\"schema\":\"mgs-meta/1\",\"length\":2,\"sha256\":\""
                + "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff\""
                + ",\"mtimeMs\":1500000000000,\"mtimeSource\":\"filename\",\"video\":false}";
        f.setLastModified(1400000000000L);
        MetaRestore.FileOutcome stale = MetaRestore.applyBytes(f, f.getName(), 2L, sha,
                v1WrongSha.getBytes(StandardCharsets.UTF_8), null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("stale", stale.status);
        assertEquals(1400000000000L, f.lastModified());
    }

    @Test public void exifWriterFailureKeepsFileAndIsRetryable() throws Exception {
        byte[] body = new byte[]{7, 7, 7};
        File f = tempFile(body, ".jpg");
        String sha = sha256(body);
        MetaV2 m = meta(body.length, sha);
        m.embedded = new MetaV2.Embedded();
        m.embedded.exif = new MetaV2.Exif();
        m.embedded.exif.strings.put("make", "Xiaomi");
        MetaRestore.ExifWriter failing = (file, exif) -> "FAILED";
        MetaRestore.FileOutcome failed = MetaRestore.applyBytes(f, f.getName(), body.length, sha,
                m.format().getBytes(StandardCharsets.UTF_8), failing, 0L, TimeZone.getTimeZone("UTC"),
                true, true);
        assertEquals("failed", failed.status);
        assertEquals("exif_write_failed", failed.reason);
        assertTrue(failed.retryable);
        assertEquals(body.length, f.length());
        // non-jpeg never invokes the writer (not_supported_format -> keep file)
        File pngFile = tempFile(body, ".png");
        MetaRestore.FileOutcome png = MetaRestore.applyBytes(pngFile, pngFile.getName(), body.length, sha,
                m.format().getBytes(StandardCharsets.UTF_8), failing, 0L, TimeZone.getTimeZone("UTC"),
                true, true);
        assertEquals("ok", png.status);
        assertEquals(body.length, f.length());
    }

    @Test public void galleryDecisionsFillBlanksOnly() {
        MetaV2.Gallery g = new MetaV2.Gallery();
        g.description = "desc";
        g.isFavorite = true;
        MetaRestore.RowState row = new MetaRestore.RowState();
        row.sha1 = "abc";
        row.description = "";
        row.isFavorite = 0;
        MetaRestore.GalleryApply apply = MetaRestore.decideGallery(row, "abc", g, TAKEN);
        assertTrue(apply.applied.contains("dateTaken"));
        assertTrue(apply.applied.contains("description"));
        assertTrue(apply.applied.contains("isFavorite"));
        // non-empty row fields are never overwritten
        row.description = "existing";
        row.isFavorite = 1;
        row.dateTaken = 1600000000000L;
        row.mixedDateTime = 1600000000000L;
        MetaRestore.GalleryApply skip = MetaRestore.decideGallery(row, "abc", g, TAKEN);
        assertFalse(skip.applied.contains("description"));
        assertFalse(skip.applied.contains("isFavorite"));
        assertFalse(skip.applied.contains("dateTaken"));
        assertTrue(skip.skipped.contains("description"));
        // row sha1 mismatch blocks the update entirely
        MetaRestore.GalleryApply mismatch = MetaRestore.decideGallery(row, "other", g, TAKEN);
        assertTrue(mismatch.shaMismatch);
        // missing row
        MetaRestore.GalleryApply none = MetaRestore.decideGallery(null, "abc", g, TAKEN);
        assertTrue(none.rowNotFound);
    }

    @Test public void relativeRelRejectsHiddenAndUnsafe() {
        assertEquals("DCIM/Camera/a.jpg", MetaRestore.relativeRel("/dav/root", "/dav/root/DCIM/Camera/a.jpg"));
        assertNull(MetaRestore.relativeRel("/dav/root", "/dav/root/.mgs-meta/a.jpg.mgs-meta.json"));
        String traversed = MetaRestore.relativeRel("/dav/root", "/dav/root/../etc/passwd");
        assertTrue(traversed == null || !MetaRestore.isSafeRel(traversed));
        assertFalse(MetaRestore.isSafeRel("a//b"));
        assertTrue(MetaRestore.isHiddenRel(".mgs-meta/x"));
        assertFalse(MetaRestore.isHiddenRel("DCIM/x.jpg"));
        assertEquals(8, MetaRestore.pathHash("DCIM/x.jpg").length());
    }

    @Test public void mergeTimesPrefersSidecarThenEmbeddedThenFilename() throws Exception {
        byte[] body = new byte[]{1, 2};
        File f = tempFile(body);
        MetaV2 m = meta(2L, sha256(body));
        m.takenMs = TAKEN;
        MetaRestore.TimeMerge tm = MetaRestore.mergeTimes(f, "IMG_20200101_000000.jpg", m, 0L,
                TimeZone.getTimeZone("UTC"));
        assertEquals(TAKEN, tm.takenMs);
        assertEquals(MTIME, tm.mtimeMs);
        assertEquals(CaptureTime.Source.SIDECAR, tm.mtimeSource);
        // V2 gallery dates are not file modification times.
        m.mtimeMs = 0L;
        m.mtimeSource = null;
        m.takenSource = "gallery";
        MetaRestore.TimeMerge galleryOnly = MetaRestore.mergeTimes(f, "photo.jpg", m, 0L,
                TimeZone.getTimeZone("UTC"));
        assertEquals(TAKEN, galleryOnly.takenMs);
        assertEquals(CaptureTime.Source.CLOUD_ROW, galleryOnly.takenSource);
        assertEquals(0L, galleryOnly.mtimeMs);
        // no sidecar taken -> filename
        MetaV2 m2 = meta(2L, sha256(body));
        m2.takenMs = 0L;
        m2.takenSource = null;
        m2.mtimeMs = 0L;
        m2.mtimeSource = null;
        MetaRestore.TimeMerge tm2 = MetaRestore.mergeTimes(f, "IMG_20200101_000000.jpg", m2, 0L,
                TimeZone.getTimeZone("UTC"));
        assertTrue(tm2.takenMs > 0L);
        assertEquals(CaptureTime.Source.FILENAME, tm2.takenSource);
        // writtenAtMs is never used for restore
        MetaV2 m3 = meta(2L, sha256(body));
        m3.takenMs = 0L;
        m3.mtimeMs = 0L;
        m3.writtenAtMs = 1700000000000L;
        MetaRestore.TimeMerge tm3 = MetaRestore.mergeTimes(f, "x.jpg", m3, 0L, TimeZone.getTimeZone("UTC"));
        assertEquals(0L, tm3.mtimeMs);
        assertEquals(0L, tm3.takenMs);
    }
}
