package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Shared JVM and native sidecar fixtures live in src/test/resources/meta-vectors/.
 *
 * <p>The same expectations must hold on both sides: canonical parse->format bytes equal the
 * vector text, bad vectors are rejected with the documented status/reason, v1 is read-only
 * compatible, and v1 -> v2 upgrades carry previousSchema.
 */
public class MetaVectorsTest {

    private static byte[] vec(String name) throws Exception {
        InputStream in = MetaVectorsTest.class.getResourceAsStream("/meta-vectors/" + name);
        assertNotNull("vector missing: " + name, in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static String vecText(String name) throws Exception {
        return new String(vec(name), StandardCharsets.UTF_8);
    }

    private static MetaV2 parseOk(String name) throws Exception {
        MetaV2.Envelope env = MetaV2.parse(vec(name));
        assertTrue(name + " should parse: " + env.status + "/" + env.reason, env.ok());
        return env.meta;
    }

    private static void assertRejected(String name, MetaV2.Status expected) throws Exception {
        MetaV2.Envelope env = MetaV2.parse(vec(name));
        assertEquals(name + " status", expected, env.status);
        assertNull(name + " meta", env.meta);
    }

    @Test public void canonicalV2VectorsRoundTripByteForByte() throws Exception {
        String[] canonical = { "v2_min.json", "v2_full_image.json", "v2_full_video.json" };
        for (String name : canonical) {
            MetaV2 meta = parseOk(name);
            String expected = vecText(name);
            String actual = meta.format();
            assertNotNull(name + " format", actual);
            assertEquals(name + " canonical bytes", expected, actual);
            assertTrue(name + " size", actual.getBytes(StandardCharsets.UTF_8).length <= MetaV2.MAX_BYTES);
        }
    }

    @Test public void fullImageVectorKeepsAllFields() throws Exception {
        MetaV2 m = parseOk("v2_full_image.json");
        assertEquals(1234567L, m.length);
        assertEquals("image", m.kind);
        assertEquals(1714538096000L, m.takenMs);
        assertEquals("exif", m.takenSource);
        assertEquals("2024-05-01 12:34:56", m.takenLocal);
        assertEquals(Integer.valueOf(480), m.tzOffsetMinutes);
        assertEquals(Integer.valueOf(4000), m.media.width);
        assertEquals(Integer.valueOf(3000), m.media.height);
        assertEquals("jpeg", m.media.format);
        assertEquals("Xiaomi", m.embedded.exif.strings.get("make"));
        assertEquals("1/125", m.embedded.exif.strings.get("exposureTime"));
        assertEquals(Integer.valueOf(100), m.embedded.exif.ints.get("iso"));
        assertEquals(Double.valueOf(31.2304), m.embedded.exif.gpsNumbers.get("lat"));
        assertEquals(Double.valueOf(121.4737), m.embedded.exif.gpsNumbers.get("lon"));
        assertEquals("WGS-84", m.embedded.exif.gpsStrings.get("mapDatum"));
        assertEquals(Boolean.FALSE, m.embedded.xmpPresent);
        assertEquals(Boolean.TRUE, m.embedded.iccPresent);
        assertEquals("Display P3", m.embedded.iccProfile);
        assertEquals(Long.valueOf(42), m.gallery.mediaId);
        assertEquals("Camera", m.gallery.albumName);
        assertEquals(Boolean.TRUE, m.gallery.isFavorite);
        assertEquals(Long.valueOf(1714538096000L), m.gallery.dateTakenMs);
        assertEquals(Long.valueOf(1714538096000L), m.gallery.mixedDateTimeMs);
    }

    @Test public void fullVideoVectorKeepsMp4AndGallery() throws Exception {
        MetaV2 m = parseOk("v2_full_video.json");
        assertEquals("video", m.kind);
        assertTrue(m.isVideo());
        assertEquals(Long.valueOf(12345L), m.media.durationMs);
        assertEquals(Integer.valueOf(0), m.media.rot);
        assertEquals("mp4", m.media.format);
        assertNull("video vector has no exif", m.embedded.exif);
        assertNotNull(m.embedded.mp4);
        assertEquals("2021-11-02T14:01:42Z", m.embedded.mp4.creationTime);
        assertEquals("+31.2304+121.4737/", m.embedded.mp4.location);
        assertEquals(Integer.valueOf(1920), m.embedded.mp4.videoWidth);
        assertEquals("Videos", m.gallery.albumName);
        assertEquals(1635861702000L, m.takenMs);
        assertEquals("mp4", m.takenSource);
        assertEquals(Integer.valueOf(0), m.tzOffsetMinutes);
        assertEquals("2021-11-02 14:01:42", m.takenLocal);
        assertTrue(vecText("v2_full_video.json").contains("\"takenMs\":\"1635861702000\""));
    }

    @Test public void v1VectorsAreReadableAsLegacy() throws Exception {
        MetaV2 v1 = parseOk("v1_time_only.json");
        assertEquals(MetaV2.SCHEMA_V1, v1.schema);
        assertEquals("image", v1.kind);
        assertEquals(123L, v1.length);
        assertEquals(1699000000000L, v1.mtimeMs);
        assertEquals("filename", v1.mtimeSource);
        assertEquals(1699000000000L, v1.takenMs);
        assertEquals(Integer.valueOf(480), v1.tzOffsetMinutes);
        assertTrue(v1.bindsTo(123L, v1.sha256));

        MetaV2 weak = parseOk("v1_no_sha.json");
        assertEquals(MetaV2.SCHEMA_V1, weak.schema);
        assertEquals(1699000000000L, weak.takenMs);
        assertNull(weak.sha256);
        assertFalse("v1 without sha never binds", weak.bindsTo(1L, "a".repeat(64)));
    }

    @Test public void v1UpgradeCarriesPreviousSchema() throws Exception {
        MetaV2 v1 = parseOk("v1_time_only.json");
        MetaV2 local = new MetaV2();
        local.length = 123L;
        local.sha256 = v1.sha256;
        local.kind = "image";
        local.generatorBackend = "java";
        local.generatorVersion = "1.0";
        local.writtenAtMs = 1704170100000L;
        MetaV2 upgraded = MetaRestore.mergeV1Baseline(v1, local);
        String expected = vecText("v1_previous_expected.json");
        assertEquals("v1 -> v2 canonical upgrade", expected, upgraded.format());
        assertEquals(1699000000000L, upgraded.takenMs);
        assertEquals(Integer.valueOf(480), upgraded.tzOffsetMinutes);
        assertEquals("2023-11-03 16:26:40", upgraded.takenLocal);
    }

    @Test public void numericMsAndSessionNumberFormsAreAccepted() throws Exception {
        MetaV2 m = parseOk("v2_numbers_as_strings.json");
        assertEquals(1704170096000L, m.mtimeMs);
        assertEquals(1714566896000L, m.takenMs);
        assertEquals(1704170100000L, m.writtenAtMs);
        String out = m.format();
        assertNotNull(out);
        assertTrue("always written as strings", out.contains("\"mtimeMs\":\"1704170096000\""));
        assertTrue(out.contains("\"writtenAtMs\":\"1704170100000\""));
    }

    @Test public void duplicateKeyFirstWins() throws Exception {
        MetaV2 m = parseOk("v2_dup_key.json");
        assertEquals(123L, m.length);
    }

    @Test public void floatValuesKeepCanonicalNumberText() throws Exception {
        MetaV2 m = parseOk("v2_float_preserve_input.json");
        assertEquals(1.8, m.embedded.exif.strings.get("fNumber").equals("1.8") ? 1.8 : 0.0, 0.0001);
        assertEquals(Double.valueOf(72.0), m.embedded.exif.numbers.get("xResolution"));
        assertEquals(31.2304, m.embedded.exif.gpsNumbers.get("lat"), 1e-9);
        String out = m.format();
        assertNotNull(out);
        assertTrue(out, out.contains("\"xResolution\":72"));
        assertTrue(out, out.contains("\"lat\":31.2304"));
    }

    @Test public void extremeStringsSurviveRoundTrip() throws Exception {
        MetaV2 m = parseOk("v2_extreme.json");
        String expected = vecText("v2_extreme.json");
        assertEquals(expected, m.format());
        assertEquals("相册 🐱", m.gallery.albumName);
        assertTrue(m.gallery.description.contains("\n"));
        assertTrue(m.gallery.description.codePointAt(m.gallery.description.length() - 1) == 'z');
        assertEquals("2024-05-01 12:34:56", m.takenLocal);
    }

    @Test public void sizeBoundaryIsExact() throws Exception {
        assertEquals(32768, vec("v2_size_32768.json").length);
        assertEquals(32769, vec("v2_size_32769.json").length);
        MetaV2 m = parseOk("v2_size_32768.json");
        assertEquals(123L, m.length);
        assertRejected("v2_size_32769.json", MetaV2.Status.INVALID_SIZE);
        MetaV2 late = parseOk("v2_schema_late_padded.json");
        assertEquals(123L, late.length);
        assertEquals(32768, vec("v2_schema_late_padded.json").length);
    }

    @Test public void badVectorsAreRejected() throws Exception {
        assertRejected("v2_bad_json.json", MetaV2.Status.INVALID_JSON);
        assertRejected("v2_bad_schema.json", MetaV2.Status.UNKNOWN_SCHEMA);
        assertRejected("v2_bad_length_negative.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_sha256.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_orientation.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_gps_lat.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_kind.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_taken_range.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_length_large.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_exif_make_5000.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_raw_numbers.json", MetaV2.Status.INVALID_FIELD);
        assertRejected("v2_bad_offset.json", MetaV2.Status.INVALID_FIELD);
    }

    @Test public void badVectorNeverRestoresIntoFile() throws Exception {
        // The restore-level classifier must not silently apply any bad vector.
        java.io.File dir = java.nio.file.Files.createTempDirectory("meta-vec").toFile();
        java.io.File f = new java.io.File(dir, "photo 2024-01-01.jpg");
        byte[] payload = new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9 };
        java.nio.file.Files.write(f.toPath(), payload);
        long before = f.lastModified();
        for (String name : new String[] { "v2_bad_json.json", "v2_bad_schema.json", "v2_bad_gps_lat.json",
                "v2_bad_sha256.json", "v2_size_32769.json" }) {
            MetaRestore.FileOutcome o = MetaRestore.applyBytes(f, f.getName(), payload.length,
                    "a".repeat(64), vec(name), null, 0L, java.util.TimeZone.getTimeZone("UTC"), true, true);
            assertFalse(name + " must not be ok", "ok".equals(o.status));
            assertEquals(name + " mtime untouched", before, f.lastModified());
            assertEquals(name + " bytes untouched", payload.length, f.length());
        }
        assertTrue(dir.delete() || true);
    }

    @Test public void nonAsciiPathsArePathVectorsNotJson() throws Exception {
        String text = vecText("nonascii_paths.json");
        assertTrue(text.contains("DCIM/相机/照片 2024-01-01.jpg"));
        assertTrue(text.contains("Pictures/相册A/猫🐱.mp4"));
        String root = "/dav/root";
        String p1 = RemoteMeta.metaPathFor(root, root + "/DCIM/相机/照片 2024-01-01.jpg");
        assertEquals("/dav/root/.mgs-meta/DCIM/相机/照片 2024-01-01.jpg.mgs-meta.json", p1);
        String p2 = RemoteMeta.metaPathFor(root, root + "/Pictures/相册A/猫🐱.mp4");
        assertEquals("/dav/root/.mgs-meta/Pictures/相册A/猫🐱.mp4.mgs-meta.json", p2);
        assertEquals("DCIM/相机/照片 2024-01-01.jpg", MetaSidecar.relOf(root, root + "/DCIM/相机/照片 2024-01-01.jpg"));
    }

    @Test public void pathHelperMatchesRootCaseInsensitively() {
        assertEquals("/dav/root/.mgs-meta/DCIM/a.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor("/dav/root", "/DAV/ROOT/DCIM/a.jpg"));
        assertNull("outside root -> no rel", MetaSidecar.relOf("/dav/root", "/elsewhere/a.jpg"));
        assertEquals("/dav/root/.mgs-meta.mgs-meta.json",
                RemoteMeta.metaPathFor("/dav/root/", "/dav/root/"));
    }

    @Test public void canonicalOutputIsAlwaysLowercaseSha() {
        MetaV2 m = new MetaV2();
        m.length = 123L;
        m.sha256 = "A3F5C9E1B2D4F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F";
        m.kind = "image";
        m.generatorBackend = "java";
        m.generatorVersion = "1.0";
        m.writtenAtMs = 1704170100000L;
        String out = m.format();
        assertNotNull(out);
        assertTrue(out.contains("\"sha256\":\"a3f5c9e1"));
        assertFalse(out.contains("A3F5"));
        assertEquals("written lowercase sha parses", MetaV2.Status.OK,
                MetaV2.parse((out + " ").getBytes(StandardCharsets.UTF_8)).status);
        assertTrue(MetaV2.isSha256("A3F5C9E1B2D4F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F".repeat(1)));
        assertFalse(MetaV2.isSha256StrictLower("A3F5C9E1B2D4F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F"));
    }
}
