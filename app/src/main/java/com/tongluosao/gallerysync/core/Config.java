package com.tongluosao.gallerysync.core;

import android.content.SharedPreferences;

/**
 * 模块配置。运行在相册进程时通过 RemotePreferences 读取模块 App 下发的配置；
 * 配置缺失或 service 不可用时全部回退到默认值，保证最坏情况下不影响相册原有行为。
 */
public final class Config {

    public static final String PREF_GROUP = "gallerysync";

    public static final String KEY_REPLACE_MODE = "replace_mode";
    public static final String KEY_BASE_URL = "base_url";
    public static final String KEY_USERNAME = "username";
    public static final String KEY_PASSWORD = "password";
    public static final String KEY_REMOTE_ROOT = "remote_root";
    public static final String KEY_WIFI_ONLY = "wifi_only";
    public static final String KEY_MAX_RETRY = "max_retry";
    // Do not honor a legacy unbounded verbose_log=true after an upgrade.
    public static final String KEY_VERBOSE_LOG = "verbose_until_ms";
    public static final long VERBOSE_WINDOW_MS = 30 * 60 * 1000L;
    public static final String KEY_UI_MASK = "ui_mask";
    /**
     * 远端目录的分法。见 {@link #LAYOUT_ALBUM} 等三个取值。
     * 老版本只有一个 {@code flat_path} 布尔，见构造器里的兼容读取。
     */
    public static final String KEY_REMOTE_LAYOUT = "remote_layout";
    /** 旧键：只表示"扁平"。留着只为把老配置读出来，新写入一律走 remote_layout */
    public static final String KEY_FLAT_PATH = "flat_path";
    /**
     * 并行上传的路数，1..{@link #MAX_UPLOAD_CONCURRENCY}。
     *
     * <p>以前是写死的 3 路。每路各持一条 keep-alive 连接，能开多大取决于服务器：
     * 直连自建 WebDAV 时多路明显更快，而 OpenList 挂网盘那一类并发再高收益递减，所以交给用户。
     */
    public static final String KEY_UPLOAD_CONCURRENCY = "upload_concurrency";
    /**
     * 100% 之后不等复核，立刻让出上传通道。
     *
     * <p>PUT 的请求体发完（界面走到 100%）之后还有 HEAD/PROPFIND 复核，那是为了识破
     * "回 2xx 却没落盘"的假写存储。这段等待原本占着 worker 槽位，整条队列跟着一起等；
     * 打开这个开关后复核挪到独立线程，槽位立刻空出来去传下一项。
     */
    public static final String KEY_VERIFY_ASYNC = "verify_async";
    /**
     * 目录查询只用于发现候选文件。同名候选必须通过完整内容校验才能跳过。
     * 开启后若同大小文件的内容不一致或无法验证，保留远端文件，稍后重试。
     */
    public static final String KEY_SKIP_EXISTING_REMOTE = "skip_existing_remote";
    /** 优化图与 HQ 下载完成后是否保留原图元数据。 */
    public static final String KEY_PRESERVE_METADATA = "preserve_metadata";
    /** 优化图或下载图是否保留 HEIC 原格式。 */
    public static final String KEY_PRESERVE_HEIC_FORMAT = "preserve_heic_format";
    /**
     * 单个文件的体积上限，超过就**一个字节都不发**，直接跳过（{@code 0} = 不限）。
     *
     * <p>为挂载型后端（OpenList 挂移动云盘那一类）设的闸。真机实测这条链路上单个 PUT 是有
     * 天花板的：2026-10-06 远端 4619 个对象里最大 493.8MB，超过 500MB 的一个都没有；同一个
     * 1.32GB 视频当天试了 3 轮共 22 次，每次都是**整包发完之后**才失败（两次
     * {@code 423 Locked}、一次读超时），对象从头到尾没出现过。
     *
     * <p>而失败后的重试代价与体积成正比：没有断点续传，每次重试都从 0 再发一遍完整请求体
     * （那个 1.3GB 的文件一天白烧了约 10GB 上行，还占着 1/3 的并发槽位）。所以在客户端
     * 设一道上限，比让它无限重试更省 —— 这些项**不会**被记成已上传，远端换上能收大文件的
     * 存储之后把上限调大（或设 0）就会自动重来。
     */
    public static final String KEY_MAX_UPLOAD_BYTES = "max_upload_bytes";
    /**
     * 把"已备份"的标记从相册的 {@code localFlag} 挪到模块自己按目标分开记录的本子上。
     *
     * <p>见 {@link #FLAG_MODE_PER_TARGET}。
     */
    public static final String KEY_LOCAL_FLAG_MODE = "local_flag_mode";

