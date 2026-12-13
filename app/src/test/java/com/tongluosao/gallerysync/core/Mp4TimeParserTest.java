package com.tongluosao.gallerysync.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Instant;

import static org.junit.Assert.assertEquals;

/**
 * MP4 mvhd 时间解析：视频唯一的内嵌时间线索（视频没有 EXIF）。
 *
 * <p>真机样本 {@code mvhd=2021-11-02 14:01:42Z} 与文件名完全吻合，说明这个字段可信；
 * 但编码器写 0/坏值时必须返回 0，不能当成"1970 年拍的"。
 */
public class Mp4TimeParserTest {

    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static final long EPOCH_1904_TO_1970_SECONDS = 2082844800L;

    @Test public void versionZeroCreationTimeIsConvertedFrom1904() throws IOException {
        long unixSeconds = Instant.parse("2021-11-02T14:01:42Z").getEpochSecond();
        File mp4 = write("VID_20211102_140142.mp4",
                mp4(unixSeconds + EPOCH_1904_TO_1970_SECONDS, 0, false));
        assertEquals(unixSeconds * 1000L, Mp4TimeParser.readCreationMs(mp4));
    }

    @Test public void versionOneUsesSixtyFourBitCreationTime() throws IOException {
        long unixSeconds = Instant.parse("2023-05-06T07:08:09Z").getEpochSecond();
        File mp4 = write("v1.mp4", mp4(unixSeconds + EPOCH_1904_TO_1970_SECONDS, 1, true));
        assertEquals(unixSeconds * 1000L, Mp4TimeParser.readCreationMs(mp4));
    }

    @Test public void zeroOrImplausibleCreationTimeIsRejected() throws IOException {
        assertEquals(0L, Mp4TimeParser.readCreationMs(write("zero.mp4", mp4(0L, 0, false))));
        // 1904 基准下 1980 年：早于窗口 → 0
        long old = Instant.parse("1980-01-01T00:00:00Z").getEpochSecond()
                + EPOCH_1904_TO_1970_SECONDS;
        assertEquals(0L, Mp4TimeParser.readCreationMs(write("old.mp4", mp4(old, 0, false))));
    }

    @Test public void missingMoovOrBrokenFileYieldsZero() throws IOException {
        ByteArrayOutputStream ftypOnly = new ByteArrayOutputStream();
        writeBox(ftypOnly, "ftyp", new byte[8]);
        assertEquals(0L, Mp4TimeParser.readCreationMs(write("no-moov.mp4", ftypOnly.toByteArray())));
        assertEquals(0L, Mp4TimeParser.readCreationMs(write("tiny.mp4", new byte[]{0, 0, 0, 8})));
        assertEquals(0L, Mp4TimeParser.readCreationMs(null));
    }

    // ------------------------------------------------------------------ 构造最小 MP4

    /**
     * @param creationSeconds 1904 基准的秒数
     * @param version 0 或 1
     * @param moovAfterMdat 是否把 moov 放到文件尾部（真实录制常见的布局）
     */
    private static byte[] mp4(long creationSeconds, int version, boolean moovAfterMdat) {
        ByteArrayOutputStream mvhdContent = new ByteArrayOutputStream();
        mvhdContent.write(version);
        mvhdContent.write(0);
        mvhdContent.write(0);
        mvhdContent.write(0);
        if (version == 1) {
            writeLong(mvhdContent, creationSeconds);
            writeLong(mvhdContent, creationSeconds);
        } else {
            writeInt(mvhdContent, (int) creationSeconds);
            writeInt(mvhdContent, (int) creationSeconds);
        }
        // 后面补一点 duration 等字段，让它更像真的 mvhd
        writeInt(mvhdContent, 1000);
        ByteArrayOutputStream mvhd = new ByteArrayOutputStream();
        writeBox(mvhd, "mvhd", mvhdContent.toByteArray());
        ByteArrayOutputStream moov = new ByteArrayOutputStream();
        writeBox(moov, "moov", mvhd.toByteArray());
        ByteArrayOutputStream mdat = new ByteArrayOutputStream();
        writeBox(mdat, "mdat", new byte[]{1, 2, 3, 4});
        ByteArrayOutputStream ftyp = new ByteArrayOutputStream();
        writeBox(ftyp, "ftyp", "isom".getBytes());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ftyp.toByteArray(), 0, ftyp.size());
        if (moovAfterMdat) {
            out.write(mdat.toByteArray(), 0, mdat.size());
        }
        out.write(moov.toByteArray(), 0, moov.size());
        return out.toByteArray();
    }

    private static void writeBox(ByteArrayOutputStream out, String type, byte[] content) {
        writeInt(out, content.length + 8);
        out.write(type.getBytes(), 0, 4);
        out.write(content, 0, content.length);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeLong(ByteArrayOutputStream out, long value) {
        writeInt(out, (int) (value >>> 32));
        writeInt(out, (int) value);
    }

    private File write(String name, byte[] bytes) throws IOException {
        File file = new File(temporaryFolder.getRoot(), name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }
}
