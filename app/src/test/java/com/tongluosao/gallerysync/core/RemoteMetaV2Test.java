package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * mgs-meta/2 schema codec + v1 compatibility (spec 4/5/13).
 */
public class RemoteMetaV2Test {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertSingleLineJson(String json) {
        assertTrue(json.endsWith(String.valueOf((char) 0x0A)));
        assertEquals(json.indexOf(0x0A), json.length() - 1);
    }

    private static MetaV2 minimalV2() {
        MetaV2 m = new MetaV2();
        m.length = 123L;
        m.sha256 = SHA;
        m.kind = "image";
        m.mtimeMs = 1704170096000L;
        m.mtimeSource = "fs";
        m.generatorBackend = "java";
        m.generatorVersion = "1.0";
        m.writtenAtMs = 1704170100000L;
        return m;
    }

    @Test public void v2MinimalRoundTripAndFieldOrder() {
        MetaV2 m = minimalV2();
        String json = m.format();
        assertNotNull(json);
        assertSingleLineJson(json);
        int schema = json.indexOf("\"schema\"");
        int length = json.indexOf("\"length\"");
        int sha = json.indexOf("\"sha256\"");
        int kind = json.indexOf("\"kind\"");
        int mtime = json.indexOf("\"mtimeMs\"");
        int generator = json.indexOf("\"generator\"");
        int written = json.indexOf("\"writtenAtMs\"");
        assertTrue(schema == 1 && schema < length && length < sha && sha < kind
                && kind < mtime && mtime < generator && generator < written);
        assertTrue(json.contains("\"mtimeMs\":\"1704170096000\""));
        assertTrue(json.contains("\"writtenAtMs\":\"1704170100000\""));

        MetaV2.Envelope env = MetaV2.parse(utf8(json));
        assertTrue(env.ok());
        assertEquals(MetaV2.SCHEMA, env.meta.schema);
        assertEquals(123L, env.meta.length);
        assertEquals(SHA, env.meta.sha256);
        assertEquals("image", env.meta.kind);
        assertEquals(1704170096000L, env.meta.mtimeMs);
        assertEquals("fs", env.meta.mtimeSource);
        assertEquals(1704170100000L, env.meta.writtenAtMs);
        assertTrue(env.meta.bindsTo(123L, SHA));
        assertFalse(env.meta.bindsTo(124L, SHA));
        assertFalse(env.meta.bindsTo(123L, SHA.replace('0', '1')));
    }

    @Test public void v2FullImageRoundTrip() {
        MetaV2 m = minimalV2();
        m.takenMs = 1704170096000L;
        m.takenSource = "exif";
        m.takenLocal = "2024-01-02 12:34:56";
        m.tzOffsetMinutes = 480;
        MetaV2.Media media = new MetaV2.Media();
        media.width = 4032;
        media.height = 3024;
        media.orientation = 6;
        media.format = "jpeg";
        media.video = false;
        m.media = media;
        MetaV2.Embedded emb = new MetaV2.Embedded();
        MetaV2.Exif exif = new MetaV2.Exif();
        exif.strings.put("make", "Xiaomi");
        exif.strings.put("model", "14 Pro");
        exif.strings.put("dateTimeOriginal", "2024:01:02 12:34:56");
        exif.ints.put("iso", 100);
        exif.strings.put("fNumber", "1.8");
        exif.gpsNumbers.put("lat", 31.25);
        exif.gpsNumbers.put("lon", 121.5);
        exif.gpsStrings.put("latRef", "N");
        exif.gpsStrings.put("lonRef", "E");
        emb.exif = exif;
        emb.xmpPresent = true;
        emb.xmpSha256 = SHA;
        emb.iccPresent = true;
        emb.iccSha256 = SHA;
        emb.iccProfile = "sRGB";
        m.embedded = emb;
        MetaV2.Gallery g = new MetaV2.Gallery();
        g.mediaId = 42L;
        g.serverId = "srv-1";
        g.albumId = 7L;
        g.albumName = "Camera";
        g.description = "hello \"quoted\" \\ and " + (char) 10 + " newline";
        g.isFavorite = true;
        g.dateTakenMs = 1704170096000L;
        g.mixedDateTimeMs = 1704170096000L;
        g.width = 4032;
        g.height = 3024;
        m.gallery = g;
        String json = m.format();
        assertNotNull(json);
        assertSingleLineJson(json);
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> pmap = (java.util.Map<String, Object>) JsonStrict.parse(json);
            MetaV2.fromMapForTest(pmap);
        } catch (Throwable e) {
            throw new AssertionError("fromMap bad: " + e);
        }
        MetaV2.Envelope env = MetaV2.parse(utf8(json));
        assertTrue(env.status + "/" + env.reason + " json=" + json, env.ok());
        MetaV2 p = env.meta;
        assertEquals(480, (int) p.tzOffsetMinutes);
        assertEquals("2024-01-02 12:34:56", p.takenLocal);
        assertEquals(4032, (int) p.media.width);
        assertEquals(6, (int) p.media.orientation);
        assertEquals("Xiaomi", p.embedded.exif.strings.get("make"));
        assertEquals(100, (int) p.embedded.exif.ints.get("iso"));
        // spec 4.4: fNumber is a whitelisted exif string ("1.8" / "f/1.8" style)
        assertNotNull(p.embedded.exif.strings.get("fNumber"));
        assertEquals(31.25, p.embedded.exif.gpsNumbers.get("lat"), 0.0001);
        assertTrue(p.embedded.xmpPresent);
        assertEquals("sRGB", p.embedded.iccProfile);
        assertEquals(42L, (long) p.gallery.mediaId);
        assertEquals(g.description, p.gallery.description);
        assertTrue(p.gallery.isFavorite);