    /**
     * 备份总开关：模块自己说了算，与系统相册的"自动备份 / 云同步"开关**完全无关**。
     *
     * <p>OS1/OS3 的后端原先读宿主的 {@code GalleryPreferences$Sync.isAutoDownload()} /
     * {@code getDownloadType()} 与 {@code BatchDownloadManager.checkCondition()}，于是用户在
     * 相册里关掉小米云同步之后，WebDAV 上传 / 下载 / 瘦身 / 回收站会跟着一起停 —— 那不是模块的
     * 意图。本开关（连同 {@link #KEY_SLIM_ENABLED} 与 {@link #KEY_TRASH_SYNC_ENABLED}）是模块
     * 自己的主开关，首次安装默认关闭。
     *
     * <p>关掉之后模块不再做任何上传 / 下载 / 瘦身 / 回收站动作，但**仍然**在替换模式下拦住
     * 原链路："只传 WebDAV、不回退小米云"是模式级承诺，不该被一个功能开关悄悄推翻。
     */
    public static final String KEY_BACKUP_ENABLED = "backup_enabled";
    /** 空间优化总开关：关掉之后模块不再改写本地原图（宿主自己的清理仍会被安全闸门拦住）。 */
    public static final String KEY_SLIM_ENABLED = "slim_enabled";
    /**
     * 删除同步默认关闭。开启后按模块设置将对应的 WebDAV 文件移入回收站。
     */
    public static final String KEY_TRASH_SYNC_ENABLED = "trash_sync_enabled";
    /**
     * 云端预览镜像开关（默认关）：原地瘦身成功之后，把那张带完整 EXIF/ICC 的高清预览图
     * 额外 PUT 到 {@code <remote_root>/.mgs-previews/<rel>}。
     *
     * <p>这是与设置页「上传预览图」同名同义的键（{@code SettingsModel.KEY_SLIM_UPLOAD_PREVIEW}），
     * 也是 OS4 Native 引擎 {@code preview_guard.h::kPreviewDirName} 的同一个隐藏目录：
     * 平板上优化的图，换机后的 OS4 只下这张小图就能直接打开；反之亦然。
     * 文件夹以 "." 开头，宿主相册扫描不到，上传失败也只记日志。
     */
    public static final String KEY_SLIM_UPLOAD_PREVIEW = "slim_upload_preview";
    /**
     * 下载时自动优化照片（默认关）：打开后补齐下载优先 GET
     * {@code <remote_root>/.mgs-previews/<rel>}，只有云端没有预览图（404/410）时才回退原图。
     *
     * <p>与主界面「下载时自动优化照片」同一个键；OS4 侧对应 {@code config.json}
     * 的 {@code restore.preview_only}。默认关，老用户升级后补齐下载行为逐字不变。
     */
    public static final String KEY_RESTORE_PREVIEW_ONLY = "restore_preview_only";

    /** 替换：拦截原链路，只上传 WebDAV */
    public static final String MODE_REPLACE = "replace";
    /** 双写：原链路保留，额外镜像一份到 WebDAV */
    public static final String MODE_MIRROR = "mirror";
    /** 关闭：完全不介入 */
    public static final String MODE_OFF = "off";

    /** 按相册分：<root>/<相册目录>/<文件名>，例如 <root>/DCIM/Camera/IMG.jpg */
    public static final String LAYOUT_ALBUM = "album";
    /** 按时间分：<root>/<yyyy>/<MM>/<文件名> */
    public static final String LAYOUT_DATE = "date";
    /** 全平铺：<root>/<文件名>，供建不出子目录的服务器使用 */
    public static final String LAYOUT_FLAT = "flat";

    /**
     * 默认：与相册共用一条记录 —— 模块传成功后往 cloud 表写 {@code localFlag=0}。
     *
     * <p>好处是相册那句「正在同步 N 个」会真的归零，与用户看到的"已上传"一致。
     * 坏处是这条记录只认"这个文件传到过某个远端"，换账号/换根目录之后它照样说"传过了"。
     */
    public static final String FLAG_MODE_SHARED = "shared";
    /**
     * 按目标分开记录：不写相册的 {@code localFlag}，模块自己按"主机+账号+远端根目录+分目录方式"
     * 各记一条"这些路径传完了"。
     *
     * <p>用户要的就是这个：换回旧账号时不必重传，换成新账号时又确实会传一遍。
     * 代价是相册那条记录永远归不了零 —— {@code localFlag} 一直停在 7/8，相册每轮枚举都会把
     * 同一批项重新交下来（模块按路径+大小+mtime 在本目标这条记录里命中就直接跳过，不产生流量）。
     * 相册界面上"正在同步 N 个"由模块接管（数字来自队列），所以显示仍然是对的。
     */
    public static final String FLAG_MODE_PER_TARGET = "per_target";

