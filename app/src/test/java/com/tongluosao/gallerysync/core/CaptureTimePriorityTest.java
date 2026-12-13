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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 时间优先级：内嵌 → 文件名 → 旁车 → 注册表 → 未知，<b>永不回退传输时刻</b>。
 *
 * <p>这是整条修复的核心判据。每条断言都对应真机审计里的一个失败样本：
 * 截屏无 EXIF（必须走文件名）、换机后注册表为空（必须走旁车）、三方都没有（必须显式未知）。
 */
public class CaptureTimePriorityTest {

    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");

    private static TimeZone previousDefault;

    /** 内嵌 EXIF 时间按默认时区解释，钉死时区才能让 +08 的期望值在 CI(UTC) 上稳定成立。 */
    @BeforeClass public static void pinDefaultTimeZone() {
        previousDefault = TimeZone.getDefault();
        TimeZone.setDefault(SHANGHAI);
    }

    @AfterClass public static void restoreDefaultTimeZone() {
        TimeZone.setDefault(previousDefault);
    }
    /** 2024-01-02 12:34:56 +08:00。 */
    private static final long NAMED = 1704170096000L;
    /** 2021-11-02 14:01:42 +08:00（与文件名无关的一个"内容时间"）。 */
    private static final long EMBEDDED = 1635832902000L;

    @Test public void embeddedExifBeatsFilename() throws IOException {
        File jpeg = writeJpeg("Screenshot_20240102_123456.jpg", "2021:11:02 14:01:42");
        CaptureTime time = CaptureTimePriority.resolve(jpeg, jpeg.getName(), 0L, 0L, 0L, SHANGHAI);
        assertTrue(time.known());
        assertEquals(EMBEDDED, time.mtimeMs);
        assertEquals(CaptureTime.Source.EXIF, time.mtimeSource);
        assertEquals(EMBEDDED, time.takenMs);
        assertEquals(CaptureTime.Source.EXIF, time.takenSource);
    }

    @Test public void screenshotWithoutExifFallsBackToFilename() throws IOException {
        File png = write("Screenshot_20240102_123456.png", new byte[]{1, 2, 3});
        CaptureTime time = CaptureTimePriority.resolve(png, png.getName(), 0L, 0L, 0L, SHANGHAI);
        assertEquals(NAMED, time.mtimeMs);
        assertEquals(CaptureTime.Source.FILENAME, time.mtimeSource);
        assertEquals(NAMED, time.takenMs);
    }

    @Test public void sidecarIsUsedOnlyWhenContentAndNameAreSilent() {
        CaptureTime fromSidecar = CaptureTimePriority.resolve(null, "weibo_123.jpg",
                1690000000000L, 1680000000000L, 0L, SHANGHAI);
        assertEquals(1690000000000L, fromSidecar.mtimeMs);
        assertEquals(CaptureTime.Source.SIDECAR, fromSidecar.mtimeSource);
        assertEquals(1680000000000L, fromSidecar.takenMs);
        // 同一份旁车遇到能解出名字的文件就必须让位
        CaptureTime named = CaptureTimePriority.resolve(null, "Screenshot_20240102_123456.png",
                1690000000000L, 0L, 0L, SHANGHAI);
        assertEquals(CaptureTime.Source.FILENAME, named.mtimeSource);
    }

    @Test public void registryIsTheLastResortBeforeUnknown() {
        CaptureTime registry = CaptureTimePriority.resolve(null, "IMG_0001.jpg", 0L, 0L,
                1650000000000L, SHANGHAI);
        assertEquals(1650000000000L, registry.mtimeMs);
        assertEquals(CaptureTime.Source.REGISTRY, registry.mtimeSource);
        assertEquals(0L, registry.takenMs);
    }

    @Test public void nothingKnownIsExplicitlyUnknown() {
        CaptureTime unknown = CaptureTimePriority.resolve(null, "IMG_0001.jpg", 0L, 0L, 0L,
                SHANGHAI);
        assertFalse(unknown.known());
        assertEquals(0L, unknown.mtimeMs);
        assertEquals(CaptureTime.Source.UNKNOWN, unknown.mtimeSource);
        // 传输时刻（"现在"）绝不能被当成结果
        assertEquals(0L, unknown.takenMs);
    }

    @Test public void implausibleValuesAreDiscarded() {
        // 1970/0 是坏值；旁车和注册表里的 0 也不该被当成"1970 年"
        assertFalse(CaptureTimePriority.plausible(0L));
        assertFalse(CaptureTimePriority.plausible(1L));
        assertFalse(CaptureTimePriority.plausible(CaptureTimePriority.MIN_MS - 1L));
        assertFalse(CaptureTimePriority.plausible(CaptureTimePriority.MAX_MS));
        assertTrue(CaptureTimePriority.plausible(CaptureTimePriority.MIN_MS));
        CaptureTime bad = CaptureTimePriority.resolve(null, "Screenshot_19700101_000000.png",
                0L, 0L, 0L, SHANGHAI);
        assertFalse(bad.known());
    }

    // ------------------------------------------------------------------ 最小 JPEG

    private File write(String name, byte[] bytes) throws IOException {
        File file = new File(temporaryFolder.getRoot(), name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }

    private File writeJpeg(String name, String date) throws IOException {
        byte[] dateBytes = (date + "\0").getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream tiff = new ByteArrayOutputStream();
        tiff.write('I');
        tiff.write('I');
        writeU16(tiff, 42);
        writeU32(tiff, 8);
        // IFD0：1 个 entry（0x8769 → Exif IFD）
        writeU16(tiff, 1);
        writeU16(tiff, 0x8769);
        writeU16(tiff, 4);
        writeU32(tiff, 1);
        writeU32(tiff, 26);
        writeU32(tiff, 0);
        // Exif IFD：1 个 entry（0x9003 → 日期串，偏移 44）
        writeU16(tiff, 1);
        writeU16(tiff, 0x9003);
        writeU16(tiff, 2);
        writeU32(tiff, dateBytes.length);
        writeU32(tiff, 44);
        writeU32(tiff, 0);
        tiff.write(dateBytes, 0, dateBytes.length);
        byte[] tiffBytes = tiff.toByteArray();
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        jpeg.write(0xFF);
        jpeg.write(0xD8);
        jpeg.write(0xFF);
        jpeg.write(0xE1);
        int app1 = 2 + 6 + tiffBytes.length;
        jpeg.write((app1 >> 8) & 0xFF);
        jpeg.write(app1 & 0xFF);
        jpeg.write("Exif\0\0".getBytes(StandardCharsets.US_ASCII), 0, 6);
        jpeg.write(tiffBytes, 0, tiffBytes.length);
        jpeg.write(0xFF);
        jpeg.write(0xDA);
        jpeg.write(0);
        jpeg.write(2);
        return write(name, jpeg.toByteArray());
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
