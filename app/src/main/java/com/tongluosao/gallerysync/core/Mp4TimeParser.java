package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 从 MP4/MOV 的 mvhd 盒子里读出视频的创建时间。
 *
 * <p>为什么视频单独一条：视频没有 EXIF，相册行的时间历史上完全来自云端数据库里的
 * mixedDateTime；一旦那一行是"下载时新建"的，视频就会被归到下载当天。容器里的
 * mvhd.creation_time 是唯一内嵌的原始线索（真机样本 2021-11-02 14:01:42Z 与文件名完全吻合）。
 *
 * <p>MP4 的时间基准是 <b>1904-01-01 UTC</b>（与 QuickTime 一致），换算成 Unix 毫秒要减
 * 2082844800 秒。解出来的时间超出 2000..2100 时返回 0：不少编码器写 0 或写坏值，
 * 那不能当成"1970 年拍的"。
 *
 * <p>只读盒子头、按 size 跳着走，不解码任何媒体数据；整个文件超过 MAX_SCAN_BYTES
 * 仍没遇到 moov（例如流式录制的 moov 在文件尾部之外）时放弃。
 */
public final class Mp4TimeParser {

    /** 1904-01-01 到 1970-01-01 的秒数。 */
    private static final long EPOCH_1904_TO_1970_SECONDS = 2082844800L;

    /** 扫描上限：moov 一般在头部；尾部 moov 也通常在前 64MB 内。 */
    private static final long MAX_SCAN_BYTES = 64L * 1024L * 1024L;

    private Mp4TimeParser() {
    }

    /** @return 毫秒时间戳；没有 mvhd、时间不可信时返回 0 */
    public static long readCreationMs(File file) {
        if (file == null || !file.isFile() || file.length() < 16L) {
            return 0L;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long limit = Math.min(length, MAX_SCAN_BYTES);
            long pos = 0L;
            while (pos + 8L <= limit) {
                raf.seek(pos);
                long size = raf.readInt() & 0xFFFFFFFFL;
                byte[] typeBytes = new byte[4];
                raf.readFully(typeBytes);
                String type = new String(typeBytes, StandardCharsets.ISO_8859_1);
                long header = 8L;
                if (size == 1L) {
                    // 64 位 largesize
                    if (pos + 16L > limit) {
                        return 0L;
                    }
                    size = raf.readLong();
                    header = 16L;
                } else if (size == 0L) {
                    size = length - pos;
                }
                if (size < header) {
                    return 0L;
                }
                if ("moov".equals(type)) {
                    return readMoov(raf, pos + header, Math.min(pos + size, limit));
                }
                pos += size;
            }
            return 0L;
        } catch (IOException | RuntimeException e) {
            return 0L;
        }
    }

    /** 在 moov 里找 mvhd；end 是 moov 的结束位置（不含）。 */
    private static long readMoov(RandomAccessFile raf, long start, long end) throws IOException {
        long pos = start;
        while (pos + 8L <= end) {
            raf.seek(pos);
            long size = raf.readInt() & 0xFFFFFFFFL;
            byte[] typeBytes = new byte[4];
            raf.readFully(typeBytes);
            String type = new String(typeBytes, StandardCharsets.ISO_8859_1);
            long header = 8L;
            if (size == 1L) {
                if (pos + 16L > end) {
                    return 0L;
                }
                size = raf.readLong();
                header = 16L;
            } else if (size == 0L) {
                size = end - pos;
            }
            if (size < header || pos + size > end) {
                return 0L;
            }
            if ("mvhd".equals(type)) {
                return readMvhd(raf, pos + header, pos + size);
            }
            pos += size;
        }
        return 0L;
    }

    private static long readMvhd(RandomAccessFile raf, long start, long end) throws IOException {
        raf.seek(start);
        int version = raf.readUnsignedByte();
        raf.skipBytes(3); // flags
        long createdSeconds;
        if (version == 1) {
            if (start + 12L > end) {
                return 0L;
            }
            createdSeconds = raf.readLong();
        } else {
            if (start + 8L > end) {
                return 0L;
            }
            createdSeconds = raf.readInt() & 0xFFFFFFFFL;
        }
        long epochSeconds = createdSeconds - EPOCH_1904_TO_1970_SECONDS;
        long ms = epochSeconds * 1000L;
        return CaptureTimePriority.plausible(ms) ? ms : 0L;
    }
}