    public static final String DEFAULT_REPLACE_MODE = MODE_OFF;
    public static final String DEFAULT_REMOTE_ROOT = "MiGallerySync";
    /**
     * 默认按相册分。
     *
     * <p>相册界面上本来就是按文件夹分组的，备份出去只留年/月的话，用户在 WebDAV 上
     * 就再也分不清哪张照片来自哪个相册 —— 相册文件夹这一层信息是有价值的，不该丢。
     */
    public static final String DEFAULT_REMOTE_LAYOUT = LAYOUT_ALBUM;
    public static final int DEFAULT_MAX_RETRY = 5;
    /**
     * 默认**不限**（0）。
     *
     * <p>这道闸是为"后端确定收不下大文件"准备的逃生口，不是默认策略：2026-10-06 那次 1.32GB
     * 反复失败的根因最后落在服务端反向代理的超时上（nginx 之前 60s，已由用户调到 1800s），
     * 客户端也跟着把读超时上限提到 30 分钟。在结论明确之前默认拦住大文件，
     * 等于把用户想备份的视频永久挡在门外 —— 那比多传几次更糟。
     * 真遇到收不下的后端，在设置页把这一项选成 200MB/500MB 即可。
     */
    public static final long DEFAULT_MAX_UPLOAD_BYTES = 0L;
    /** 默认与老版本写死的路数一致：升级后行为不变，想要更快在设置页自己调 */
    public static final int DEFAULT_UPLOAD_CONCURRENCY = 3;
    /** 上限压住连接数：再高对自建服务器与网盘网关都是压测，收益已经很小 */
    public static final int MAX_UPLOAD_CONCURRENCY = 8;
    /**
     * 默认开启。用户抱怨的就是"到 100% 还要等"，默认就该是修好的状态；
     * 复核本身没有取消，只是挪到了后台，假写存储照样会被抓住并重传。
     */
    public static final boolean DEFAULT_VERIFY_ASYNC = true;
    /**
     * 默认开启：见 {@link #KEY_SKIP_EXISTING_REMOTE}。名字对得上就当备份过了，不校验内容 ——
     * 用户要的就是"省电省性能"，逐字节校验要完整下载一遍远端文件，那是流量意义上的灾难。
     */
    public static final boolean DEFAULT_SKIP_EXISTING_REMOTE = true;
    /**
     * "把注册表里只有远端副本的那些行（{@code REMOTE_ONLY}）自动从 WebDAV 下回来"。
     *
     * 默认关闭。接管只登记，用户开启自动下载后才会按网络和队列策略下载。
     */
    public static final String KEY_AUTO_DOWNLOAD = "auto_download_remote_only";

    // ---- mgs-meta/2 侧车（规格 §7.3 meta 节；键名与 C++ config.json 的 meta 节一致）----
    /** 总开关：false 停 v2 写与回填；读 v2 仍参与恢复 */
    public static final String KEY_META_ENABLED = "meta_enabled";
    public static final String KEY_META_BACKFILL_ENABLED = "meta_backfill_enabled";
    public static final String KEY_META_BACKFILL_INTERVAL_MS = "meta_backfill_interval_ms";
    public static final String KEY_META_BACKFILL_MAX_FILES = "meta_backfill_max_files";
    public static final String KEY_META_BACKFILL_THROTTLE_MS = "meta_backfill_throttle_ms";
    public static final String KEY_META_RESTORE_ENABLED = "meta_restore_enabled";
    public static final boolean DEFAULT_META_ENABLED = true;
    public static final boolean DEFAULT_META_BACKFILL_ENABLED = true;
    public static final long DEFAULT_META_BACKFILL_INTERVAL_MS = 3600_000L;
    public static final int DEFAULT_META_BACKFILL_MAX_FILES = 200;
    public static final int DEFAULT_META_BACKFILL_THROTTLE_MS = 200;
    public static final boolean DEFAULT_META_RESTORE_ENABLED = true;
    /**
     * 自动下载（按注册表把 {@code REMOTE_ONLY} 行下回来）的并行路数，
     * 1..{@link #MAX_DOWNLOAD_CONCURRENCY}。
     *
     * <p>与 {@link #KEY_UPLOAD_CONCURRENCY} 对称：自动下载永远是"一批几十上百个对象"，
     * 每个对象一次握手（PROPFIND/302/TLS），单路排队时瓶颈根本不在带宽，而在
     * 一个一个建的连接上。下载走向与小上传不同（数据流是服务端 → 本机），
     * 所以单独给一个路数，不跟上传共用同一个数字。
     *
     * <p>这些路数只用于**自动下载**（注册表驱动的那条链路）；普通补齐下载仍走
     * {@code DownloadQueue.THREADS} 那两路固定 worker，两者互不抢占。
     */
    public static final String KEY_DOWNLOAD_CONCURRENCY = "download_concurrency";

