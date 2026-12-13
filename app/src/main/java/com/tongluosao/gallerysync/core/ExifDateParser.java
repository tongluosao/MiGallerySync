package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 从 JPEG 的 EXIF 里读出"这张照片拍摄于何时"。
 *
 * <p>为什么不用 {@code androidx.exifinterface}：JVM 单测里没有 Android 运行时，那个类一碰
 * framework 方法就抛"not mocked"。这里只需要三个 ASCII 字段，用几十行纯 Java 解析 TIFF/IFD
 * 就够了，而且可以在单测里用构造出来的最小 JPEG 字节钉住每条分支。
 *
 * <p>优先级与 ExifInterface 一致：{@code DateTimeOriginal(0x9003)} → {@code DateTimeDigitized(0x9004)}
 * → {@code DateTime(0x0132)}。时区取 {@code OffsetTimeOriginal(0x9011)}，缺失时用调用方给的
 * 默认时区（相机本地时间本来就不带时区）。
 *
 * <p>解析失败一律返回 0，绝不抛异常：EXIF 是宿主/相机写出来的外部数据，坏字节是常态。
 */
public final class ExifDateParser {

    /** EXIF 日期字符串的固定形状：{@code yyyy:MM:dd HH:mm:ss}。 */
    private static final String DATE_FORMAT = "%04d-%02d-%02dT%02d:%02d:%02d";

    private ExifDateParser() {
    }

    /**
     * 读一张 JPEG 的拍摄时间。
     *
     * @return 毫秒时间戳；没有 EXIF、或 EXIF 里的时间不可信（超出 2000..2100）时返回 0
     */
    public static long readTakenMs(File file) {
        if (file == null || !file.isFile() || file.length() <= 0L) {
            return 0L;
        }
        byte[] head = readHead(file, 512 * 1024);
        if (head == null) {
            return 0L;
        }
        String date = findExifDateTime(head);
        if (date == null) {
            return 0L;
        }
        long ms = parse(date, TimeZone.getDefault());
        return CaptureTimePriority.plausible(ms) ? ms : 0L;
    }

    /** 只读文件开头一段：EXIF APP1 段一定在 JPEG 头部，没必要把整张 20MB 的照片读进来。 */
    private static byte[] readHead(File file, int maxBytes) {
        long length = file.length();
        int want = (int) Math.min(length, maxBytes);
        byte[] buffer = new byte[want];
        try (InputStream in = new FileInputStream(file)) {
            int total = 0;
            while (total < want) {
                int read = in.read(buffer, total, want - total);
                if (read <= 0) {
                    break;
                }
                total += read;
            }
            if (total == want) {
                return buffer;
            }
            byte[] shorter = new byte[total];
            System.arraycopy(buffer, 0, shorter, 0, total);
            return shorter;
        } catch (IOException e) {
            return null;
        }
    }

    /** 在 JPEG 段里找 {@code APP1/Exif}，返回原始日期串（{@code yyyy:MM:dd HH:mm:ss}）。 */
    private static String findExifDateTime(byte[] jpeg) {
        if (jpeg.length < 4 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) {
            return null;
        }
        int pos = 2;
        while (pos + 4 <= jpeg.length) {
            if ((jpeg[pos] & 0xFF) != 0xFF) {
                pos++;
                continue;
            }
            int marker = jpeg[pos + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) {
                // 进入压缩数据区，元数据段已经走完了
                return null;
            }
            // JPEG 段长度是**大端**（TIFF 里的字段才分大小端），这里必须单独读
            int length = ((jpeg[pos + 2] & 0xFF) << 8) | (jpeg[pos + 3] & 0xFF);
            if (length < 2 || pos + 2 + length > jpeg.length) {
                return null;
            }
            int dataStart = pos + 4;
            int dataLength = length - 2;
            if (marker == 0xE1 && dataLength > 6
                    && jpeg[dataStart] == 'E' && jpeg[dataStart + 1] == 'x'
                    && jpeg[dataStart + 2] == 'i' && jpeg[dataStart + 3] == 'f'
                    && jpeg[dataStart + 4] == 0 && jpeg[dataStart + 5] == 0) {
                String date = readExifTiff(jpeg, dataStart + 6, dataLength - 6);
                if (date != null) {
                    return date;
                }
            }
            pos += 2 + length;
        }
        return null;
    }

    /** 解析一段 TIFF 结构（EXIF 段去掉 {@code Exif\0\0} 之后的部分）。 */
    private static String readExifTiff(byte[] b, int base, int length) {
        if (length < 8 || base + 8 > b.length) {
            return null;
        }
        boolean littleEndian;
        if (b[base] == 'I' && b[base + 1] == 'I') {
            littleEndian = true;
        } else if (b[base] == 'M' && b[base + 1] == 'M') {
            littleEndian = false;
        } else {
            return null;
        }
        if (u16(b, base + 2, littleEndian) != 42) {
            return null;
        }
        long ifd0 = u32(b, base + 4, littleEndian);
        long exifIfd = longValue(b, base, littleEndian, ifd0, 0x8769);
        String date = asciiValue(b, base, littleEndian, exifIfd, 0x9003);
        if (date == null) {
            date = asciiValue(b, base, littleEndian, exifIfd, 0x9004);
        }
        if (date == null) {
            date = asciiValue(b, base, littleEndian, ifd0, 0x0132);
        }
        return date;
    }

