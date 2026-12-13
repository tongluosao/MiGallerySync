package com.tongluosao.gallerysync.core;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * JPEG EXIF 日期解析：照片时间的第一优先级。
 *
 * <p>用构造出来的最小 JPEG（SOI + APP1/Exif + 一个 IFD）钉住三条分支：
 * {@code DateTimeOriginal(0x9003)} 在 Exif IFD 里、{@code DateTime(0x0132)} 在 IFD0 里、
 * 以及"段坏了/日期非法 → 0"。不用 androidx.exifinterface，因为 JVM 单测里没有 Android 运行时。
 */
public class ExifDateParserTest {

    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");

    private static TimeZone previousDefault;

    /** readTakenMs(File) 按设备默认时区解释 EXIF 墙上时间，这里把默认时区钉死，避免 CI(UTC) 与本地(+08) 结果不同。 */
    @BeforeClass public static void pinDefaultTimeZone() {
        previousDefault = TimeZone.getDefault();
        TimeZone.setDefault(SHANGHAI);
    }

    @AfterClass public static void restoreDefaultTimeZone() {
        TimeZone.setDefault(previousDefault);
    }

    /** 2024-01-02 12:34:56 +08:00。 */
    private static final long EXPECTED = 1704170096000L;

    @Test public void dateTimeOriginalInTheExifIfdWins() throws IOException {
        File jpeg = write("original.jpg",
                jpegWithDate(0x9003, true, "2024:01:02 12:34:56"));
        assertEquals(EXPECTED, ExifDateParser.readTakenMs(jpeg));
    }

    @Test public void dateTimeInIfd0IsUsedAsFallback() throws IOException {
        File jpeg = write("ifd0.jpg", jpegWithDate(0x0132, false, "2024:01:02 12:34:56"));
        assertEquals(EXPECTED, ExifDateParser.readTakenMs(jpeg));
    }

    @Test public void brokenOrMissingExifYieldsZero() throws IOException {
        // 没有 APP1 的 JPEG：只有 SOI + SOS
        byte[] plain = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA, 0x00, 0x02};
        assertEquals(0L, ExifDateParser.readTakenMs(write("plain.jpg", plain)));
        // 头被截断
        assertEquals(0L, ExifDateParser.readTakenMs(write("short.jpg", new byte[]{1, 2, 3})));
        assertEquals(0L, ExifDateParser.readTakenMs(null));
    }

    @Test public void impossibleDatesAreRejected() {
        assertEquals(0L, ExifDateParser.parse("2024:02:30 12:00:00", SHANGHAI));
        assertEquals(0L, ExifDateParser.parse("2024:13:01 12:00:00", SHANGHAI));
        assertEquals(0L, ExifDateParser.parse("not a date", SHANGHAI));
        assertEquals(0L, ExifDateParser.parse(null, SHANGHAI));
    }

    @Test public void parseAcceptsDashSeparatorsToo() {
        assertEquals(ExifDateParser.parse("2024:01:02 12:34:56", SHANGHAI),
                ExifDateParser.parse("2024-01-02 12:34:56", SHANGHAI));
        assertTrue(ExifDateParser.parse("2024:01:02 00:00:00", SHANGHAI) > 0L);
    }

    // ------------------------------------------------------------------ 构造最小 JPEG

    private File write(String name, byte[] bytes) throws IOException {
        File file = new File(temporaryFolder.getRoot(), name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }

    /**
     * @param tag     0x9003（Exif IFD）或 0x0132（IFD0）
     * @param inExifIfd true 时把日期放在 Exif 子 IFD，并由 IFD0 的 0x8769 指过去
     */
    private static byte[] jpegWithDate(int tag, boolean inExifIfd, String date) {
        byte[] dateBytes = (date + "\0").getBytes(StandardCharsets.US_ASCII);

        ByteArrayOutputStream tiff = new ByteArrayOutputStream();
        // TIFF 头：little endian + 42 + IFD0 偏移 8
        tiff.write('I');
        tiff.write('I');
        writeU16(tiff, 42);
        writeU32(tiff, 8);

        int ifd0Offset = 8;
        int ifd0Size = 2 + 12 + 4;
        int exifIfdOffset = ifd0Offset + ifd0Size;
        int exifIfdSize = 2 + (inExifIfd ? 12 : 0) + 4;
        int dateOffset = exifIfdOffset + exifIfdSize;

        // IFD0
        writeU16(tiff, inExifIfd ? 1 : 1);
        if (inExifIfd) {
            // 0x8769 指向 Exif 子 IFD
            writeU16(tiff, 0x8769);
            writeU16(tiff, 4);
            writeU32(tiff, 1);
            writeU32(tiff, exifIfdOffset);
        } else {
            writeAsciiEntry(tiff, 0x0132, dateBytes.length, dateOffset);
        }
        writeU32(tiff, 0);

        // Exif 子 IFD
        writeU16(tiff, inExifIfd ? 1 : 0);
        if (inExifIfd) {
            writeAsciiEntry(tiff, tag, dateBytes.length, dateOffset);
        }
        writeU32(tiff, 0);

        tiff.write(dateBytes, 0, dateBytes.length);

        byte[] tiffBytes = tiff.toByteArray();
        int app1Length = 2 + 6 + tiffBytes.length;
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        jpeg.write(0xFF);
        jpeg.write(0xD8);
        jpeg.write(0xFF);
        jpeg.write(0xE1);
        jpeg.write((app1Length >> 8) & 0xFF);
        jpeg.write(app1Length & 0xFF);
        jpeg.write('E');
        jpeg.write('x');
        jpeg.write('i');
        jpeg.write('f');
        jpeg.write(0);
        jpeg.write(0);
        jpeg.write(tiffBytes, 0, tiffBytes.length);
        jpeg.write(0xFF);
        jpeg.write(0xDA);
        jpeg.write(0);
        jpeg.write(2);
        return jpeg.toByteArray();
    }

    private static void writeAsciiEntry(ByteArrayOutputStream out, int tag, int count, int offset) {
        writeU16(out, tag);
        writeU16(out, 2);
        writeU32(out, count);
        writeU32(out, offset);
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write((value >> 16) & 0xFF);
        out.write((value >> 24) & 0xFF);
    }
}