    /** 默认保留优化图与 HQ 下载原图中的元数据。 */
    public static final boolean DEFAULT_PRESERVE_METADATA = true;
    /** 默认保留 HEIC 原格式；设备不支持处理时也应保留原件。 */
    public static final boolean DEFAULT_PRESERVE_HEIC_FORMAT = true;
    // 填写服务器信息不等于同意自动传输、删除或改写本地文件。
    public static final boolean DEFAULT_AUTO_DOWNLOAD = false;
    public static final boolean DEFAULT_BACKUP_ENABLED = false;
    public static final boolean DEFAULT_SLIM_ENABLED = false;
    public static final boolean DEFAULT_TRASH_SYNC_ENABLED = false;
    public static final boolean DEFAULT_SLIM_UPLOAD_PREVIEW = false;
    /**
     * 下载时自动优化照片默认关：这是新键，缺失时若走 {@code true}，老用户升级后的一次补齐
     * 下载会悄悄变成"只下预览图"，画质下降且不可逆 —— 必须由用户显式打开。
     */
    public static final boolean DEFAULT_RESTORE_PREVIEW_ONLY = false;
    /**
     * 自动下载默认 8 路（2026-11 由 6 上调）。
     *
     * <p>下载的瓶颈是"每对象一次握手"的等待（PROPFIND/GET 各一个往返），不是带宽，
     * 所以实际吞吐基本随路数线性上升：真机实测 6 路明显优于 3 路，而 6→8 的收益在
     * "一整批几百个对象"的场景里仍然可测（每对象几百毫秒的握手被更多路并行摊平）。
     * 每条连接都受 {@code StallPolicy} 的首字节/空闲双阈值约束，坏连接不会因为路数变多
     * 而多占通道。
     *
     * <p>这里与上传默认值（3）故意不同：上传每个对象要做一次相册 provider 查询再写
     * 一次 DB 行，8 路会与相册自己的操作抢锁；下载只在<b>收尾</b>写一次行，传输期间
     * 不持有 provider 锁，所以可以开得比上传多。
     */
    public static final int DEFAULT_DOWNLOAD_CONCURRENCY = 8;
    /**
     * 自动下载路数上限（2026-11 由 8 上调到 16）。
     *
     * <p>10~16 路是留给"自建 WebDAV + 大目录"的场景：多数时间花在等首字节与 302 跳转上，
     * 单路连接远没有把上行/下行跑满。车道数会再多给 2 路余量（见
     * {@code DownloadQueue.autoLaneCount}），计划量也按并发换算（{@code 200 * n / 6}，
     * 上限 600），否则队列会在枚举与回调之间反复见底。
     */
    public static final int MAX_DOWNLOAD_CONCURRENCY = 16;
    /** 默认与相册共用一条记录：升级后行为不变，不想让相册那条记录被改的人自己去开分开记录 */
    public static final String DEFAULT_LOCAL_FLAG_MODE = FLAG_MODE_SHARED;

    private final String replaceMode;
    private final String baseUrl;
    private final String username;
    private final String password;
    private final String remoteRoot;
    private final boolean wifiOnly;
    private final int maxRetry;
    /** 单文件体积上限（字节），0 = 不限，见 {@link #KEY_MAX_UPLOAD_BYTES} */
    private final long maxUploadBytes;
    private final boolean uiMask;
    private final long verboseUntil;
    private final String remoteLayout;
    private final int uploadConcurrency;
    private final boolean verifyAsync;
    private final boolean skipExistingRemote;
    private final boolean preserveMetadata;
    private final boolean preserveHeicFormat;
    private final boolean autoDownload;
    /** 模块自己的三个主开关，与系统云同步开关无关，见 {@link #KEY_BACKUP_ENABLED} */
    private final boolean backupEnabled;
    private final boolean slimEnabled;
    private final boolean trashSyncEnabled;
    /** 云端预览镜像与下载时自动优化照片，见 {@link #KEY_SLIM_UPLOAD_PREVIEW} / {@link #KEY_RESTORE_PREVIEW_ONLY} */
    private final boolean slimUploadPreview;
    private final boolean restorePreviewOnly;
    private final String localFlagMode;
    /** 自动下载并行路数，见 {@link #KEY_DOWNLOAD_CONCURRENCY} */
    private final int downloadConcurrency;
    /** mgs-meta/2 侧车开关，见 {@link #KEY_META_ENABLED} 等 */
    private final boolean metaEnabled;
    private final boolean metaBackfillEnabled;
    private final long metaBackfillIntervalMs;
    private final int metaBackfillMaxFiles;
    private final int metaBackfillThrottleMs;
    private final boolean metaRestoreEnabled;