        MetaV2 m2 = minimalV2();
        m2.kind = "video";
        m2.media = new MetaV2.Media();
        m2.media.format = "mp4";
        m2.media.video = true;
        m2.media.durationMs = 5000L;
        m2.embedded = new MetaV2.Embedded();
        m2.embedded.exif = new MetaV2.Exif();
        String comment = "album " + (char) 0x76F8 + (char) 0x518C;
        m2.embedded.exif.strings.put("userComment", comment);
        MetaV2.Envelope e2 = MetaV2.parse(utf8(m2.format()));
        assertTrue(e2.ok());
        assertEquals(comment, e2.meta.embedded.exif.strings.get("userComment"));
    }

    @Test public void v1TimeOnlyIsReadableAsLegacy() {
        String v1 = "{\"schema\":\"mgs-meta/1\",\"length\":123,\"sha256\":\"" + SHA
                + "\",\"mtimeMs\":1699000000000,\"mtimeSource\":\"filename\","
                + "\"takenMs\":1699000000000,\"takenSource\":\"filename\","
                + "\"tzOffsetMinutes\":480,\"video\":false}"
                + (char) 10;
        MetaV2.Envelope env = MetaV2.parse(utf8(v1));
        assertTrue(env.ok());
        assertEquals(MetaV2.SCHEMA_V1, env.meta.schema);
        assertEquals(123L, env.meta.length);
        assertEquals(SHA, env.meta.sha256);
        assertEquals(1699000000000L, env.meta.mtimeMs);
        assertEquals(1699000000000L, env.meta.takenMs);
        assertEquals(480, (int) env.meta.tzOffsetMinutes);
        assertEquals("image", env.meta.kind);
        String noSha = "{\"schema\":\"mgs-meta/1\",\"length\":123,\"takenMs\":1699000000000,"
                + "\"takenSource\":\"filename\",\"video\":true}";
        MetaV2.Envelope e2 = MetaV2.parse(utf8(noSha));
        assertTrue(e2.ok());
        assertEquals("video", e2.meta.kind);
        assertNull(e2.meta.sha256);
        MetaV2 local = minimalV2();
        MetaV2 merged = MetaRestore.mergeV1Baseline(e2.meta, local);
        assertEquals(MetaV2.SCHEMA, merged.schema);
        assertEquals("mgs-meta/1", merged.previousSchema);
        assertEquals(1699000000000L, merged.takenMs);
        assertEquals(SHA, merged.sha256);
        assertNull("v1 without tz must not gain tz", merged.tzOffsetMinutes);
        assertNull("v1 without tz must not gain takenLocal", merged.takenLocal);
        assertNotNull(merged.format());
    }

    private static String v2With(String extra) {
        return "{\"schema\":\"mgs-meta/2\",\"length\":1,\"sha256\":\"" + SHA
                + "\",\"kind\":\"image\"" + extra
                + ",\"generator\":{\"backend\":\"java\",\"version\":\"1\"},"
                + "\"writtenAtMs\":\"1704170100000\"}";
    }

    @Test public void badInputsAreRejected() {
        assertEquals(MetaV2.Status.MISSING, MetaV2.parse(null).status);
        assertEquals(MetaV2.Status.MISSING, MetaV2.parse(new byte[0]).status);
        assertEquals(MetaV2.Status.INVALID_JSON, MetaV2.parse(utf8("not json")).status);
        assertEquals(MetaV2.Status.INVALID_JSON, MetaV2.parse(utf8("{\"schema\":\"mgs-meta/2\"} trailing")).status);
        assertEquals(MetaV2.Status.INVALID_JSON, MetaV2.parse(utf8("[1,2,3]")).status);
        assertEquals(MetaV2.Status.UNKNOWN_SCHEMA, MetaV2.parse(utf8("{\"schema\":\"mgs-meta/9\"}")).status);
        assertFalse(MetaV2.parse(utf8("{\"schema\":\"mgs-meta/2\",\"length\":-1,\"sha256\":\"" + SHA
                + "\",\"kind\":\"image\",\"generator\":{\"backend\":\"java\",\"version\":\"1\"},"
                + "\"writtenAtMs\":\"1704170100000\"}")).ok());
        assertFalse(MetaV2.parse(utf8("{\"schema\":\"mgs-meta/2\",\"length\":1,\"sha256\":\"abc\","
                + "\"kind\":\"image\",\"generator\":{\"backend\":\"java\",\"version\":\"1\"},"
                + "\"writtenAtMs\":\"1704170100000\"}")).ok());
        assertFalse(MetaV2.parse(utf8("{\"schema\":\"mgs-meta/2\",\"length\":1,\"sha256\":\"" + SHA
                + "\",\"kind\":\"audio\",\"generator\":{\"backend\":\"java\",\"version\":\"1\"},"
                + "\"writtenAtMs\":\"1704170100000\"}")).ok());
        assertFalse(MetaV2.parse(utf8(v2With(",\"mtimeMs\":\"1\",\"mtimeSource\":\"fs\""))).ok());
        assertFalse(MetaV2.parse(utf8(v2With(",\"mtimeMs\":\"1704170096000\",\"mtimeSource\":\"server\""))).ok());
        assertFalse(MetaV2.parse(utf8(v2With(",\"media\":{\"orientation\":9}"))).ok());
        assertFalse(MetaV2.parse(utf8(v2With(",\"embedded\":{\"exif\":{\"gps\":{\"lat\":91}}}"))).ok());
        byte[] huge = new byte[MetaV2.MAX_BYTES + 1];
        java.util.Arrays.fill(huge, (byte) ' ');
        assertEquals(MetaV2.Status.INVALID_SIZE, MetaV2.parse(huge).status);
    }

    @Test public void duplicateKeyFirstWinsAndNumericStringsAccepted() {
        String dup = "{\"schema\":\"mgs-meta/2\",\"schema\":\"other\",\"length\":123,\"sha256\":\""
                + SHA + "\",\"kind\":\"image\",\"mtimeMs\":1704170096000,\"mtimeSource\":\"fs\","
                + "\"generator\":{\"backend\":\"java\",\"version\":\"1.0\"},"
                + "\"writtenAtMs\":1704170100000}";
        MetaV2.Envelope env = MetaV2.parse(utf8(dup));
        assertTrue(env.ok());
        assertEquals(MetaV2.SCHEMA, env.meta.schema);
        assertEquals(1704170096000L, env.meta.mtimeMs);
        assertEquals(1704170100000L, env.meta.writtenAtMs);
    }

    @Test public void fileDigestHelper() throws Exception {
        File tmp = File.createTempFile("meta-v2-", ".json");
        tmp.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(utf8(minimalV2().format()));
        }
        String digest = MetaV2.sha256Of(tmp);
        assertNotNull(digest);
        assertEquals(64, digest.length());
    }
}
