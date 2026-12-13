package com.tongluosao.gallerysync.core;

import java.io.File;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 时间优先级：给定同一个文件的几种线索，决定"这个文件到底属于何时"。
 *
 * <p>顺序（与审计设计 §7 一致，从可信到不可信）：
 * <ol>
 *   <li><b>P0 内嵌元数据</b>：JPEG 的 EXIF DateTimeOriginal/Digitized/DateTime、MP4 的 mvhd；</li>
 *   <li><b>P1 文件名</b>：Screenshot_/IMG_/VID_/PXL_/Screenrecorder_ 等白名单格式；</li>
 *   <li><b>P2 远端旁车</b>：上传时写下的 .mgs-meta 里保留的原始 mtime；</li>
 *   <li><b>P3 本机注册表</b>：上传时记下的 originalLocalMtime（重新装机后的兜底）；</li>
 *   <li><b>P4 未知</b>：以上都查不到就是不知道。</li>
 * </ol>
 *
 * <p><b>传输时刻永远不在这条链里</b>。这是这个类存在的唯一理由：历史实现里下载完成后
 * 什么都不写，文件 mtime 就落成"写入那一刻"，相册随即把它当成拍摄时间。把"不知道"显式
 * 表达成 {@link CaptureTime#UNKNOWN}，调用方才能记一条 time_unresolved 而不是把错误固化。
 *
 * <p>合理性窗口 2000-01-01 到 2100-01-01：早于/晚于它的值一定是坏的（相机没电归零、
 * 编码器写 0、时区算错），宁可当作不知道。
 */
public final class CaptureTimePriority {

    /** 2000-01-01T00:00:00Z。 */
    public static final long MIN_MS = 946684800000L;
    /** 2100-01-01T00:00:00Z。 */
    public static final long MAX_MS = 4102444800000L;

    private CaptureTimePriority() {
    }

    /** 时间是否落在可接受的窗口内。 */
    public static boolean plausible(long epochMs) {
        return epochMs >= MIN_MS && epochMs < MAX_MS;
    }

    /**
     * 按扩展名读内嵌元数据。
     *
     * @return 内嵌时间；没有、或不可信时返回 0
     */
    public static long fromContent(File file) {
        if (file == null || !file.isFile() || file.length() <= 0L) {
            return 0L;
        }
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (isJpegName(name)) {
            return ExifDateParser.readTakenMs(file);
        }
        if (isMp4Name(name)) {
            return Mp4TimeParser.readCreationMs(file);
        }
        return 0L;
    }

    /** 内嵌时间的来源；没有可读的内嵌元数据时返回 {@link CaptureTime.Source#UNKNOWN}。 */
    public static CaptureTime.Source contentSource(File file) {
        if (file == null) {
            return CaptureTime.Source.UNKNOWN;
        }
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (isJpegName(name)) {
            return CaptureTime.Source.EXIF;
        }
        if (isMp4Name(name)) {
            return CaptureTime.Source.MP4;
        }
        return CaptureTime.Source.UNKNOWN;
    }

    /** 文件名时间；解不出或不可信时返回 0。 */
    public static long fromFileName(String displayName, TimeZone zone) {
        Long parsed = FilenameTimeParser.parse(displayName, zone);
        return parsed == null ? 0L : parsed;
    }

    /**
     * 完整时间链。
     *
     * @param contentFile     刚下载/待上传的实际字节文件（用于读 EXIF/mvhd），可空
     * @param displayName     用于文件名解析的名字（通常是相册里的目标文件名），可空
     * @param sidecarMtimeMs  远端旁车里保留的原始 mtime，未知传 0
     * @param sidecarTakenMs  远端旁车里保留的拍摄时间，未知传 0
     * @param registryMtimeMs 本机注册表里的 originalLocalMtime，未知传 0
     * @param zone            文件名按哪个时区解释，null 用默认时区
     */
    public static CaptureTime resolve(File contentFile, String displayName, long sidecarMtimeMs,
            long sidecarTakenMs, long registryMtimeMs, TimeZone zone) {
        long embedded = fromContent(contentFile);
        if (plausible(embedded)) {
            CaptureTime.Source source = contentSource(contentFile);
            return CaptureTime.of(embedded, source);
        }
        long named = fromFileName(displayName, zone);
        if (plausible(named)) {
            return CaptureTime.of(named, CaptureTime.Source.FILENAME);
        }
        if (plausible(sidecarMtimeMs)) {
            long taken = plausible(sidecarTakenMs) ? sidecarTakenMs : 0L;
            return new CaptureTime(sidecarMtimeMs, CaptureTime.Source.SIDECAR, taken,
                    taken > 0L ? CaptureTime.Source.SIDECAR : CaptureTime.Source.UNKNOWN);
        }
        if (plausible(registryMtimeMs)) {
            return new CaptureTime(registryMtimeMs, CaptureTime.Source.REGISTRY, 0L,
                    CaptureTime.Source.UNKNOWN);
        }
        return CaptureTime.UNKNOWN;
    }

    /**
     * 只从"内容 + 文件名"求时间（不联网、不需要旁车）。
     *
     * <p>上传侧用它决定旁车里该记什么；下载侧在决定要不要去读远端旁车之前先用它判一次，
     * 避免为每张照片多付一轮 PROPFIND+GET。
     */
    public static CaptureTime resolveLocal(File contentFile, String displayName, TimeZone zone) {
        return resolve(contentFile, displayName, 0L, 0L, 0L, zone);
    }

    private static boolean isJpegName(String lowerName) {
        return lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg");
    }

    private static boolean isMp4Name(String lowerName) {
        return lowerName.endsWith(".mp4") || lowerName.endsWith(".m4v")
                || lowerName.endsWith(".mov") || lowerName.endsWith(".3gp");
    }
}