    private Config(SharedPreferences prefs) {
        if (prefs == null) {
            replaceMode = DEFAULT_REPLACE_MODE;
            baseUrl = "";
            username = "";
            password = "";
            remoteRoot = DEFAULT_REMOTE_ROOT;
            wifiOnly = true;
            maxRetry = DEFAULT_MAX_RETRY;
            maxUploadBytes = DEFAULT_MAX_UPLOAD_BYTES;
            uiMask = false;
            verboseUntil = 0L;
            remoteLayout = DEFAULT_REMOTE_LAYOUT;
            uploadConcurrency = DEFAULT_UPLOAD_CONCURRENCY;
            verifyAsync = DEFAULT_VERIFY_ASYNC;
            skipExistingRemote = DEFAULT_SKIP_EXISTING_REMOTE;
            preserveMetadata = DEFAULT_PRESERVE_METADATA;
            preserveHeicFormat = DEFAULT_PRESERVE_HEIC_FORMAT;
            autoDownload = DEFAULT_AUTO_DOWNLOAD;
            backupEnabled = DEFAULT_BACKUP_ENABLED;
            slimEnabled = DEFAULT_SLIM_ENABLED;
            trashSyncEnabled = DEFAULT_TRASH_SYNC_ENABLED;
            slimUploadPreview = DEFAULT_SLIM_UPLOAD_PREVIEW;
            restorePreviewOnly = DEFAULT_RESTORE_PREVIEW_ONLY;
            localFlagMode = DEFAULT_LOCAL_FLAG_MODE;
            downloadConcurrency = DEFAULT_DOWNLOAD_CONCURRENCY;
            metaEnabled = DEFAULT_META_ENABLED;
            metaBackfillEnabled = DEFAULT_META_BACKFILL_ENABLED;
            metaBackfillIntervalMs = DEFAULT_META_BACKFILL_INTERVAL_MS;
            metaBackfillMaxFiles = DEFAULT_META_BACKFILL_MAX_FILES;
            metaBackfillThrottleMs = DEFAULT_META_BACKFILL_THROTTLE_MS;
            metaRestoreEnabled = DEFAULT_META_RESTORE_ENABLED;
        } else {
            replaceMode = readReplaceMode(prefs);
            baseUrl = prefs.getString(KEY_BASE_URL, "");
            username = prefs.getString(KEY_USERNAME, "");
            password = prefs.getString(KEY_PASSWORD, "");
            remoteRoot = prefs.getString(KEY_REMOTE_ROOT, DEFAULT_REMOTE_ROOT);
            wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true);
            maxRetry = prefs.getInt(KEY_MAX_RETRY, DEFAULT_MAX_RETRY);
            maxUploadBytes = readMaxUploadBytes(prefs);
            uiMask = prefs.getBoolean(KEY_UI_MASK, false);
            verboseUntil = readVerboseUntil(prefs);
            remoteLayout = readLayout(prefs);
            uploadConcurrency = clampConcurrency(
                    prefs.getInt(KEY_UPLOAD_CONCURRENCY, DEFAULT_UPLOAD_CONCURRENCY));
            verifyAsync = prefs.getBoolean(KEY_VERIFY_ASYNC, DEFAULT_VERIFY_ASYNC);
            skipExistingRemote = prefs.getBoolean(
                    KEY_SKIP_EXISTING_REMOTE, DEFAULT_SKIP_EXISTING_REMOTE);
            preserveMetadata = prefs.getBoolean(KEY_PRESERVE_METADATA, DEFAULT_PRESERVE_METADATA);
            preserveHeicFormat = prefs.getBoolean(
                    KEY_PRESERVE_HEIC_FORMAT, DEFAULT_PRESERVE_HEIC_FORMAT);
            autoDownload = prefs.getBoolean(KEY_AUTO_DOWNLOAD, DEFAULT_AUTO_DOWNLOAD);
            backupEnabled = readBackupEnabled(prefs, replaceMode);
            slimEnabled = prefs.getBoolean(KEY_SLIM_ENABLED, DEFAULT_SLIM_ENABLED);
            trashSyncEnabled = prefs.getBoolean(
                    KEY_TRASH_SYNC_ENABLED, DEFAULT_TRASH_SYNC_ENABLED);
            slimUploadPreview = prefs.getBoolean(
                    KEY_SLIM_UPLOAD_PREVIEW, DEFAULT_SLIM_UPLOAD_PREVIEW);
            restorePreviewOnly = prefs.getBoolean(
                    KEY_RESTORE_PREVIEW_ONLY, DEFAULT_RESTORE_PREVIEW_ONLY);
            localFlagMode = readFlagMode(prefs);
            downloadConcurrency = clampDownloadConcurrency(readDownloadConcurrency(prefs));
            metaEnabled = readBool(prefs, KEY_META_ENABLED, DEFAULT_META_ENABLED);
            metaBackfillEnabled = readBool(prefs, KEY_META_BACKFILL_ENABLED,
                    DEFAULT_META_BACKFILL_ENABLED);
            metaBackfillIntervalMs = clampLong(readLong(prefs, KEY_META_BACKFILL_INTERVAL_MS,
                    DEFAULT_META_BACKFILL_INTERVAL_MS), 60_000L, 86_400_000L);
            metaBackfillMaxFiles = (int) clampLong(readLong(prefs, KEY_META_BACKFILL_MAX_FILES,
                    DEFAULT_META_BACKFILL_MAX_FILES), 0L, 100_000L);
            metaBackfillThrottleMs = (int) clampLong(readLong(prefs, KEY_META_BACKFILL_THROTTLE_MS,
                    DEFAULT_META_BACKFILL_THROTTLE_MS), 0L, 10_000L);
            metaRestoreEnabled = readBool(prefs, KEY_META_RESTORE_ENABLED,
                    DEFAULT_META_RESTORE_ENABLED);
        }
    }

    /** 只有显式启用备份的旧配置才能在缺少模式时使用替换模式。 */
    public static String readReplaceMode(SharedPreferences prefs) {
        if (prefs == null) return DEFAULT_REPLACE_MODE;
        try {
            String mode = prefs.getString(KEY_REPLACE_MODE, null);
            if (mode == null && readBool(prefs, KEY_BACKUP_ENABLED, DEFAULT_BACKUP_ENABLED)) {
                return MODE_REPLACE;
            }
            if (MODE_REPLACE.equals(mode) || MODE_MIRROR.equals(mode)) return mode;
        } catch (RuntimeException ignored) {
            // 无法解析时不接管相册。
        }
        return DEFAULT_REPLACE_MODE;
    }

    /** 兼容只显式保存了 replace 或 mirror 的旧配置。off 优先于残留的开关值。 */
    public static boolean readBackupEnabled(SharedPreferences prefs, String mode) {
        if (prefs == null || !(MODE_REPLACE.equals(mode) || MODE_MIRROR.equals(mode))) return false;
        try {
            return prefs.getBoolean(KEY_BACKUP_ENABLED, true);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 读不出来就用默认值、绝不抛：共享偏好可能被手改或写了别的类型。 */
    private static boolean readBool(SharedPreferences prefs, String key, boolean fallback) {
        try {
            return prefs.getBoolean(key, fallback);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static long readLong(SharedPreferences prefs, String key, long fallback) {
        try {
            if (prefs.contains(key)) {
                return prefs.getLong(key, fallback);
            }
            String raw = prefs.getString(key, null);
            if (raw != null && !raw.trim().isEmpty()) {
                return Long.parseLong(raw.trim());
            }
        } catch (Throwable t) {
            return fallback;
        }
        return fallback;
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 读单文件体积上限。
     *
     * <p>共享偏好是别的进程写进来的，值可能来自旧版本、手改的 XML 或写坏的配置，类型也可能
     * 不是 long（例如被写成 int）。这里一律兜住：读不出来就用默认值，**不抛** ——
     * 在构造器里抛出去等于整个配置解析失败，那会让上传队列起不来（表现成"备份不动了"），
     * 代价远大于"上限用了默认值"。
     */
    private static long readMaxUploadBytes(SharedPreferences prefs) {
        try {
            return Math.max(prefs.getLong(KEY_MAX_UPLOAD_BYTES, DEFAULT_MAX_UPLOAD_BYTES), 0L);
        } catch (Throwable t) {
            return DEFAULT_MAX_UPLOAD_BYTES;
        }
    }

    /**
     * 读记录方式。认不出来的一律按默认（共用相册那条记录）处理：
     * 分开记录会停止改写相册的 {@code localFlag}，这是个有代价的开关，不该被一个错值悄悄打开。
     */
    private static String readFlagMode(SharedPreferences prefs) {
        String mode = prefs.getString(KEY_LOCAL_FLAG_MODE, null);
        if (FLAG_MODE_PER_TARGET.equals(mode)) {
            return FLAG_MODE_PER_TARGET;
        }
        return DEFAULT_LOCAL_FLAG_MODE;
    }

    /**
     * 夹进 1..{@link #MAX_UPLOAD_CONCURRENCY}。
     *
     * <p>共享偏好是别的进程写进来的，值可能来自旧版本、手改的 XML 或写坏的配置；
     * 0 会让上传一路都不启动（等于"备份停了"），过大则把服务器打满，两头都必须在读进来时兜住。
     */
    public static int clampConcurrency(int value) {
        if (value < 1) {
            return 1;
        }
        return Math.min(value, MAX_UPLOAD_CONCURRENCY);
    }

    /**
     * 把自动下载路数夹进 1..{@link #MAX_DOWNLOAD_CONCURRENCY}。
     *
     * <p>与 {@link #clampConcurrency} 同一个思路、同一套边界：0 会让自动下载一路都不开
     * （表现成"接管了却一张都下不回来"），过大则把服务端打满。两个方法的边界值故意
     * 保持一致（都是 1..8），但**不合并**：将来两侧若各自调整上限，界面与日志里
     * 仍然能一眼看出是哪一侧的判据在起作用。
     */
    public static int clampDownloadConcurrency(int value) {
        if (value < 1) {
            return 1;
        }
        return Math.min(value, MAX_DOWNLOAD_CONCURRENCY);
    }

    /**
     * 读自动下载路数。
     *
     * <p>与 {@link #readMaxUploadBytes} 同一套兜底：共享偏好由别的进程写，值可能来自
     * 旧版本、手改的 XML 或写成别的类型。读不出来就用默认值，**不抛** ——
     * 在构造器里抛出去等于整个配置解析失败，下载队列会直接起不来。
     */
    private static int readDownloadConcurrency(SharedPreferences prefs) {
        try {
            return prefs.getInt(KEY_DOWNLOAD_CONCURRENCY, DEFAULT_DOWNLOAD_CONCURRENCY);
        } catch (Throwable t) {
            return DEFAULT_DOWNLOAD_CONCURRENCY;
        }
    }

    /**
     * 读分目录方式。老配置里没有 {@code remote_layout}，只有一个 {@code flat_path} 布尔：
     * 它当初是 true 的，说明用户就是想要全平铺，别在升级后悄悄给人家改成按相册分。
     */
    private static String readLayout(SharedPreferences prefs) {
        String layout = prefs.getString(KEY_REMOTE_LAYOUT, null);
        if (layout != null && !layout.trim().isEmpty()) {
            return layout;
        }
        if (prefs.contains(KEY_FLAT_PATH) && prefs.getBoolean(KEY_FLAT_PATH, false)) {
            return LAYOUT_FLAT;
        }
        return DEFAULT_REMOTE_LAYOUT;
    }

    public static Config from(SharedPreferences prefs) {
        return new Config(prefs);
    }

    public boolean isOff() {
        return MODE_OFF.equals(replaceMode);
    }

    public boolean isReplace() {
        return MODE_REPLACE.equals(replaceMode);
    }

    /**
     * WebDAV 的地址填了没有。
     *
     * <p>注意它**不再**决定"要不要拦原链路"：替换模式下一律拦住，地址空着也是拦住
     * （用户明确要求不可用时也不回退小米云，见 {@code GalleryHooks.handleInvokeList}）。
     * 这里的判据只用来决定队列的 worker 要不要开工。
     */
    public boolean isReady() {
        return !isOff() && baseUrl != null && !baseUrl.trim().isEmpty();
    }

    public String getReplaceMode() {
        return replaceMode;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public String getRemoteRoot() {
        return remoteRoot;
    }

    public boolean isWifiOnly() {
        return wifiOnly;
    }

    public int getMaxRetry() {
        return maxRetry;
    }

    /** 单文件体积上限（字节），0 = 不限。见 {@link #KEY_MAX_UPLOAD_BYTES} */
    public long getMaxUploadBytes() {
        return maxUploadBytes;
    }

    public boolean isUiMask() {
        return uiMask;
    }

    public static long readVerboseUntil(SharedPreferences prefs) {
        return prefs == null ? 0L : readLong(prefs, KEY_VERBOSE_LOG, 0L);
    }

    public static boolean verboseActive(long until, long now) {
        return now > 0 && until > now && until - now <= VERBOSE_WINDOW_MS;
    }

    public long getVerboseUntil() {
        return verboseUntil;
    }

    public boolean isVerboseLog() {
        return verboseActive(verboseUntil, System.currentTimeMillis());
    }

    public String getRemoteLayout() {
        return remoteLayout;
    }

    /** 全平铺：所有文件直接落在 remote_root 下，不再建任何子目录 */
    public boolean isFlatPath() {
        return LAYOUT_FLAT.equals(remoteLayout);
    }

    /** 并行上传路数，已保证在 1..{@link #MAX_UPLOAD_CONCURRENCY} 内 */
    public int getUploadConcurrency() {
        return uploadConcurrency;
    }

    /** true 表示 PUT 发完就走，落盘复核交给后台线程 */
    public boolean isVerifyAsync() {
        return verifyAsync;
    }

    /** true 表示上传前先列一次远端目录，同名候选校验内容后才跳过 */
    public boolean isSkipExistingRemote() {
        return skipExistingRemote;
    }

    /** true 表示优化图与 HQ 下载完成后保留原图元数据 */
    public boolean isPreserveMetadata() {
        return preserveMetadata;
    }

    /** true 表示优化图与下载图保持 HEIC 原格式 */
    public boolean isPreserveHeicFormat() {
        return preserveHeicFormat;
    }

    /** true 表示允许把注册表里 {@code REMOTE_ONLY} 的行按需从 WebDAV 下回来 */
    public boolean isAutoDownload() {
        return autoDownload;
    }

    /**
     * 模块备份总开关（默认关）。见 {@link #KEY_BACKUP_ENABLED}。
     *
     * <p>这是上传 / 下载 / 回收站的**唯一**主开关：宿主相册的"自动备份 / 云同步"开关、
     * {@code GalleryPreferences$Sync.isAutoDownload()}、{@code DownloadType} 一律不再参与判定
     * —— 那些都是 OS1/OS3 上的历史绑定，系统里关掉小米云同步不该把 WebDAV 一起停掉。
     */
    public boolean isBackupEnabled() {
        return backupEnabled;
    }

    /** 模块空间优化总开关（默认关）。见 {@link #KEY_SLIM_ENABLED}。 */
    public boolean isSlimEnabled() {
        return slimEnabled;
    }

    /** 模块回收站开关（默认关）。见 {@link #KEY_TRASH_SYNC_ENABLED}。 */
    public boolean isTrashSyncEnabled() {
        return trashSyncEnabled;
    }

    /**
     * 云端预览镜像开关（默认关）。见 {@link #KEY_SLIM_UPLOAD_PREVIEW}。
     *
     * <p>原地瘦身成功后把预览图 best-effort 传到 {@code .mgs-previews/<rel>}；
     * 关掉之后 java 侧不再往云端写预览图（OS4 Native 侧的同名开关见 guard.h:151）。
     */
    public boolean isSlimUploadPreview() {
        return slimUploadPreview;
    }

    /**
     * 下载时自动优化照片（默认关）。见 {@link #KEY_RESTORE_PREVIEW_ONLY}。
     *
     * <p>打开后补齐下载优先从 {@code .mgs-previews/<rel>} 直下预览图，云端没有时才回退原图。
     */
    public boolean isRestorePreviewOnly() {
        return restorePreviewOnly;
    }

    /** true 表示不写相册的 localFlag，改用模块自己按目标分开的记录 */
    public boolean isLocalFlagPerTarget() {
        return FLAG_MODE_PER_TARGET.equals(localFlagMode);
    }

    public String getLocalFlagMode() {
        return localFlagMode;
    }

    /** 自动下载并行路数，已保证在 1..{@link #MAX_DOWNLOAD_CONCURRENCY} 内 */
    public int getDownloadConcurrency() {
        return downloadConcurrency;
    }

    /** 侧车总开关：false 停 v2 写与回填（读 v2 仍参与恢复）。 */
    public boolean isMetaEnabled() {
        return metaEnabled;
    }

    public boolean isMetaBackfillEnabled() {
        return metaBackfillEnabled;
    }

    public long getMetaBackfillIntervalMs() {
        return metaBackfillIntervalMs;
    }

    public int getMetaBackfillMaxFiles() {
        return metaBackfillMaxFiles;
    }

    public int getMetaBackfillThrottleMs() {
        return metaBackfillThrottleMs;
    }

    public boolean isMetaRestoreEnabled() {
        return metaRestoreEnabled;
    }

    /**
     * 回填前置（规格 §8.1）：总开关+回填开关+就绪（非 off 且已配置）+备份开关；
     * 替换与双写（mirror）两种非只读模式都允许回填；WLAN 由调用方另查。
     */
    public boolean metaBackfillAllowed() {
        return metaEnabled && metaBackfillEnabled && isReady() && backupEnabled;
    }


    @Override
    public String toString() {
        return "Config{mode=" + replaceMode
                + ", host=" + safeHost(baseUrl)
                + ", root=" + remoteRoot
                + ", layout=" + remoteLayout
                + ", wifiOnly=" + wifiOnly
                + ", workers=" + uploadConcurrency
                + ", downloadWorkers=" + downloadConcurrency
                + ", verifyAsync=" + verifyAsync
                + ", skipRemote=" + skipExistingRemote
                + ", autoDownload=" + autoDownload
                + ", backupEnabled=" + backupEnabled
                + ", slimEnabled=" + slimEnabled
                + ", trashSync=" + trashSyncEnabled
                + ", uploadPreview=" + slimUploadPreview
                + ", previewOnly=" + restorePreviewOnly
                + ", flagMode=" + localFlagMode
                + ", maxUpload=" + describeBytes(maxUploadBytes)
                + "}";
    }

    /** 日志里用的体积文案，0 表示不限。别在这里引入本地化 —— 日志只给排查看 */
    public static String describeBytes(long bytes) {
        if (bytes <= 0) {
            return "unlimited";
        }
        if (bytes % (1024L * 1024) == 0) {
            return (bytes / (1024L * 1024)) + "MB";
        }
        return bytes + "B";
    }

    /** 只保留 scheme + host + port，避免凭据与路径出现在日志里 */
    public static String safeHost(String url) {
        if (url == null || url.isEmpty()) {
            return "<empty>";
        }
        try {
            int schemeEnd = url.indexOf("://");
            int start = schemeEnd >= 0 ? schemeEnd + 3 : 0;
            int end = url.length();
            for (int i = start; i < url.length(); i++) {
                char c = url.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    end = i;
                    break;
                }
            }
            String host = url.substring(start, end);
            int at = host.indexOf('@');
            if (at >= 0) {
                host = host.substring(at + 1);
            }
            return host;
        } catch (Throwable t) {
            return "<masked>";
        }
    }
}
