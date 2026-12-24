package com.tongluosao.gallerysync.core;

import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从文件名里还原"这个文件属于何时"。
 *
 * <p>为什么需要它：截屏（Screenshot_...）和很多社交软件导出的图片<b>根本没有 EXIF</b>，
 * 但它们几乎都把时间写进了文件名。真机审计里 2872 个镜像文件中 2717 个能从名字解出时间，
 * 而 EXIF 只有 1724 个 —— 文件名是覆盖面最大的一条线索，优先级仅次于内嵌元数据。
 *
 * <p>只认白名单里的相机/系统命名格式。宁可解不出来（返回 null），也不要从
 * mmexport1700000000000.jpg、微信图片_20240101.jpg 这类名字里"猜"出时间：
 * 猜错比不知道更糟，因为它会被当成原始时间写进相册行，用户再也没法纠正。
 *
 * <p>时区：yyyyMMdd_HHmmss 这类名字是相机本地时间，按调用方给的时区解释；
 * 纯 13 位毫秒是绝对时刻，按 UTC 解释。全部纯 Java，可在 JVM 单测里钉住。
 */
public final class FilenameTimeParser {

    /** 名字里出现这些片段就一律不解析：它们的数字不是时间，或者只是导出批次号。 */
    private static final String[] BLOCKED_FRAGMENTS = {
            "mmexport", "微信图片", "weixin", "wx_camera", "micromsg",
    };

    /** 安卓原生截屏：Screenshot_20240102_123456.png。 */
    private static final Pattern ANDROID_SCREENSHOT =
            Pattern.compile("^Screenshot_(\\d{8})_(\\d{6})(?!\\d)");

    /** MIUI/其他 ROM 的横线格式：Screenshot_2024-01-02-12-34-56-123_com.pkg.png。 */
    private static final Pattern DASH_SCREENSHOT =
            Pattern.compile("^Screenshot_(\\d{4})-(\\d{2})-(\\d{2})-(\\d{2})-(\\d{2})-(\\d{2})(?:-(\\d{3}))?");

    /** 相机：IMG_20240102_123456.jpg、VID_20240102_123456.mp4、PXL_20240102_123456789.jpg。 */
    private static final Pattern CAMERA =
            Pattern.compile("^(?:IMG|VID|PXL|MVIMG|PANO)_(\\d{8})_(\\d{6})(\\d{3})?");

    /** 录屏：Screenrecorder-2024-01-02-12-34-56-123.mp4。 */
    private static final Pattern SCREEN_RECORDER =
            Pattern.compile("^Screenrecorder[-_](\\d{4})[-_](\\d{2})[-_](\\d{2})[-_](\\d{2})[-_](\\d{2})[-_](\\d{2})(?:[-_](\\d{3}))?");

    /** 纯 13 位毫秒时间戳（部分导出/截图工具）。 */
    private static final Pattern EPOCH_MILLIS = Pattern.compile("^(\\d{13})(?!\\d)");

    private FilenameTimeParser() {
    }

    /** 白名单模式解析出的原始时间字段（不解释时区；侧车生成按秒精度解释墙钟）。 */
    public static final class Fields {
        public boolean epochMs;
        public long ms;
        public int year;
        public int month;
        public int day;
        public int hour;
        public int minute;
        public int second;
        public int millis;
    }

    /**
     * 按白名单解析文件名的原始时间字段，不解释时区、不校验日历、不检查 plausible。
     * 供 mgs-meta/2 时间生成按 §4.7.4 解释（墙钟按设备时区 wallToEpoch，13 位毫秒为绝对时刻）。
     */
    public static Fields parseFields(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        String name = leaf(fileName);
        String lower = name.toLowerCase(Locale.ROOT);
        for (String blocked : BLOCKED_FRAGMENTS) {
            if (lower.contains(blocked.toLowerCase(Locale.ROOT))) {
                return null;
            }
        }
        Matcher android = ANDROID_SCREENSHOT.matcher(name);
        if (android.find()) {
            return fields(android.group(1), android.group(2), null);
        }
        Matcher dash = DASH_SCREENSHOT.matcher(name);
        if (dash.find()) {
            return fieldsDash(dash);
        }
        Matcher camera = CAMERA.matcher(name);
        if (camera.find()) {
            return fields(camera.group(1), camera.group(2), camera.group(3));
        }
        Matcher recorder = SCREEN_RECORDER.matcher(name);
        if (recorder.find()) {
            return fieldsDash(recorder);
        }
        Matcher epoch = EPOCH_MILLIS.matcher(name);
        if (epoch.find()) {
            Fields f = new Fields();
            f.epochMs = true;
            f.ms = Long.parseLong(epoch.group(1));
            return f;
        }
        return null;
    }

    /**
     * 解析文件名里的时间。
     *
     * @param fileName 文件名（可带路径；只取最后一段）
     * @param zone     yyyyMMdd_HHmmss 按哪个时区解释；null 用默认时区
     * @return 毫秒时间戳；没有可识别的时间戳、或解出的时间不在 2000..2100 之间时返回 null
     */
    public static Long parse(String fileName, TimeZone zone) {
        Fields f = parseFields(fileName);
        if (f == null) {
            return null;
        }
        if (f.epochMs) {
            return CaptureTimePriority.plausible(f.ms) ? f.ms : null;
        }
        TimeZone local = zone == null ? TimeZone.getDefault() : zone;
        try {
            return checked(f.year, f.month, f.day, f.hour, f.minute, f.second, f.millis, local);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** yyyyMMdd + HHmmss + 可选 SSS。 */
    private static Fields fields(String yyyymmdd, String hhmmss, String millis) {
        try {
            Fields f = new Fields();
            f.year = Integer.parseInt(yyyymmdd.substring(0, 4));
            f.month = Integer.parseInt(yyyymmdd.substring(4, 6));
            f.day = Integer.parseInt(yyyymmdd.substring(6, 8));
            f.hour = Integer.parseInt(hhmmss.substring(0, 2));
            f.minute = Integer.parseInt(hhmmss.substring(2, 4));
            f.second = Integer.parseInt(hhmmss.substring(4, 6));
            f.millis = millis == null ? 0 : Integer.parseInt(millis);
            return f;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static Fields fieldsDash(Matcher matcher) {
        try {
            Fields f = new Fields();
            f.year = Integer.parseInt(matcher.group(1));
            f.month = Integer.parseInt(matcher.group(2));
            f.day = Integer.parseInt(matcher.group(3));
            f.hour = Integer.parseInt(matcher.group(4));
            f.minute = Integer.parseInt(matcher.group(5));
            f.second = Integer.parseInt(matcher.group(6));
            f.millis = matcher.group(7) == null ? 0 : Integer.parseInt(matcher.group(7));
            return f;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static Long checked(int year, int month, int day, int hour, int minute, int second,
            int millis, TimeZone zone) {
        GregorianCalendar calendar = new GregorianCalendar(zone, Locale.US);
        calendar.setLenient(false);
        calendar.clear();
        calendar.set(year, month - 1, day, hour, minute, second);
        calendar.set(Calendar.MILLISECOND, millis);
        if (calendar.get(Calendar.YEAR) != year || calendar.get(Calendar.MONTH) != month - 1
                || calendar.get(Calendar.DAY_OF_MONTH) != day) {
            return null;
        }
        long ms = calendar.getTimeInMillis();
        return CaptureTimePriority.plausible(ms) ? ms : null;
    }

    private static String leaf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash < 0 ? path : path.substring(slash + 1);
    }
}
