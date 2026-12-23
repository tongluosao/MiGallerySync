package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Round-2 Java findings (J1-J11): restore gating, idempotent retry on restored bytes, gallery
 * full-field snapshot, XMP/ICC/HEIC embedded coverage, persisted retry store and backfill
 * pending gating.
 */
public class MetaV2Round2Test {

    private static File tempFile(String prefix, String suffix, byte[] body) throws Exception {
        File f = File.createTempFile(prefix, suffix);
        f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(body);
        }
        return f;
    }

    private static Config config(boolean restoreEnabled) {
        FakeSharedPreferences p = new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("meta_enabled", true)
                .put("meta_backfill_enabled", true)
                .put("meta_restore_enabled", restoreEnabled);
        return Config.from(p);
    }

    // ------------------------------------------------------------ J5 embedded detection

    private static byte[] segment(int marker, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(marker);
        int len = payload.length + 2;
        out.write((len >> 8) & 0xff);
        out.write(len & 0xff);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    private static byte[] jpegWithXmpIcc() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD8});
        byte[] xmp = "<?xpacket begin='' id='W5M0MpCehiHzreSzNTczkc9d'?><x:xmpmeta/>".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream app1 = new ByteArrayOutputStream();
        app1.write("http://ns.adobe.com/xap/1.0/".getBytes(StandardCharsets.US_ASCII));
        app1.write(0);
        app1.write(xmp);
        out.write(segment(0xE1, app1.toByteArray()));
        // ICC v2 tag table: one desc tag pointing to a NUL-terminated ASCII payload.
        byte[] profile = new byte[164];
        java.nio.ByteBuffer.wrap(profile).putInt(0, profile.length).putInt(36, 0x61637370)
                .putInt(128, 1).putInt(132, 0x64657363).putInt(136, 144).putInt(140, 20)
                .putInt(144, 0x64657363).putInt(152, 5).putInt(156, 0x73524742);
        ByteArrayOutputStream app2 = new ByteArrayOutputStream();
        app2.write("ICC_PROFILE".getBytes(StandardCharsets.US_ASCII));
        app2.write(0);
        app2.write(1);
        app2.write(1);
        app2.write(profile);
        out.write(segment(0xE2, app2.toByteArray()));
        // SOF0: precision 8, height 16, width 32, 1 component
        byte[] sof = new byte[]{8, 0, 16, 0, 32, 1, 1, 0x11, 0};
        out.write(segment(0xC0, sof));
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    @Test public void jpegDimensionsSurviveExifBeforeSof() throws Exception {
        for (boolean le : new boolean[]{true, false}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(new byte[]{(byte) 255, (byte) 216});
            byte[] exif = new byte[]{'E','x','i','f',0,0,'M','M',0,42,0,0,0,8,0,0,0,0,0,0};
            if (le) {
                exif[6] = exif[7] = 'I';
                exif[8] = 42; exif[9] = 0; exif[10] = 8; exif[13] = 0;
            }
            out.write(segment(0xe1, exif));
            out.write(segment(0xc0, new byte[]{8,0,16,0,32,1,1,0x11,0}));
            out.write(new byte[]{(byte) 255,(byte) 217});
            JpegExif.ReadResult read = JpegExif.parse(out.toByteArray());
            assertEquals(le, read.littleEndian);
            assertEquals(32, read.header.width);
            assertEquals(16, read.header.height);
            MetaV2.Media fresh = new MetaV2.Media();
            fresh.width = read.header.width;
            fresh.height = read.header.height;
            assertTrue(MetaBackfillPlanner.needsMediaUpdate(new MetaV2.Media(), fresh));
            assertFalse(MetaBackfillPlanner.needsMediaUpdate(fresh, fresh));
        }
    }

    @Test public void builderDetectsJpegXmpAndIccDigests() throws Exception {
        byte[] body = jpegWithXmpIcc();
        File f = tempFile("xmp-icc-", ".jpg", body);
        String sha = MetaV2.sha256Of(f);
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(f, sha, body.length, f.lastModified(), null,
                "java", "1.3.0", System.currentTimeMillis());
        assertNotNull(meta);
        assertNotNull(meta.embedded);
        assertEquals(Boolean.TRUE, meta.embedded.xmpPresent);
        assertTrue(meta.embedded.xmpSha256 != null && meta.embedded.xmpSha256.length() == 64);
        assertEquals(Boolean.TRUE, meta.embedded.iccPresent);
        assertTrue(meta.embedded.iccSha256 != null && meta.embedded.iccSha256.length() == 64);
        assertEquals("sRGB", meta.embedded.iccProfile);
        assertEquals(Integer.valueOf(32), meta.media.width);
        assertEquals(Integer.valueOf(16), meta.media.height);
        // Round-trip through the strict JSON codec keeps every XMP/ICC field.
        byte[] formatted = meta.format().getBytes(StandardCharsets.UTF_8);
        MetaV2.Envelope env = MetaV2.parse(formatted);
        assertTrue("parse " + env.status + " " + env.reason, env.ok());
        assertEquals(Boolean.TRUE, env.meta.embedded.xmpPresent);
        assertEquals(meta.embedded.xmpSha256, env.meta.embedded.xmpSha256);
        assertEquals(Boolean.TRUE, env.meta.embedded.iccPresent);
        assertEquals(meta.embedded.iccSha256, env.meta.embedded.iccSha256);
        assertEquals("sRGB", env.meta.embedded.iccProfile);
    }

    @Test public void builderKeepsFormatForUnreadableAndHeicHeaders() throws Exception {
        assertTrue(MetaSidecarBuilder.isEmbeddedReadable("jpeg"));
        assertTrue(MetaSidecarBuilder.isEmbeddedReadable("heic"));
        assertFalse(MetaSidecarBuilder.isEmbeddedReadable("avif"));
        byte[] garbage = "not-a-real-heic".getBytes(StandardCharsets.US_ASCII);
        File heic = tempFile("garbage-", ".heic", garbage);
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(heic, MetaV2.sha256Of(heic),
                garbage.length, heic.lastModified(), null, "java", "1.3.0",
                System.currentTimeMillis());
        assertNotNull(meta);
        assertNotNull("media must not be dropped when header parse fails", meta.media);
        assertEquals("heic", meta.media.format);
        assertEquals(Boolean.FALSE, meta.media.video);
        // No EXIF JPEG: media stays, embedded stays null.
        File noExif = tempFile("noexif-", ".jpg",
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9});
        MetaV2 m2 = MetaSidecarBuilder.buildForUpload(noExif, MetaV2.sha256Of(noExif),
                noExif.length(), noExif.lastModified(), null, "java", "1.3.0",
                System.currentTimeMillis());
        assertNotNull(m2.media);
        assertEquals("jpeg", m2.media.format);
        assertNull(m2.embedded);
    }

    // ------------------------------------------------------------ J5 HEIC EXIF

    private static byte[] tiffWithMake(String make) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('I'); out.write('I'); out.write(42); out.write(0);
        out.write(8); out.write(0); out.write(0); out.write(0);
        out.write(1); out.write(0); // 1 entry
        out.write(0x0F); out.write(0x01); // Make
        out.write(2); out.write(0); // ASCII
        int count = make.length() + 1;
        out.write(count); out.write(0); out.write(0); out.write(0);
        int valueOffset = 8 + 2 + 12 + 4;
        out.write(valueOffset); out.write(0); out.write(0); out.write(0);
        out.write(0); out.write(0); out.write(0); out.write(0); // next IFD
        out.write(make.getBytes(StandardCharsets.US_ASCII));
        out.write(0);
        return out.toByteArray();
    }

    private static byte[] box(String type, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int size = payload.length + 8;
        out.write((size >> 24) & 0xff); out.write((size >> 16) & 0xff);
        out.write((size >> 8) & 0xff); out.write(size & 0xff);
        out.write(type.getBytes(StandardCharsets.US_ASCII), 0, 4);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    @Test public void heifExifReaderExtractsWhitelistedMake() throws Exception {
        byte[] exifItem = new byte[6 + 64];
        System.arraycopy("Exif".getBytes(StandardCharsets.US_ASCII), 0, exifItem, 0, 4);
        byte[] tiff = tiffWithMake("HEICMake");
        System.arraycopy(tiff, 0, exifItem, 6, tiff.length);
        byte[] idat = box("idat", exifItem);
        // ftyp (24 bytes) + meta header (8 + 4 version/flags)
        int ftypLen = 24;
        int metaHeader = 8 + 4;
        int iinfLen = 8 + 4 + 2 + 8 + 4 + 2 + 2 + 4 + 1; // infe ver2: id u16, prot u16, type, name NUL
        int ilocLen = 8 + 4 + 2 + 2 + 2 + 2 + 2 + 4 + 4;
        int idatPayloadAt = ftypLen + metaHeader + iinfLen + ilocLen + 8;
        int exifOffset = idatPayloadAt; // iloc construction_method 0: absolute file offset

        ByteArrayOutputStream infe = new ByteArrayOutputStream();
        infe.write(2); infe.write(0); infe.write(0); infe.write(0); // version 2
        infe.write(0); infe.write(1); // item_ID = 1
        infe.write(0); infe.write(0); // protection
        infe.write("Exif".getBytes(StandardCharsets.US_ASCII), 0, 4);
        infe.write(0); // item_name ""
        ByteArrayOutputStream iinf = new ByteArrayOutputStream();
        iinf.write(0); iinf.write(0); iinf.write(0); iinf.write(0); // version 0
        iinf.write(0); iinf.write(1); // entry_count = 1
        iinf.write(box("infe", infe.toByteArray()));
        byte[] iinfBox = box("iinf", iinf.toByteArray());

        ByteArrayOutputStream iloc = new ByteArrayOutputStream();
        iloc.write(0); iloc.write(0); iloc.write(0); iloc.write(0); // version 0
        iloc.write(0x44); // offset_size=4 length_size=4
        iloc.write(0x00); // base_offset_size=0 index_size=0
        iloc.write(0); iloc.write(1); // item_count = 1
        iloc.write(0); iloc.write(1); // item_ID = 1
        iloc.write(0); iloc.write(0); // data_reference_index
        iloc.write(0); iloc.write(1); // extent_count = 1
        iloc.write((exifOffset >> 24) & 0xff); iloc.write((exifOffset >> 16) & 0xff);
        iloc.write((exifOffset >> 8) & 0xff); iloc.write(exifOffset & 0xff);
        iloc.write((exifItem.length >> 24) & 0xff); iloc.write((exifItem.length >> 16) & 0xff);
        iloc.write((exifItem.length >> 8) & 0xff); iloc.write(exifItem.length & 0xff);
        byte[] ilocBox = box("iloc", iloc.toByteArray());

        ByteArrayOutputStream metaPayload = new ByteArrayOutputStream();
        metaPayload.write(0); metaPayload.write(0); metaPayload.write(0); metaPayload.write(0);
        metaPayload.write(iinfBox);
        metaPayload.write(ilocBox);
        metaPayload.write(idat);
        byte[] ftypPayload = new byte[16];
        ftypPayload[0] = 'h'; ftypPayload[1] = 'e'; ftypPayload[2] = 'i'; ftypPayload[3] = 'c';
        ftypPayload[4] = 0; ftypPayload[5] = 0; ftypPayload[6] = 0; ftypPayload[7] = 0;
        ftypPayload[8] = 'm'; ftypPayload[9] = 'i'; ftypPayload[10] = 'f'; ftypPayload[11] = '1';
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.write(box("ftyp", ftypPayload));
        file.write(box("meta", metaPayload.toByteArray()));
        byte[] bytes = file.toByteArray();
        assertEquals(ftypLen + metaHeader + iinfLen + ilocLen + 8, exifOffset);
        MetaV2.Exif exif = HeifExif.read(bytes);
        assertNotNull("HEIC EXIF should parse", exif);
        assertEquals("HEICMake", exif.strings.get("make"));
        File f = tempFile("with-exif-", ".heic", bytes);
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(f, MetaV2.sha256Of(f), bytes.length,
                f.lastModified(), null, "java", "1.3.0", System.currentTimeMillis());
        assertNotNull(meta.embedded);
        assertNotNull(meta.embedded.exif);
        assertEquals("HEICMake", meta.embedded.exif.strings.get("make"));
        assertEquals("heic", meta.media.format);
    }

    // ------------------------------------------------------------ J1 restore gating

    private static byte[] jpegSimple() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD8});
        out.write(segment(0xC0, new byte[]{8, 0, 16, 0, 32, 1, 1, 0x11, 0}));
        out.write(new byte[]{(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    private static byte[] sidecarFor(File f, long mtime, long taken) throws Exception {
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(f, MetaV2.sha256Of(f), f.length(), 0L,
                null, "java", "1.3.0", System.currentTimeMillis(), TimeZone.getTimeZone("UTC"));
        meta.mtimeMs = mtime;
        meta.mtimeSource = "fs";
        meta.takenMs = taken;
        meta.takenSource = "sidecar";
        return meta.format().getBytes(StandardCharsets.UTF_8);
    }

    @Test public void restoreDisabledSkipsV1AndV2AndKeepsMtime() throws Exception {
        byte[] body = jpegSimple();
        File f = tempFile("gate-", ".jpg", body);
        long oldMtime = 1_500_000_000_000L;
        assertTrue(f.setLastModified(oldMtime));
        long before = f.lastModified();
        long targetMtime = 1_600_000_000_000L;
        byte[] v2 = sidecarFor(f, targetMtime, 1_610_000_000_000L);
        MetaRestore.FileOutcome off = MetaRestore.applyBytes(f, f.getName(), f.length(),
                MetaV2.sha256Of(f), v2, null, 0L, TimeZone.getTimeZone("UTC"), true, false);
        assertEquals("skipped", off.status);
        assertEquals(before, f.lastModified());
        // v1 also skipped (the check must precede the v1 branch).
        String v1 = "{\"schema\":\"mgs-meta/1\",\"length\":" + f.length()
                + ",\"sha256\":\"" + MetaV2.sha256Of(f) + "\",\"mtimeMs\":" + targetMtime
                + ",\"mtimeSource\":\"fs\",\"takenMs\":1610000000000,\"takenSource\":\"sidecar\"}";
        MetaRestore.FileOutcome off1 = MetaRestore.applyBytes(f, f.getName(), f.length(),
                MetaV2.sha256Of(f), v1.getBytes(StandardCharsets.UTF_8), null, 0L,
                TimeZone.getTimeZone("UTC"), true, false);
        assertEquals("skipped", off1.status);
        assertEquals(before, f.lastModified());
        // Enabled: mtime is restored.
        MetaRestore.FileOutcome on = MetaRestore.applyBytes(f, f.getName(), f.length(),
                MetaV2.sha256Of(f), v2, null, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("ok", on.status);
        assertEquals(targetMtime, f.lastModified());
    }

    @Test public void restoreHelpersGateOnConfigAndReadiness() {
        assertTrue(MetaRestore.restoreEnabled(null));
        assertTrue(MetaRestore.restoreEnabled(config(true)));
        assertFalse(MetaRestore.restoreEnabled(config(false)));
        assertTrue(MetaRestore.shouldPlanSidecar(config(true)));
        assertFalse(MetaRestore.shouldPlanSidecar(config(false)));
        assertFalse(MetaRestore.shouldApplyGalleryToRow(config(false), true));
        assertTrue(MetaRestore.shouldApplyGalleryToRow(config(true), true));
        assertFalse(MetaRestore.shouldApplyGalleryToRow(config(true), false));
        assertFalse(MetaRestore.shouldEnqueueMetaRetry(config(false)));
        assertTrue(MetaRestore.shouldEnqueueMetaRetry(config(true)));
    }

    // ------------------------------------------------------------ J4 idempotent retry

    @Test public void applyToRestoredSkipsExifRewriteAndKeepsRawBinding() throws Exception {
        File f = tempFile("restored-", ".jpg", jpegSimple());
        long oldMtime = 1_500_000_000_000L;
        assertTrue(f.setLastModified(oldMtime));
        byte[] sidecar = sidecarFor(f, 1_600_000_000_000L, 1_610_000_000_000L);
        String rawSha = MetaV2.sha256Of(f);
        long rawLen = f.length();
        // Simulate an EXIF rewrite that changed the local bytes and recorded the local digest.
        File rewritten = tempFile("rewritten-", ".jpg", jpegSimple());
        byte[] extra = "EXIFPADDING".getBytes(StandardCharsets.US_ASCII);
        try (FileOutputStream out = new FileOutputStream(rewritten)) {
            out.write(jpegSimple());
            out.write(extra);
        }
        String localSha = MetaV2.sha256Of(rewritten);
        assertFalse(rawSha.equals(localSha));
        // Idempotent second pass: raw binding accepted, bytes untouched, no EXIF writer needed.
        long sizeBefore = rewritten.length();
        MetaRestore.FileOutcome outcome = MetaRestore.applyToRestored(rewritten,
                rewritten.getName(), rawLen, rawSha, sidecar, 0L, TimeZone.getTimeZone("UTC"),
                true, true);
        assertEquals("ok", outcome.status);
        assertFalse(outcome.fileWritten);
        assertEquals(sizeBefore, rewritten.length());
        assertEquals(localSha, MetaV2.sha256Of(rewritten));
        assertEquals(1_600_000_000_000L, rewritten.lastModified());
        // Wrong raw binding is still rejected.
        MetaRestore.FileOutcome stale = MetaRestore.applyToRestored(rewritten,
                rewritten.getName(), rawLen, "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                sidecar, 0L, TimeZone.getTimeZone("UTC"), true, true);
        assertEquals("stale", stale.status);
        // restore disabled skips.
        MetaRestore.FileOutcome off = MetaRestore.applyToRestored(rewritten,
                rewritten.getName(), rawLen, rawSha, sidecar, 0L, TimeZone.getTimeZone("UTC"),
                true, false);
        assertEquals("skipped", off.status);
    }

    // ------------------------------------------------------------ J8 persistent retry store

    @Test public void metaRetryStoreRoundTripsAndSurvivesCorruption() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "meta-retry-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        MetaRetryStore.Entry e = new MetaRetryStore.Entry();
        e.remotePath = "/dav/root/DCIM/a.jpg";
        e.target = "t1";
        e.localPath = "C:/x/a.jpg";
        e.displayName = "a.jpg";
        e.actualLength = 123L;
        e.actualSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        e.localSha256 = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        e.localLength = 140L;
        e.sidecar = "{\"schema\":\"mgs-meta/2\"}".getBytes(StandardCharsets.UTF_8);
        e.rowId = "7";
        e.sha1 = "abc";
        e.attempts = 2;
        e.nextAtMs = 99L;
        List<MetaRetryStore.Entry> list = new ArrayList<>();
        list.add(e);
        MetaRetryStore.save(dir, "t1", list);
        List<MetaRetryStore.Entry> loaded = MetaRetryStore.load(dir, "t1");
        assertEquals(1, loaded.size());
        assertEquals(e.remotePath, loaded.get(0).remotePath);
        assertEquals(e.localSha256, loaded.get(0).localSha256);
        assertEquals(e.localLength, loaded.get(0).localLength);
        assertEquals(e.attempts, loaded.get(0).attempts);
        assertEquals(e.nextAtMs, loaded.get(0).nextAtMs);
        assertEquals(new String(e.sidecar, StandardCharsets.UTF_8),
                new String(loaded.get(0).sidecar, StandardCharsets.UTF_8));
        assertTrue("other target is isolated", MetaRetryStore.load(dir, "t2").isEmpty());
        // Corrupt file -> empty list, never throws.
        try (FileOutputStream out = new FileOutputStream(MetaRetryStore.file(dir))) {
            out.write("{not json".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(MetaRetryStore.load(dir, "t1").isEmpty());
    }

    // ------------------------------------------------------------ J2 gallery full fields

    @Test public void gallerySnapshotBuildsAllFieldsAndFillsOnlyBlanks() {
        MetaV2.Gallery g = GallerySnapshot.build(7L, "server-1", 9L, "Camera", "a description",
                Boolean.TRUE, 1_600_000_000_000L, 1_600_000_000_000L, 4032, 3024, 0, 0L);
        assertNotNull(g);
        assertEquals(Long.valueOf(7L), g.mediaId);
        assertEquals("server-1", g.serverId);
        assertEquals(Long.valueOf(9L), g.albumId);
        assertEquals("Camera", g.albumName);
        assertEquals("a description", g.description);
        assertEquals(Boolean.TRUE, g.isFavorite);
        assertEquals(Integer.valueOf(4032), g.width);
        assertEquals(Integer.valueOf(3024), g.height);
        assertEquals(Integer.valueOf(0), g.localFlag);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("_id", 7L);
        row.put("serverId", "server-1");
        row.put("albumId", 9L);
        row.put("albumName", "Camera");
        row.put("description", "from row");
        row.put("isFavorite", 1L);
        row.put("dateTaken", 1_600_000_000_000L);
        row.put("mixedDateTime", 1_600_000_000_000L);
        row.put("width", 4032L);
        row.put("height", 3024L);
        row.put("localFlag", 0L);
        MetaV2.Gallery fromRow = GallerySnapshot.fromRow(row, 0L, "7");
        assertNotNull(fromRow);
        assertEquals("from row", fromRow.description);
        assertEquals(Boolean.TRUE, fromRow.isFavorite);
        assertEquals("Camera", fromRow.albumName);
        // decideGallery fills description/isFavorite only when blank.
        MetaRestore.RowState blank = new MetaRestore.RowState();
        MetaRestore.GalleryApply applied = MetaRestore.decideGallery(blank, null, g, 1_600_000_000_000L);
        assertTrue(applied.applied.contains("description"));
        assertTrue(applied.applied.contains("isFavorite"));
        assertTrue(applied.applied.contains("dateTaken"));
        MetaRestore.RowState filled = new MetaRestore.RowState();
        filled.description = "keep";
        filled.isFavorite = 1;
        filled.dateTaken = 1_700_000_000_000L;
        filled.mixedDateTime = 1_700_000_000_000L;
        MetaRestore.GalleryApply skipped = MetaRestore.decideGallery(filled, null, g,
                1_600_000_000_000L);
        assertFalse(skipped.applied.contains("description"));
        assertFalse(skipped.applied.contains("isFavorite"));
        assertFalse(skipped.applied.contains("dateTaken"));
    }

    // ------------------------------------------------------------ J9 mirror backfill / C++ parity

    @Test public void mirrorModeAllowsBackfillButReadonlyDoesNot() {
        Config mirror = Config.from(new FakeSharedPreferences()
                .put("replace_mode", "mirror")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("meta_enabled", true)
                .put("meta_backfill_enabled", true));
        assertTrue(mirror.metaBackfillAllowed());
        Config off = Config.from(new FakeSharedPreferences()
                .put("replace_mode", "off")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("meta_enabled", true)
                .put("meta_backfill_enabled", true));
        assertFalse(off.metaBackfillAllowed());
        Config disabled = Config.from(new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("meta_enabled", false)
                .put("meta_backfill_enabled", true));
        assertFalse(disabled.metaBackfillAllowed());
    }

    @Test public void cppGeneratedSidecarWithXmpIccHeicFieldsIsAccepted() throws Exception {
        // C++ (t16/t17) writes embedded.xmp*/icc*/heic/avif; Java must parse and restore them.
        String json = "{\"schema\":\"mgs-meta/2\",\"length\":4,\"sha256\":\""
                + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                + "\",\"kind\":\"image\",\"mtimeMs\":\"1600000000000\","
                + "\"mtimeSource\":\"fs\",\"takenMs\":\"1600000000000\","
                + "\"takenSource\":\"sidecar\",\"media\":{\"format\":\"heic\","
                + "\"video\":false},\"embedded\":{\"xmpPresent\":true,"
                + "\"xmpSha256\":\"" + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                + "\",\"iccPresent\":true,\"iccSha256\":\""
                + "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
                + "\",\"iccProfile\":\"Display P3\"},\"generator\":{\"backend\":\"native\","
                + "\"version\":\"1.3.0\"},\"writtenAtMs\":\"1600000000001\"}";
        MetaV2.Envelope env = MetaV2.parse(json.getBytes(StandardCharsets.UTF_8));
        assertTrue("C++ sidecar must parse: " + env.status + " " + env.reason, env.ok());
        assertEquals("heic", env.meta.media.format);
        assertEquals(Boolean.TRUE, env.meta.embedded.xmpPresent);
        assertEquals(Boolean.TRUE, env.meta.embedded.iccPresent);
        assertEquals("Display P3", env.meta.embedded.iccProfile);
        assertEquals("native", env.meta.generatorBackend);
        assertEquals("1.3.0", env.meta.generatorVersion);
        // Re-formatting preserves the embedded block.
        MetaV2.Envelope again = MetaV2.parse(env.meta.format().getBytes(StandardCharsets.UTF_8));
        assertTrue(again.ok());
        assertEquals(env.meta.embedded.xmpSha256, again.meta.embedded.xmpSha256);
        assertEquals(env.meta.embedded.iccSha256, again.meta.embedded.iccSha256);
        assertEquals("Display P3", again.meta.embedded.iccProfile);
        // AVIF format-only sidecar also accepted.
        String avif = json.replace("\"format\":\"heic\"", "\"format\":\"avif\"");
        assertTrue(MetaV2.parse(avif.getBytes(StandardCharsets.UTF_8)).ok());
    }

    // ------------------------------------------------------------ round-3 (F12/F15/F16)

    @Test public void exifWrittenThenMtimeFailsRetriesViaRestoredDigest() throws Exception {
        File f = tempFile("exif-", ".jpg", jpegSimple());
        assertTrue(f.setLastModified(1_500_000_000_000L));
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(f, MetaV2.sha256Of(f), f.length(), 0L,
                null, "java", "1.3.0", System.currentTimeMillis(), TimeZone.getTimeZone("UTC"));
        meta.embedded = new MetaV2.Embedded();
        meta.embedded.exif = new MetaV2.Exif();
        meta.embedded.exif.strings.put("make", "TestMake");
        meta.mtimeMs = 1_600_000_000_000L;
        meta.mtimeSource = "fs";
        byte[] sidecar = meta.format().getBytes(StandardCharsets.UTF_8);
        String rawSha = MetaV2.sha256Of(f);
        long rawLen = f.length();
        File dataDir = new File(System.getProperty("java.io.tmpdir"),
                "meta-exif-retry-" + System.nanoTime());
        assertTrue(dataDir.mkdirs());
        MetaRestore.MtimeSetter prev = MetaRestore.sMtimeSetter;
        try {
            MetaRestore.sMtimeSetter = (file, ms) -> false;
            MetaRestore.FileOutcome failed = MetaRestore.applyBytes(f, f.getName(), rawLen, rawSha,
                    sidecar, new JpegExifWriter(), 0L, TimeZone.getTimeZone("UTC"), true, true);
            assertEquals("failed", failed.status);
            assertEquals("set_mtime", failed.reason);
            assertTrue("EXIF bytes were written before mtime failed", failed.fileWritten);
            String postSha = MetaV2.sha256Of(f);
            assertFalse("EXIF write changed the bytes", rawSha.equals(postSha));
            // The post-EXIF digest is persisted so the retry recognizes the restored local bytes.
            String persisted = MetaRestore.persistPostWriteDigest(f, rawSha, "t1",
                    "/dav/root/DCIM/a.jpg", dataDir);
            assertEquals(postSha, persisted);
            String[] digest = MetaV2Support.readLocalDigest(dataDir, "t1",
                    "/dav/root/DCIM/a.jpg");
            assertTrue(MetaRestore.isRestoredLocal(f, postSha, f.length(), digest));
            // Retry path: only mtime remains, EXIF is not rewritten, raw binding still accepted.
            MetaRestore.sMtimeSetter = null;
            long lenBefore = f.length();
            MetaRestore.FileOutcome retry = MetaRestore.applyToRestored(f, f.getName(), rawLen,
                    rawSha, sidecar, 0L, TimeZone.getTimeZone("UTC"), true, true);
            assertEquals("ok", retry.status);
            assertFalse(retry.fileWritten);
            assertEquals(lenBefore, f.length());
            assertEquals(postSha, MetaV2.sha256Of(f));
            assertEquals(1_600_000_000_000L, f.lastModified());
            // Second retry is idempotent.
            MetaRestore.FileOutcome again = MetaRestore.applyToRestored(f, f.getName(), rawLen,
                    rawSha, sidecar, 0L, TimeZone.getTimeZone("UTC"), true, true);
            assertEquals("ok", again.status);
            assertEquals(postSha, MetaV2.sha256Of(f));
        } finally {
            MetaRestore.sMtimeSetter = prev;
        }
    }

    @Test public void exhaustedMetaRetryStaysFailedAndPersists() throws Exception {
        assertFalse(DownloadQueue.metaRetryExhausted(7));
        assertTrue(DownloadQueue.metaRetryExhausted(8));
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "meta-exhaust-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        MetaRetryStore.Entry e = new MetaRetryStore.Entry();
        e.remotePath = "/dav/root/DCIM/e.jpg";
        e.target = "t1";
        e.localPath = "C:/x/e.jpg";
        e.displayName = "e.jpg";
        e.actualLength = 10L;
        e.actualSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        e.attempts = 8;
        e.exhausted = true;
        e.nextAtMs = 0L;
        List<MetaRetryStore.Entry> list = new ArrayList<>();
        list.add(e);
        MetaRetryStore.save(dir, "t1", list);
        List<MetaRetryStore.Entry> loaded = MetaRetryStore.load(dir, "t1");
        assertEquals(1, loaded.size());
        assertTrue("exhausted flag survives restart", loaded.get(0).exhausted);
        // Terminal failed items are surfaced in the pending view with state/reason.
        UploadProgressPublisher.PendingItem item = new UploadProgressPublisher.PendingItem(
                "k", "e.jpg", "/DCIM/e.jpg", 10L, false, "DCIM", "failed", "meta_restore_failed");
        assertEquals("failed", item.state);
        assertEquals("meta_restore_failed", item.reason);
        UploadProgressPublisher.PendingItem legacy = new UploadProgressPublisher.PendingItem(
                "k", "e.jpg", "/DCIM/e.jpg", 10L, false, "DCIM");
        assertNull(legacy.state);
        assertNull(legacy.reason);
    }

    @Test public void metaRetryStoreConcurrentSavesForDifferentTargetsDoNotLoseEntries()
            throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "meta-concurrent-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        int threads = 6;
        final List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final String target = "t" + t;
            Thread w = new Thread(() -> {
                try {
                    for (int i = 0; i < 25; i++) {
                        MetaRetryStore.Entry e = new MetaRetryStore.Entry();
                        e.remotePath = "/dav/root/DCIM/" + target + "-" + i + ".jpg";
                        e.target = target;
                        e.localPath = "C:/x/" + target + "-" + i + ".jpg";
                        e.displayName = target + "-" + i + ".jpg";
                        e.actualLength = 100L + i;
                        e.actualSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
                        List<MetaRetryStore.Entry> list = new ArrayList<>();
                        list.add(e);
                        MetaRetryStore.save(dir, target, list);
                    }
                } catch (Throwable bad) {
                    errors.add(bad);
                }
            }, "meta-save-" + t);
            workers.add(w);
            w.start();
        }
        for (Thread w : workers) w.join(30_000L);
        assertTrue("no worker failed: " + errors, errors.isEmpty());
        for (int t = 0; t < threads; t++) {
            List<MetaRetryStore.Entry> loaded = MetaRetryStore.load(dir, "t" + t);
            assertEquals("target t" + t + " must survive concurrent saves", 1, loaded.size());
            assertEquals("t" + t, loaded.get(0).target);
        }
    }

    // ------------------------------------------------------------ round-4 (F19/F21)

    @Test public void metaRetryStoreIsClearedAfterLastEntryRemoved() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "meta-clear-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        Config cfg = config(true);
        String target = OriginalStore.targetKey(cfg);
        DownloadQueue q = new DownloadQueue(cfg, null, dir);
        DownloadQueue.MetaRetry retry = new DownloadQueue.MetaRetry(
                "/dav/root/DCIM/r.jpg", target, "C:/x/r.jpg", "r.jpg", 10L,
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                null, "123", "sha1");
        q.enqueueMetaRetry(retry);
        assertEquals("enqueue must persist the retry", 1, MetaRetryStore.load(dir, target).size());
        q.finishMetaRetry(retry);
        assertTrue("last entry removed must clear the persisted target (F19)",
                MetaRetryStore.load(dir, target).isEmpty());
        DownloadQueue reloaded = new DownloadQueue(cfg, null, dir);
        reloaded.loadMetaRetries();
        assertFalse("completed retry must not be resurrected on reload",
                reloaded.isMetaHeldForTest("/dav/root/DCIM/r.jpg"));
    }

    @Test public void finalizeRowFailureKeepsPendingVisibleAndRetryCompletes() throws Exception {
        checkRowRetry(false);
    }

    @Test public void rowRetryAfterExifUsesOriginalBindingAndLocalProof() throws Exception {
        checkRowRetry(true);
    }

    private void checkRowRetry(boolean rewritten) throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "meta-finalize-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        Config cfg = config(true);
        File local = tempFile("finalize-", ".jpg", jpegSimple());
        String sha = MetaV2.sha256Of(local);
        String target = OriginalStore.targetKey(cfg);
        String remote = "/dav/root/DCIM/finalize-row.jpg";
        MetaV2.Gallery gallery = new MetaV2.Gallery();
        gallery.albumId = 7L;
        gallery.albumName = "Camera";
        gallery.description = "desc";
        gallery.isFavorite = Boolean.TRUE;
        gallery.dateTakenMs = 1_600_000_000_000L;
        gallery.mixedDateTimeMs = 1_600_000_000_000L;
        gallery.width = 16;
        gallery.height = 16;
        MetaV2 meta = MetaSidecarBuilder.buildForUpload(local, sha, local.length(),
                1_600_000_000_000L, gallery, "java", "1.3.0",
                System.currentTimeMillis(), TimeZone.getTimeZone("UTC"));
        assertNotNull(meta);
        byte[] sidecar = meta.format().getBytes(StandardCharsets.UTF_8);
        DownloadQueue.MetaOutput out = new DownloadQueue.MetaOutput("ok", null, meta, 0L,
                CaptureTime.UNKNOWN, MetaRestore.pathHash(remote), cfg, sidecar);

        final int[] rowCalls = {0};
        DownloadQueue.Ingest ingest = new DownloadQueue.Ingest() {
            @Override public void ingest(String absolutePath) {
            }

            @Override public boolean applyCaptureTime(String localPath, String rowId,
                    long takenMs, long mtimeMs) {
                return true;
            }

            @Override public boolean applySidecarGallery(File dest, String rowId, String sha1,
                    MetaV2.Gallery g, long takenMs) {
                rowCalls[0]++;
                return rowCalls[0] > 1;
            }
        };
        DownloadQueue q = new DownloadQueue(cfg, ingest, dir);
        DownloadQueue.setElapsedForTest(() -> System.nanoTime() / 1_000_000L);
        DownloadQueue.Pending pending = new DownloadQueue.Pending(remote, "DCIM/finalize-row.jpg",
                local.length(), target, local.getAbsolutePath(), false, "123", "sha1");
        q.addPendingForTest(pending);
        String published = sha;
        if (rewritten) {
            byte[] raw = java.nio.file.Files.readAllBytes(local.toPath());
            try (FileOutputStream os = new FileOutputStream(local)) {
                os.write(raw, 0, 2);
                os.write(segment(0xFE, new byte[]{1, 2, 3}));
                os.write(raw, 2, raw.length - 2);
            }
            published = MetaRestore.persistPostWriteDigest(local, sha, target, remote, dir);
            assertNotNull(published);
            assertFalse(sha.equals(published));
            assertNull(MetaV2Support.readLocalDigest(dir, target, remote, published));
            assertNotNull(MetaV2Support.readLocalDigest(dir, target, remote, sha));
        }
        assertTrue(q.submitFinalize(pending, cfg, local, local, published, false,
                CaptureTime.UNKNOWN, out, true, null, null));

        assertEquals("first row update fails", 1, rowCalls[0]);
        assertFalse("row failure must not mark the item Done (F21)", q.isDoneForTest(remote));
        assertTrue("row failure keeps the item pending", q.isPendingForTest(remote));
        assertTrue("row failure holds the verified original for retry",
                q.isMetaHeldForTest(remote));
        boolean visibleFailed = false;
        for (UploadProgressPublisher.PendingItem item : q.pendingItemsForTest(10)) {
            if ("failed".equals(item.state) && "meta_restore_failed".equals(item.reason)) {
                visibleFailed = true;
            }
        }
        assertTrue("failed row update must be visible in pendingItems (F21)", visibleFailed);
        List<MetaRetryStore.Entry> entries = MetaRetryStore.load(dir, target);
        assertEquals(1, entries.size());

        assertEquals(sha, entries.get(0).actualSha256);
        assertEquals(meta.length, entries.get(0).actualLength);
        // Make the retry immediately due and run the real retry thread: the second row update
        // succeeds, and only then does the item become Done.
        entries.get(0).nextAtMs = 0L;
        MetaRetryStore.save(dir, target, entries);
        q.setRunningForTest(true);
        q.startMetaRetryThread();
        long deadline = System.currentTimeMillis() + 10_000L;
        // finishMetaRetry publishes Done under the queue lock before it flushes the
        // retry store on the worker. Wait for both independent observable effects.
        while ((!q.isDoneForTest(remote) || !MetaRetryStore.load(dir, target).isEmpty())
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertTrue("retry success must complete the item", q.isDoneForTest(remote));
        assertFalse("completed item must leave pending", q.isPendingForTest(remote));
        assertFalse(q.isMetaHeldForTest(remote));
        assertTrue("completed retry must not remain persisted",
                MetaRetryStore.load(dir, target).isEmpty());
        assertEquals("row update attempted again on retry", 2, rowCalls[0]);
        q.setRunningForTest(false);
        DownloadQueue.setElapsedForTest(null);
    }
}
