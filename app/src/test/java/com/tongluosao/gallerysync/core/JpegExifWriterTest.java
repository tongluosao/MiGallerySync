package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression for the EXIF restore writer: sub-IFDs written into a JPEG that had no
 * EXIF (or no ExifIFD/GPS pointer) must be linked from IFD0, the APP1 length must
 * match the segment, and existing tags must survive a second write.
 */
public class JpegExifWriterTest {

    private static byte[] minimalJpeg() {
        return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
    }

    @Test public void writerLinksSubIfdsAndWritesCorrectApp1Length() throws Exception {
        File dir = Files.createTempDirectory("exifw").toFile();
        File f = new File(dir, "a.jpg");
        Files.write(f.toPath(), minimalJpeg());
        MetaV2.Exif exif = new MetaV2.Exif();
        exif.strings.put("make", "TestMake");
        exif.strings.put("dateTimeOriginal", "2024:05:01 12:34:56");
        exif.strings.put("offsetTimeOriginal", "+09:00");
        exif.ints.put("iso", 100);
        exif.gpsNumbers.put("lat", 31.2304);
        exif.gpsNumbers.put("lon", 121.4737);
        assertEquals(JpegExifWriter.APPLIED, new JpegExifWriter().write(f, exif));

        byte[] data = Files.readAllBytes(f.toPath());
        JpegExif.ReadResult parsed = JpegExif.parse(data);
        assertTrue(parsed.isJpeg);
        assertTrue("APP1 must parse as EXIF", parsed.hasExif && parsed.valid);
        assertEquals(0xFF, data[parsed.app1Offset] & 0xFF);
        assertEquals(0xE1, data[parsed.app1Offset + 1] & 0xFF);
        int declared = ((data[parsed.app1Offset + 2] & 0xFF) << 8)
                | (data[parsed.app1Offset + 3] & 0xFF);
        assertEquals("APP1 length counts itself and the segment only",
                parsed.app1End - parsed.app1Offset - 2, declared);
        assertEquals("EOI follows the APP1 segment", 0xFF, data[parsed.app1End] & 0xFF);
        assertEquals(0xD9, data[parsed.app1End + 1] & 0xFF);

        JpegExif.Header h = JpegExif.read(data);
        assertNotNull(h);
        assertEquals("TestMake", h.tags.strings.get("make"));
        assertEquals("2024:05:01 12:34:56", h.tags.strings.get("dateTimeOriginal"));
        assertEquals("+09:00", h.tags.strings.get("offsetTimeOriginal"));
        assertEquals(Integer.valueOf(100), h.tags.ints.get("iso"));
        assertEquals(31.2304, h.tags.gpsNumbers.get("lat"), 1e-4);
        assertEquals(121.4737, h.tags.gpsNumbers.get("lon"), 1e-4);

        // The sidecar builder sees the EXIF written by the restore writer.
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            String sha = MetaV2.sha256Of(f);
            MetaV2 meta = MetaSidecarBuilder.buildForUpload(f, sha, f.length(),
                    1704170096000L, null, "java", "1.0", 1800000000000L);
            assertNotNull(meta);
            assertEquals("exif", meta.takenSource);
            assertEquals(1714534496000L, meta.takenMs);
            assertEquals(Integer.valueOf(540), meta.tzOffsetMinutes);
        } finally {
            TimeZone.setDefault(saved);
        }

        // A second write keeps the existing sub-IFD tags and adds an IFD0 tag.
        MetaV2.Exif second = new MetaV2.Exif();
        second.strings.put("software", "GallerySync");
        assertEquals(JpegExifWriter.APPLIED, new JpegExifWriter().write(f, second));
        JpegExif.Header h2 = JpegExif.read(Files.readAllBytes(f.toPath()));
        assertNotNull(h2);
        assertEquals("GallerySync", h2.tags.strings.get("software"));
        assertEquals("2024:05:01 12:34:56", h2.tags.strings.get("dateTimeOriginal"));
        assertEquals("+09:00", h2.tags.strings.get("offsetTimeOriginal"));
        assertEquals(31.2304, h2.tags.gpsNumbers.get("lat"), 1e-4);
    }
}