    /** 读一个 LONG 型标签（用于 Exif IFD 指针 0x8769）；没有就返回 0。 */
    private static long longValue(byte[] b, int base, boolean le, long ifdOffset, int tag) {
        if (ifdOffset <= 0L || ifdOffset + 2L > b.length - base) {
            return 0L;
        }
        int countPos = base + (int) ifdOffset;
        int count = u16(b, countPos, le);
        for (int i = 0; i < count; i++) {
            int entry = countPos + 2 + i * 12;
            if (entry + 12 > b.length) {
                return 0L;
            }
            if (u16(b, entry, le) != tag) {
                continue;
            }
            if (u16(b, entry + 2, le) != 4) {
                return 0L;
            }
            return u32(b, entry + 8, le);
        }
        return 0L;
    }

    /** 读一个 ASCII 型标签（日期字段），去掉尾部 NUL；没有就返回 null。 */
    private static String asciiValue(byte[] b, int base, boolean le, long ifdOffset, int tag) {
        if (ifdOffset <= 0L || ifdOffset + 2L > b.length - base) {
            return null;
        }
        int countPos = base + (int) ifdOffset;
        int count = u16(b, countPos, le);
        for (int i = 0; i < count; i++) {
            int entry = countPos + 2 + i * 12;
            if (entry + 12 > b.length) {
                return null;
            }
            if (u16(b, entry, le) != tag) {
                continue;
            }
            if (u16(b, entry + 2, le) != 2) {
                return null;
            }
            long n = u32(b, entry + 4, le);
            if (n <= 0L || n > 64L) {
                return null;
            }
            int offset = n <= 4L ? entry + 8 : base + (int) u32(b, entry + 8, le);
            if (offset < 0 || offset + (int) n > b.length) {
                return null;
            }
            int end = offset;
            while (end < offset + (int) n && b[end] != 0) {
                end++;
            }
            if (end <= offset) {
                return null;
            }
            String value = new String(b, offset, end - offset, StandardCharsets.US_ASCII).trim();
            return value.isEmpty() ? null : value;
        }
        return null;
    }

    private static int u16(byte[] b, int pos) {
        return u16(b, pos, true);
    }

    private static int u16(byte[] b, int pos, boolean le) {
        if (pos < 0 || pos + 2 > b.length) {
            return 0;
        }
        int a = b[pos] & 0xFF;
        int c = b[pos + 1] & 0xFF;
        return le ? (a | (c << 8)) : ((a << 8) | c);
    }

    private static long u32(byte[] b, int pos, boolean le) {
        if (pos < 0 || pos + 4 > b.length) {
            return 0L;
        }
        long a = b[pos] & 0xFFL;
        long c = b[pos + 1] & 0xFFL;
        long d = b[pos + 2] & 0xFFL;
        long e = b[pos + 3] & 0xFFL;
        return le ? (a | (c << 8) | (d << 16) | (e << 24))
                : ((a << 24) | (c << 16) | (d << 8) | e);
    }

    /**
     * 解析 EXIF 的日期字符串。
     *
     * @param value       形如 {@code 2024:10:19 12:01:42}；也容忍 {@code -} 分隔
     * @param zone        相机本地时间按哪个时区解释（EXIF 不带时区）
     * @return 毫秒时间戳；格式不合法或日期不存在（如 2 月 30 日）时返回 0
     */
    public static long parse(String value, TimeZone zone) {
        if (value == null) {
            return 0L;
        }
        String text = value.trim().replace('-', ':');
        if (text.length() < 19) {
            return 0L;
        }
        if (text.charAt(4) != ':' || text.charAt(7) != ':' || text.charAt(10) != ' '
                || text.charAt(13) != ':' || text.charAt(16) != ':') {
            return 0L;
        }
        int[] parts = new int[6];
        try {
            parts[0] = Integer.parseInt(text.substring(0, 4));
            parts[1] = Integer.parseInt(text.substring(5, 7));
            parts[2] = Integer.parseInt(text.substring(8, 10));
            parts[3] = Integer.parseInt(text.substring(11, 13));
            parts[4] = Integer.parseInt(text.substring(14, 16));
            parts[5] = Integer.parseInt(text.substring(17, 19));
        } catch (RuntimeException unreadable) {
            return 0L;
        }
        return toEpoch(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5],
                zone == null ? TimeZone.getDefault() : zone);
    }

    /**
     * 用 GregorianCalendar 的严格模式构造时刻：同一天里 25 点、2 月 30 日这类"格式对但日期不存在"
     * 的输入会被拒绝，而不是被静默滚动到下个月。
     */
    static long toEpoch(int year, int month, int day, int hour, int minute, int second,
            TimeZone zone) {
        GregorianCalendar calendar = new GregorianCalendar(zone, Locale.US);
        calendar.setLenient(false);
        calendar.clear();
        try {
            calendar.set(year, month - 1, day, hour, minute, second);
            if (calendar.get(Calendar.YEAR) != year
                    || calendar.get(Calendar.MONTH) != month - 1
                    || calendar.get(Calendar.DAY_OF_MONTH) != day) {
                return 0L;
            }
            return calendar.getTimeInMillis();
        } catch (IllegalArgumentException impossible) {
            // 2 月 30 日、25 点这类"格式对但日期不存在"的输入：严格模式会抛，这里转成"不知道"
            return 0L;
        }
    }

    /** 供测试与日志用的可读形式。 */
    static String describe(long epochMs) {
        return String.format(Locale.US, DATE_FORMAT, 0, 0, 0, 0, 0, 0) + "@" + epochMs;
    }
}
