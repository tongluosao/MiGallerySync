package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * §4.7 time semantics for mgs-meta/2: EXIF wall clock with/without paired OffsetTime*,
 * MP4 UTC, filename wall/epoch-13, gallery epoch fallback, DST overlap/gap, v1 upgrade
 * and the shared time_*.json vectors (TV1-TV8, same data the C++ side asserts).
 *
 * <p>Device timezone D is always fixed explicitly: injected via the TimeZone overload or
 * TimeZone.setDefault(...) restored in finally. Nothing depends on the machine default.
 */
public class MetaTimeComputeTest {

    private static final String[] TIME_VECTORS = {
            "time_exif_no_offset_cn.json",
            "time_exif_offset_plus09.json",
            "time_filename_local_cn.json",
            "time_gallery_epoch.json",
            "time_mp4_utc.json",
            "time_exif_no_offset_dst_overlap_ny.json",
            "time_exif_no_offset_dst_gap_ny.json",
            "time_exif_bad_offset.json",
    };

    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final TimeZone NEW_YORK = TimeZone.getTimeZone("America/New_York");
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadVector(String name) throws Exception {
        InputStream in = MetaTimeComputeTest.class.getResourceAsStream("/meta-vectors/" + name);
        assertNotNull("vector missing: " + name, in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            Object root = JsonStrict.parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
            assertTrue(name + " must be a JSON object", root instanceof Map);
            return (Map<String, Object>) root;
        } finally {
            in.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    private static MetaV2.Exif exifOf(Map<String, Object> input) {
        Map<String, Object> exifMap = mapOf(input, "exif");
        if (exifMap == null) return null;
        MetaV2.Exif exif = new MetaV2.Exif();
        for (Map.Entry<String, Object> e : exifMap.entrySet()) {
            exif.strings.put(e.getKey(), String.valueOf(e.getValue()));
        }
        return exif;
    }

    private static MetaV2.Mp4 mp4Of(Map<String, Object> input) {
        Map<String, Object> mp4Map = mapOf(input, "mp4");
        if (mp4Map == null) return null;
        MetaV2.Mp4 mp4 = new MetaV2.Mp4();
        Object c = mp4Map.get("creationTime");
        if (c != null) mp4.creationTime = String.valueOf(c);
        return mp4;
    }

    private static MetaV2.Gallery galleryOf(Map<String, Object> input) {
        Map<String, Object> gMap = mapOf(input, "gallery");
        if (gMap == null) return null;
        MetaV2.Gallery g = new MetaV2.Gallery();
        Object d = gMap.get("dateTakenMs");
        if (d != null) g.dateTakenMs = Long.parseLong(String.valueOf(d));
        Object m = gMap.get("mixedDateTimeMs");
        if (m != null) g.mixedDateTimeMs = Long.parseLong(String.valueOf(m));
        return g;
    }

    private static void assertExpected(Map<String, Object> vector, Map<String, Object> expected,
            MetaSidecarBuilder.TakenInfo info, String name) {
        Object taken = expected.get("takenMs");
        if (taken == null) {
            assertNull(name + " must not write taken/tz/takenLocal", info);
            return;
        }
        assertNotNull(name + " expected taken", info);
        assertEquals(name + " takenMs", Long.parseLong(String.valueOf(taken)), info.takenMs);
        assertEquals(name + " takenSource", String.valueOf(expected.get("takenSource")),
                info.takenSource);
        assertEquals(name + " takenLocal", String.valueOf(expected.get("takenLocal")),
                info.takenLocal);
        Object tz = expected.get("tzOffsetMinutes");
        if (tz == null) {
            assertNull(name + " tzOffsetMinutes must be absent", info.tzOffsetMinutes);
        } else {
            assertNotNull(name + " tzOffsetMinutes", info.tzOffsetMinutes);
            assertEquals(name + " tzOffsetMinutes", ((Number) tz).intValue(),
                    info.tzOffsetMinutes.intValue());
        }
        assertEquals("TV1 must differ from the wall-as-UTC error value", true,
                !"time_exif_no_offset_cn.json".equals(name) || info.takenMs != 1714566896000L);
        assertNotNull("vector " + name + " id", vector.get("id"));
    }

    private static MetaSidecarBuilder.TakenInfo deriveFromVector(Map<String, Object> vector) {
        @SuppressWarnings("unchecked")
        Map<String, Object> input = (Map<String, Object>) vector.get("input");
        TimeZone zone = TimeZone.getTimeZone(String.valueOf(vector.get("deviceTimeZone")));
        Object fileName = input.get("fileName");
        return MetaSidecarBuilder.deriveTaken(exifOf(input), mp4Of(input),
                fileName == null ? null : String.valueOf(fileName), galleryOf(input), zone);
    }

    private static byte[] jpegBytes() {
        return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
    }

    private static File jpegWithExif(File dir, String name, MetaV2.Exif exif) throws Exception {
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(jpegBytes());
        }
        if (exif != null) {
            String r = new JpegExifWriter().write(f, exif);
            assertTrue("EXIF write " + r,
                    JpegExifWriter.APPLIED.equals(r) || JpegExifWriter.NOOP.equals(r));
        }
        return f;
    }

    /** Minimal JPEG (SOI + SOF0 3x2 + EOI) so MetaSidecarBuilder keeps media. */
    private static File jpegWithSofDimensions(File dir, String name) throws Exception {
        byte[] bytes = new byte[]{
                (byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xC0, 0x00, 0x11, 0x08,
                0x00, 0x02, 0x00, 0x03,
                0x03,
                0x01, 0x22, 0x00,
                0x02, 0x11, 0x01,
                0x03, 0x11, 0x01,
                (byte) 0xFF, (byte) 0xD9};
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
        }
        return f;
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void putAscii(ByteArrayOutputStream out, String s) {
        for (int i = 0; i < s.length(); i++) out.write(s.charAt(i) & 0xFF);
    }

    /** Minimal ISO-BMFF file with ftyp + moov/mvhd carrying creation_time (1904 epoch). */
    private static File mp4WithCreation(File dir, String name, String isoUtc) throws Exception {
        long ms = MetaSidecarBuilder.parseIsoUtc(isoUtc);
        assertTrue("iso utc " + isoUtc, ms > 0L);
        long created = ms / 1000L + 2082844800L;
        ByteArrayOutputStream mvhd = new ByteArrayOutputStream();
        putInt(mvhd, 28);
        putAscii(mvhd, "mvhd");
        putInt(mvhd, 0); // version 0 + flags
        putInt(mvhd, (int) created);
        putInt(mvhd, (int) created);
        putInt(mvhd, 1000); // timescale
        putInt(mvhd, 0);    // duration
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        putInt(file, 12);
        putAscii(file, "ftyp");
        putAscii(file, "isom");
        putInt(file, 8 + mvhd.size());
        putAscii(file, "moov");
        file.write(mvhd.toByteArray());
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(file.toByteArray());
        }
        return f;
    }

    @Test public void sharedTimeVectorsDriveDeriveTaken() throws Exception {
        for (String name : TIME_VECTORS) {
            Map<String, Object> vector = loadVector(name);
            @SuppressWarnings("unchecked")
            Map<String, Object> expected = (Map<String, Object>) vector.get("expected");
            MetaSidecarBuilder.TakenInfo info = deriveFromVector(vector);
            assertExpected(vector, expected, info, name);
        }
        // TV1 explicitly differs from the old wall-as-UTC error value.
        Map<String, Object> tv1 = loadVector("time_exif_no_offset_cn.json");
        MetaSidecarBuilder.TakenInfo info = deriveFromVector(tv1);
        assertNotNull(info);
        assertNotEquals(1714566896000L, info.takenMs);
        assertEquals(1714538096000L, info.takenMs);
    }

    @Test public void sharedTimeVectorsThroughBuildForUploadWithDefaultZone() throws Exception {
        File dir = Files.createTempDirectory("meta-time").toFile();
        TimeZone saved = TimeZone.getDefault();
        try {
            for (String name : TIME_VECTORS) {
                Map<String, Object> vector = loadVector(name);
                @SuppressWarnings("unchecked")
                Map<String, Object> input = (Map<String, Object>) vector.get("input");
                @SuppressWarnings("unchecked")
                Map<String, Object> expected = (Map<String, Object>) vector.get("expected");
                TimeZone zone = TimeZone.getTimeZone(String.valueOf(vector.get("deviceTimeZone")));
                TimeZone.setDefault(zone);
                String kind = String.valueOf(input.get("kind"));
                String fileName = String.valueOf(input.get("fileName"));
                File file;
                if ("video".equals(kind)) {
                    file = mp4WithCreation(dir, fileName,
                            String.valueOf(mapOf(input, "mp4").get("creationTime")));
                } else {
                    file = jpegWithExif(dir, fileName, exifOf(input));
                }
                String sha = MetaV2.sha256Of(file);
                assertNotNull(name + " sha", sha);
                MetaV2 meta = MetaSidecarBuilder.buildForUpload(file, sha, file.length(),
                        1704170096000L, galleryOf(input), "java", "1.0", 1800000000000L);
                assertNotNull(name + " meta", meta);
                Object taken = expected.get("takenMs");
                if (taken == null) {
                    assertFalse(name + " no taken", meta.hasTaken());
                    assertNull(name + " no takenSource", meta.takenSource);
                    assertNull(name + " no takenLocal", meta.takenLocal);
                    assertNull(name + " no tz", meta.tzOffsetMinutes);
                } else {
                    assertEquals(name + " takenMs", Long.parseLong(String.valueOf(taken)), meta.takenMs);
                    assertEquals(name + " takenSource", String.valueOf(expected.get("takenSource")),
                            meta.takenSource);
                    assertEquals(name + " takenLocal", String.valueOf(expected.get("takenLocal")),
                            meta.takenLocal);
                    Object tz = expected.get("tzOffsetMinutes");
                    if (tz == null) {
                        assertNull(name + " tz absent", meta.tzOffsetMinutes);
                    } else {
                        assertEquals(name + " tz", ((Number) tz).intValue(),
                                meta.tzOffsetMinutes.intValue());
                    }
                }
                String json = meta.format();
                assertNotNull(name + " format", json);
                MetaV2.Envelope env = MetaV2.parse(json.getBytes(StandardCharsets.UTF_8));
                assertTrue(name + " round-trip: " + env.status + "/" + env.reason, env.ok());
                assertEquals(name + " round-trip takenMs", meta.takenMs, env.meta.takenMs);
                assertEquals(name + " round-trip takenLocal", meta.takenLocal, env.meta.takenLocal);
                assertEquals(name + " round-trip tz", meta.tzOffsetMinutes, env.meta.tzOffsetMinutes);
            }
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    @Test public void exifOffsetPairingAndFallback() {
        // DateTimeOriginal unparseable -> next date tag DateTimeDigitized with its own Offset.
        MetaV2.Exif e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:02:30 12:00:00");
        e.strings.put("dateTimeDigitized", "2024:05:01 12:34:56");
        e.strings.put("offsetTimeDigitized", "+02:00");
        MetaSidecarBuilder.TakenInfo info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null,
                SHANGHAI);
        assertNotNull(info);
        assertEquals("exif", info.takenSource);
        assertEquals(1714566896000L - 120L * 60000L, info.takenMs);
        assertEquals(Integer.valueOf(120), info.tzOffsetMinutes);
        assertEquals("2024-05-01 12:34:56", info.takenLocal);

        // Selected date tag has an invalid paired Offset: EXIF fails closed, no next tag,
        // no device-timezone fallback (a filename still works as the next priority).
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        e.strings.put("offsetTimeOriginal", "+99:00");
        e.strings.put("dateTimeDigitized", "2024:05:01 12:34:56");
        e.strings.put("offsetTimeDigitized", "+02:00");
        assertNull(MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI));
        info = MetaSidecarBuilder.deriveTaken(e, null, "IMG_20230501_123456.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals("filename", info.takenSource);
        assertEquals(1682915696000L, info.takenMs);
        assertNull("filename never writes tz", info.tzOffsetMinutes);

        // Unpaired OffsetTimeDigitized does not pair with DateTimeOriginal -> device zone.
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        e.strings.put("offsetTimeDigitized", "+09:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(1714538096000L, info.takenMs);
        assertEquals(Integer.valueOf(480), info.tzOffsetMinutes);

        // Unpaired OffsetTime (for DateTime) does not pair with DateTimeOriginal.
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        e.strings.put("offsetTime", "+02:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(Integer.valueOf(480), info.tzOffsetMinutes);

        // IFD0 DateTime pairs with OffsetTime.
        e = new MetaV2.Exif();
        e.strings.put("dateTime", "2024:05:01 12:34:56");
        e.strings.put("offsetTime", "+02:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(1714566896000L - 120L * 60000L, info.takenMs);
        assertEquals(Integer.valueOf(120), info.tzOffsetMinutes);

        // Offset boundaries: +14:00 / -14:00 valid, +14:01 invalid.
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        e.strings.put("offsetTimeOriginal", "+14:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(Integer.valueOf(840), info.tzOffsetMinutes);
        assertEquals(1714566896000L - 840L * 60000L, info.takenMs);
        e.strings.put("offsetTimeOriginal", "-14:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(Integer.valueOf(-840), info.tzOffsetMinutes);
        e.strings.put("offsetTimeOriginal", "+14:01");
        assertNull(MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI));

        // Strict Offset syntax: Z / no colon / no sign / spaces / minutes 60 are invalid.
        for (String bad : new String[]{"Z", "+0800", "08:00", "  ", "+08:60", "-14:30",
                "14:30", "+15:00", "+9:00", " +09:00"}) {
            e = new MetaV2.Exif();
            e.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
            e.strings.put("offsetTimeOriginal", bad);
            assertNull("invalid offset " + bad,
                    MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI));
        }

        // EXIF wall clock accepts ':' or '-' dates and trims trailing NUL/space.
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024-05-01 12:34:56   ");
        e.strings.put("offsetTimeOriginal", "+09:00");
        info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(1714534496000L, info.takenMs);
        assertEquals("2024-05-01 12:34:56", info.takenLocal);

        // Invalid calendar wall clocks are skipped; all invalid -> no EXIF taken.
        e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2024:02:30 12:00:00");
        e.strings.put("dateTime", "2023:02:29 12:00:00");
        assertNull(MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI));
    }

    @Test public void wallClockToEpochDstOverlapAndGap() {
        // New York fall-back 2024-11-03 02:00 EDT -> 01:00 EST: 01:30 happens twice;
        // the earlier UTC instant (EDT, -240) wins.
        MetaSidecarBuilder.WallResult r = MetaSidecarBuilder.wallToEpoch(
                "2024-11-03 01:30:00", NEW_YORK);
        assertNotNull("overlap must be valid", r);
        assertEquals(1730611800000L, r.takenMs);
        assertEquals(-240, r.tzMinutes);
        assertEquals("2024-11-03 01:30:00", MetaSidecarBuilder.renderLocal(r.takenMs, NEW_YORK));

        // New York spring gap 2024-03-10 02:30 does not exist -> fail-closed.
        assertNull(MetaSidecarBuilder.wallToEpoch("2024-03-10 02:30:00", NEW_YORK));

        // Shanghai: fixed +08:00, wall clock is NOT UTC.
        r = MetaSidecarBuilder.wallToEpoch("2024-05-01 12:34:56", SHANGHAI);
        assertNotNull(r);
        assertEquals(1714538096000L, r.takenMs);
        assertEquals(480, r.tzMinutes);
        assertEquals("2024-05-01 12:34:56", MetaSidecarBuilder.renderLocal(r.takenMs, SHANGHAI));
        assertNotEquals("wall must not be treated as UTC", 1714566896000L, r.takenMs);

        // UTC zone: wall == UTC wall.
        r = MetaSidecarBuilder.wallToEpoch("2024-05-01 12:34:56", UTC);
        assertNotNull(r);
        assertEquals(1714566896000L, r.takenMs);
        assertEquals(0, r.tzMinutes);

        // +14:00 boundary zone.
        r = MetaSidecarBuilder.wallToEpoch("2024-05-01 12:34:56",
                TimeZone.getTimeZone("GMT+14:00"));
        assertNotNull(r);
        assertEquals(1714566896000L - 840L * 60000L, r.takenMs);
        assertEquals(840, r.tzMinutes);

        // Malformed wall clocks.
        assertNull(MetaSidecarBuilder.wallToEpoch("2024-02-30 12:00:00", SHANGHAI));
        assertNull(MetaSidecarBuilder.wallToEpoch("2024:05:01 12:34:56X", SHANGHAI));
        assertNull(MetaSidecarBuilder.wallToEpoch("2024-05-01 12:34", SHANGHAI));
        assertNull(MetaSidecarBuilder.wallToEpoch("2024-05-01T12:34:56", SHANGHAI));
        assertNull(MetaSidecarBuilder.wallToEpoch(null, SHANGHAI));

        // Strict Offset parser boundaries.
        assertEquals(540, MetaSidecarBuilder.parseOffsetMinutes("+09:00"));
        assertEquals(840, MetaSidecarBuilder.parseOffsetMinutes("+14:00"));
        assertEquals(-840, MetaSidecarBuilder.parseOffsetMinutes("-14:00"));
        assertEquals(0, MetaSidecarBuilder.parseOffsetMinutes("+00:00"));
        assertEquals(Integer.MIN_VALUE, MetaSidecarBuilder.parseOffsetMinutes("+14:01"));
        assertEquals(Integer.MIN_VALUE, MetaSidecarBuilder.parseOffsetMinutes("+15:00"));
        assertEquals(Integer.MIN_VALUE, MetaSidecarBuilder.parseOffsetMinutes("Z"));
        assertEquals(Integer.MIN_VALUE, MetaSidecarBuilder.parseOffsetMinutes("+0800"));
    }

    @Test public void filenameWallAndEpochModes() {
        MetaSidecarBuilder.TakenInfo info = MetaSidecarBuilder.deriveTaken(null, null,
                "IMG_20230501_123456.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals("filename", info.takenSource);
        assertEquals(1682915696000L, info.takenMs);
        assertNull("filename never writes tz", info.tzOffsetMinutes);
        assertEquals("2023-05-01 12:34:56", info.takenLocal);
        assertNotEquals("filename takenLocal must not be UTC", "2023-05-01 04:34:56", info.takenLocal);

        // 13-digit epoch is absolute; takenLocal is rendered in D (not UTC).
        info = MetaSidecarBuilder.deriveTaken(null, null, "1704170096000.jpg", null, SHANGHAI);
        assertNotNull(info);
        assertEquals(1704170096000L, info.takenMs);
        assertEquals("filename", info.takenSource);
        assertNull(info.tzOffsetMinutes);
        assertEquals("2024-01-02 12:34:56", info.takenLocal);
        info = MetaSidecarBuilder.deriveTaken(null, null, "1704170096000.jpg", null, UTC);
        assertNotNull(info);
        assertEquals(1704170096000L, info.takenMs);
        assertEquals("2024-01-02 04:34:56", info.takenLocal);

        // Wall-clock filenames are second precision: the trailing 3 digits (ms) do not
        // shift takenMs (matches the C++ parse_name_time_fields).
        MetaSidecarBuilder.TakenInfo a = MetaSidecarBuilder.deriveTaken(null, null,
                "PXL_20240102_123456789.jpg", null, SHANGHAI);
        MetaSidecarBuilder.TakenInfo b = MetaSidecarBuilder.deriveTaken(null, null,
                "IMG_20240102_123456.jpg", null, SHANGHAI);
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(b.takenMs, a.takenMs);
        assertEquals(1704170096000L, a.takenMs);

        // Blocked export prefixes are never guessed.
        assertNull(MetaSidecarBuilder.deriveTaken(null, null, "mmexport1704170096000.jpg", null,
                SHANGHAI));
        assertNull(MetaSidecarBuilder.deriveTaken(null, null, "wx_camera_1704170096000.jpg", null,
                SHANGHAI));
        // A DST gap in a filename wall stamp is invalid.
        assertNull(MetaSidecarBuilder.deriveTaken(null, null, "IMG_20240310_023000.jpg", null,
                NEW_YORK));
    }

    @Test public void galleryEpochAndMixedFallback() {
        MetaV2.Gallery g = new MetaV2.Gallery();
        g.dateTakenMs = 1704170096000L;
        MetaSidecarBuilder.TakenInfo info = MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", g,
                SHANGHAI);
        assertNotNull(info);
        assertEquals("gallery", info.takenSource);
        assertEquals(1704170096000L, info.takenMs);
        assertNull("gallery never writes tz", info.tzOffsetMinutes);
        assertEquals("2024-01-02 12:34:56", info.takenLocal);
        assertNotEquals("gallery takenLocal must not be UTC", "2024-01-02 04:34:56", info.takenLocal);

        // dateTakenMs missing -> mixedDateTimeMs; absolute value is not re-interpreted.
        g = new MetaV2.Gallery();
        g.mixedDateTimeMs = 1704170096000L;
        info = MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", g, SHANGHAI);
        assertNotNull(info);
        assertEquals("gallery", info.takenSource);
        assertEquals(1704170096000L, info.takenMs);
        assertNull(info.tzOffsetMinutes);
        assertEquals("2024-01-02 12:34:56", info.takenLocal);

        // dateTakenMs present but implausible -> falls back to mixedDateTimeMs.
        g = new MetaV2.Gallery();
        g.dateTakenMs = 5L;
        g.mixedDateTimeMs = 1704170096000L;
        info = MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", g, SHANGHAI);
        assertNotNull(info);
        assertEquals(1704170096000L, info.takenMs);

        // No plausible gallery value -> no taken.
        g = new MetaV2.Gallery();
        g.dateTakenMs = 1L;
        g.mixedDateTimeMs = 2L;
        assertNull(MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", g, SHANGHAI));
    }

    @Test public void priorityExifThenMp4ThenFilenameThenGallery() {
        MetaV2.Exif exif = new MetaV2.Exif();
        exif.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        exif.strings.put("offsetTimeOriginal", "+09:00");
        MetaV2.Mp4 mp4 = new MetaV2.Mp4();
        mp4.creationTime = "2021-11-02T14:01:42Z";
        MetaV2.Gallery gallery = new MetaV2.Gallery();
        gallery.dateTakenMs = 1704170096000L;
        MetaSidecarBuilder.TakenInfo info = MetaSidecarBuilder.deriveTaken(exif, mp4,
                "IMG_20230501_123456.jpg", gallery, SHANGHAI);
        assertNotNull(info);
        assertEquals("exif", info.takenSource);
        assertEquals(1714534496000L, info.takenMs);

        // EXIF invalid (DST gap) -> MP4 wins over filename/gallery; tz=0 and UTC wall.
        exif = new MetaV2.Exif();
        exif.strings.put("dateTimeOriginal", "2024:03:10 02:30:00");
        info = MetaSidecarBuilder.deriveTaken(exif, mp4, "IMG_20230501_123456.jpg", gallery, NEW_YORK);
        assertNotNull(info);
        assertEquals("mp4", info.takenSource);
        assertEquals(1635861702000L, info.takenMs);
        assertEquals(Integer.valueOf(0), info.tzOffsetMinutes);
        assertEquals("2021-11-02 14:01:42", info.takenLocal);

        // No EXIF/MP4 -> filename wins over gallery.
        info = MetaSidecarBuilder.deriveTaken(null, null, "IMG_20230501_123456.jpg", gallery, SHANGHAI);
        assertNotNull(info);
        assertEquals("filename", info.takenSource);
        assertEquals(1682915696000L, info.takenMs);

        // Only gallery.
        info = MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", gallery, SHANGHAI);
        assertNotNull(info);
        assertEquals("gallery", info.takenSource);

        // Nothing at all -> no taken/tz/takenLocal.
        assertNull(MetaSidecarBuilder.deriveTaken(null, null, "photo.jpg", null, SHANGHAI));
    }

    @Test public void plausibleBoundaries() {
        assertTrue(CaptureTimePriority.plausible(946684800000L));
        assertFalse(CaptureTimePriority.plausible(946684799999L));
        assertFalse(CaptureTimePriority.plausible(4102444800000L));

        // EXIF with an explicit +00:00 offset at the plausible lower bound.
        MetaV2.Exif e = new MetaV2.Exif();
        e.strings.put("dateTimeOriginal", "2000:01:01 00:00:00");
        e.strings.put("offsetTimeOriginal", "+00:00");
        MetaSidecarBuilder.TakenInfo info = MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null,
                SHANGHAI);
        assertNotNull(info);
        assertEquals(946684800000L, info.takenMs);
        e.strings.put("dateTimeOriginal", "1999:12:31 23:59:59");
        e.strings.put("offsetTimeOriginal", "+00:00");
        assertNull(MetaSidecarBuilder.deriveTaken(e, null, "x.jpg", null, SHANGHAI));
    }

    @Test public void v1UpgradeKeepsAbsoluteTakenAndDerivesTakenLocalOnlyFromTz() {
        MetaV2 v1 = new MetaV2();
        v1.schema = MetaV2.SCHEMA_V1;
        v1.length = 123L;
        v1.sha256 = "a3f5c9e1b2d4f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f";
        v1.kind = "image";
        v1.mtimeMs = 1699000000000L;
        v1.mtimeSource = "filename";
        v1.takenMs = 1699000000000L;
        v1.takenSource = "filename";
        v1.tzOffsetMinutes = 480;

        // Locally derived taken differs: the existing v1 absolute value must win.
        MetaV2 local = new MetaV2();
        local.length = 123L;
        local.sha256 = v1.sha256;
        local.kind = "image";
        local.takenMs = 1714538096000L;
        local.takenSource = "exif";
        local.takenLocal = "2024-05-01 12:34:56";
        local.tzOffsetMinutes = 540;
        local.generatorBackend = "java";
        local.generatorVersion = "1.0";
        local.writtenAtMs = 1704170100000L;

        MetaV2 merged = MetaRestore.mergeV1Baseline(v1, local);
        assertEquals(1699000000000L, merged.takenMs);
        assertEquals("filename", merged.takenSource);
        assertEquals(Integer.valueOf(480), merged.tzOffsetMinutes);
        assertEquals("2023-11-03 16:26:40", merged.takenLocal);
        assertEquals("mgs-meta/1", merged.previousSchema);
        String out = merged.format();
        assertNotNull(out);
        assertTrue(out, out.contains("\"takenLocal\":\"2023-11-03 16:26:40\""));
        assertTrue(out, out.contains("\"tzOffsetMinutes\":480"));

        // v1 with taken but NO tz: no takenLocal, no tz, no device-zone inference.
        MetaV2 v1NoTz = new MetaV2();
        v1NoTz.schema = MetaV2.SCHEMA_V1;
        v1NoTz.length = 123L;
        v1NoTz.sha256 = v1.sha256;
        v1NoTz.kind = "image";
        v1NoTz.takenMs = 1699000000000L;
        v1NoTz.takenSource = "filename";
        MetaV2 mergedNoTz = MetaRestore.mergeV1Baseline(v1NoTz, local);
        assertEquals(1699000000000L, mergedNoTz.takenMs);
        assertNull(mergedNoTz.tzOffsetMinutes);
        assertNull(mergedNoTz.takenLocal);
        String outNoTz = mergedNoTz.format();
        assertNotNull(outNoTz);
        assertFalse(outNoTz, outNoTz.contains("takenLocal"));
        assertFalse(outNoTz, outNoTz.contains("tzOffsetMinutes"));

        // v1 without taken: the locally derived taken fields are used as-is.
        MetaV2 v1NoTaken = new MetaV2();
        v1NoTaken.schema = MetaV2.SCHEMA_V1;
        v1NoTaken.length = 123L;
        v1NoTaken.sha256 = v1.sha256;
        v1NoTaken.kind = "image";
        MetaV2 mergedLocal = MetaRestore.mergeV1Baseline(v1NoTaken, local);
        assertEquals(1714538096000L, mergedLocal.takenMs);
        assertEquals("exif", mergedLocal.takenSource);
        assertEquals("2024-05-01 12:34:56", mergedLocal.takenLocal);
        assertEquals(Integer.valueOf(540), mergedLocal.tzOffsetMinutes);
    }

    @Test public void v1ParseTreatsMissingTzAsUnknownAndBadStoredOffsetIsRejected() {
        String noTz = "{\"schema\":\"mgs-meta/1\",\"takenMs\":1699000000000,"
                + "\"takenSource\":\"filename\",\"video\":false}";
        MetaV2.Envelope env = MetaV2.parse(noTz.getBytes(StandardCharsets.UTF_8));
        assertTrue(env.ok());
        assertNull("v1 without tzOffsetMinutes must be unknown, not 0", env.meta.tzOffsetMinutes);

        String v2 = "{\"schema\":\"mgs-meta/2\",\"length\":1,\"sha256\":\""
                + "a3f5c9e1b2d4f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f"
                + "\",\"kind\":\"image\",\"tzOffsetMinutes\":\"+08:00\","
                + "\"generator\":{\"backend\":\"java\",\"version\":\"1.0\"},"
                + "\"writtenAtMs\":\"1704170100000\"}";
        MetaV2.Envelope bad = MetaV2.parse(v2.getBytes(StandardCharsets.UTF_8));
        assertEquals(MetaV2.Status.INVALID_FIELD, bad.status);
        assertNull(bad.meta);

        // A v2 sidecar's existing takenMs/takenLocal/tz round-trip untouched (never re-derived).
        String existing = "{\"schema\":\"mgs-meta/2\",\"length\":1,\"sha256\":\""
                + "a3f5c9e1b2d4f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f"
                + "\",\"kind\":\"image\",\"takenMs\":\"1714538096000\","
                + "\"takenSource\":\"exif\",\"takenLocal\":\"2024-05-01 12:34:56\","
                + "\"tzOffsetMinutes\":480,"
                + "\"generator\":{\"backend\":\"java\",\"version\":\"1.0\"},"
                + "\"writtenAtMs\":\"1704170100000\"}\n";
        MetaV2.Envelope parsed = MetaV2.parse(existing.getBytes(StandardCharsets.UTF_8));
        assertTrue(parsed.ok());
        assertEquals(1714538096000L, parsed.meta.takenMs);
        assertEquals("2024-05-01 12:34:56", parsed.meta.takenLocal);
        assertEquals(Integer.valueOf(480), parsed.meta.tzOffsetMinutes);
        assertEquals(existing, parsed.meta.format());
    }

    /**
     * Spec §4.3: the sidecar media.video flag is derived from kind. Directly
     * assert the MetaSidecarBuilder.buildForUpload output for an image and a
     * video original (t12 regression: C++ wrote "video":true for images).
     */
    @Test public void mediaVideoFollowsKind() throws Exception {
        File dir = Files.createTempDirectory("meta-media-video").toFile();
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(SHANGHAI);
            // Tiny JPEG with SOF0 (3x2) so the builder keeps the media object.
            File jpg = jpegWithSofDimensions(dir, "IMG_20240102_030405.jpg");
            String jpegSha = MetaV2.sha256Of(jpg);
            assertNotNull("jpeg sha", jpegSha);
            MetaV2 img = MetaSidecarBuilder.buildForUpload(jpg, jpegSha, jpg.length(),
                    1704170096000L, null, "java", "1.0", 1800000000000L, SHANGHAI);
            assertNotNull("image meta", img);
            assertEquals("image", img.kind);
            assertNotNull("image media", img.media);
            assertEquals("image media.video", Boolean.FALSE, img.media.video);
            String imgJson = img.format();
            assertNotNull("image json", imgJson);
            assertTrue("image json video:false", imgJson.contains("\"video\":false"));
            assertFalse("image json no video:true", imgJson.contains("\"video\":true"));
            MetaV2.Envelope imgEnv = MetaV2.parse(imgJson.getBytes(StandardCharsets.UTF_8));
            assertTrue("image parse: " + imgEnv.status + "/" + imgEnv.reason, imgEnv.ok());
            assertNotNull("image parsed media", imgEnv.meta.media);
            assertEquals("image parsed media.video", Boolean.FALSE, imgEnv.meta.media.video);

            File mp4 = mp4WithCreation(dir, "VID_20240203_040506.mp4", "2024-02-03T04:05:06Z");
            String mp4Sha = MetaV2.sha256Of(mp4);
            assertNotNull("mp4 sha", mp4Sha);
            MetaV2 vid = MetaSidecarBuilder.buildForUpload(mp4, mp4Sha, mp4.length(),
                    1704170096000L, null, "java", "1.0", 1800000000000L, SHANGHAI);
            assertNotNull("video meta", vid);
            assertEquals("video", vid.kind);
            assertNotNull("video media", vid.media);
            assertEquals("video media.video", Boolean.TRUE, vid.media.video);
            String vidJson = vid.format();
            assertNotNull("video json", vidJson);
            assertTrue("video json video:true", vidJson.contains("\"video\":true"));
            MetaV2.Envelope vidEnv = MetaV2.parse(vidJson.getBytes(StandardCharsets.UTF_8));
            assertTrue("video parse: " + vidEnv.status + "/" + vidEnv.reason, vidEnv.ok());
            assertNotNull("video parsed media", vidEnv.meta.media);
            assertEquals("video parsed media.video", Boolean.TRUE, vidEnv.meta.media.video);
        } finally {
            TimeZone.setDefault(saved);
        }
    }
}
