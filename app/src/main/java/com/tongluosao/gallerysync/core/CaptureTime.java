package com.tongluosao.gallerysync.core;

/**
 * 一个文件"真正属于哪个时刻"的结论，以及这个结论是哪来的。
 *
 * <p>为什么要分两条时间：相册里的行日期（{@code dateTaken/mixedDateTime}）看的是"拍摄于何时"，
 * 文件系统上的 {@code lastModified} 看的是"这份字节属于何时"。对绝大多数照片两者相等；对
 * 截屏、无 EXIF 的图片、被瘦身重写过的副本，它们都可能<b>不等于</b>传输时刻 —— 而历史上
 * 下载链路的默认值恰恰就是传输时刻（{@code mtime = now}），于是平板镜像目录里 2872 个文件
 * 的 mtime 全是下载那一刻，相册据此把它们全归到下载当天。
 *
 * <p>{@link #UNKNOWN} 是**合法结论**：查不到任何可信线索时宁可承认不知道，也绝不拿上传/下载
 * 时间冒充原始时间。调用方见到 {@code 0} 只记一条 {@code event=time_unresolved}。
 *
 * <p>纯值对象、不碰 Android，可在 JVM 单测里直接断言（见 {@code CaptureTimePriorityTest}）。
 */
public final class CaptureTime {

    /** 时间结论的来源，按可信度从高到低排列（数字小的优先）。 */
    public enum Source {
        /** 图片内嵌 EXIF（DateTimeOriginal/Digitized/DateTime）。 */
        EXIF("exif"),
        /** 视频容器内嵌创建时间（MP4 {@code mvhd}）。 */
        MP4("mp4"),
        /** 文件名里的时间戳（Screenshot_/IMG_/VID_/PXL_ 等白名单格式）。 */
        FILENAME("filename"),
        /** 远端旁车 {@code .mgs-meta} 里保留的原始修改时间。 */
        SIDECAR("sidecar"),
        /** 本机注册表里登记的原始修改时间（上传时记下的）。 */
        REGISTRY("registry"),
        /** 云端相册行自己的拍摄时间（上传时行里就有值，只作为"该记什么"的参考）。 */
        CLOUD_ROW("cloud-row"),
        /** 查不到可信线索。 */
        UNKNOWN("unknown");

        /** 日志里用的字面值。 */
        public final String wire;

        Source(String wire) {
            this.wire = wire;
        }

        @Override
        public String toString() {
            return wire;
        }
    }

    /** 未知结论：两条时间都是 0，来源都是 {@link Source#UNKNOWN}。 */
    public static final CaptureTime UNKNOWN =
            new CaptureTime(0L, Source.UNKNOWN, 0L, Source.UNKNOWN);

    /** 文件 mtime 用哪个时刻（毫秒）；0 = 不知道。 */
    public final long mtimeMs;
    /** 文件 mtime 的依据。 */
    public final Source mtimeSource;
    /** 行日期（拍摄时间）用哪个时刻（毫秒）；0 = 不知道。 */
    public final long takenMs;
    /** 行日期的依据。 */
    public final Source takenSource;

    public CaptureTime(long mtimeMs, Source mtimeSource, long takenMs, Source takenSource) {
        this.mtimeMs = mtimeMs <= 0L ? 0L : mtimeMs;
        this.mtimeSource = mtimeSource == null ? Source.UNKNOWN : mtimeSource;
        this.takenMs = takenMs <= 0L ? 0L : takenMs;
        this.takenSource = takenSource == null ? Source.UNKNOWN : takenSource;
    }

    /** 内容/文件名给出同一个时刻时用这个：mtime 与拍摄时间一致。 */
    public static CaptureTime of(long epochMs, Source source) {
        return new CaptureTime(epochMs, source, epochMs, source);
    }

    /** 是否有任何可用时间。 */
    public boolean known() {
        return mtimeMs > 0L || takenMs > 0L;
    }

    @Override
    public String toString() {
        return "CaptureTime{mtime=" + mtimeMs + "/" + mtimeSource.wire
                + ", taken=" + takenMs + "/" + takenSource.wire + "}";
    }
}
