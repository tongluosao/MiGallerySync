package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 云端高清预览图 {@code <remote_root>/.mgs-previews/<rel>} 的双向对齐。
 *
 * <p>这个目录不是本模块自创的形状，而是与 OS4 Native 引擎共用的**线上协议**：
 * {@code cpp/preview_guard.h} 里 {@code kPreviewDirName = ".mgs-previews"}，{@code preview_rel()}
 * 把相对路径拼成 {@code ".mgs-previews/<rel>"}，{@code cpp/preview_cloud.cpp} 的
 * {@code preview_url()} 再把它接在 {@code <base>/<root>/} 后面。所以这里的路径拼装必须逐字一致：
 * 平板（OS1/OS3 Java 后端）优化的图，换机后的 OS4 只下这张小图就能打开；OS4 优化的图，
 * 这台设备也能直下 —— 两边都省掉整份原图的流量。
 *
 * <p>三个约定：
 * <ul>
 *   <li><b>路径安全</b>：{@link #isSafeRelativePath} 与 Native 的 {@code preview_rel_safe}
 *       同一套规则（非空、无前导/尾随斜杠、无空段、无 {@code .}/{@code ..}、无反斜杠、
 *       无控制字节、总长上限 {@link #MAX_RELATIVE_LENGTH}），非法路径一律不拼、不传；</li>
 *   <li><b>best-effort</b>：上传永远在后台线程里跑，任何失败只记日志、返回 {@code false}，
 *       绝不抛、绝不阻塞、绝不改变本地瘦身结果；</li>
 *   <li><b>不丢图</b>：下载侧只要预览拿不到（404/410、网络错、内容不像预览、比原图还大），
 *       调用方必须回退整份原图 —— {@link #fetchPreview} 只回答"预览到手没有"。</li>
 * </ul>
 */
public final class PreviewCloud {

    /** 与 {@code cpp/preview_guard.h::kPreviewDirName} 逐字一致。 */
    public static final String DIR_NAME = ".mgs-previews";

    /** 单段路径上限，与 Native {@code preview_rel_safe} 的上限一致（damage 防护，不是功能限制）。 */
    public static final int MAX_RELATIVE_LENGTH = 4096;

    /**
     * 预览图体积上限，与 Native {@code preview_cloud.cpp::kMaxPreviewBytes}（64MB）一致。
     * 超过这个数的对象不可能是一张"省流量"的预览图，宁可当 miss 回退原图。
     */
    public static final long MAX_PREVIEW_BYTES = 64L * 1024L * 1024L;

    /** 上传侧只需要两件事：建目录、写文件。抽成接口让单测能完全离线地钉住调用顺序。 */
    public interface Dav {
        /** 逐段建目录（相对 base URL）；已存在返回 true。 */
        boolean ensureCollection(String relativeDir) throws IOException;

        /** PUT 一个本地文件；2xx 才算成功。 */
        boolean put(String remotePath, File localFile) throws IOException;
    }

    /** 下载侧的最小接口：把远端对象取到本地目标路径，失败抛异常（404/410 表示"云端没有预览"）。 */
    public interface Fetcher {
        void fetch(String remotePath, File destination) throws IOException;
    }

    /**
     * 单线程守护池：云端预览镜像是"瘦身成功之后的附赠动作"，绝不能和上传/下载抢线程，
     * 也不该拖住进程退出（daemon）。串行执行还顺带把同一目录的 MKCOL 并发压成一次。
     */
    private static final ExecutorService UPLOADER = Executors.newSingleThreadExecutor(daemonThreads());

    private PreviewCloud() {
    }

    /**
     * 相对路径能不能进 {@code .mgs-previews}：与 Native {@code preview_rel_safe} 同一套规则。
     *
     * <p>拒绝 {@code ..} 段是硬要求：远端路径来自注册表（可能被旧版本/手改的 JSON 污染），
     * 拼进 URL 之前必须证明它不会跳出 {@code <root>/.mgs-previews/}。
     */
    public static boolean isSafeRelativePath(String relative) {
        if (relative == null || relative.isEmpty() || relative.length() > MAX_RELATIVE_LENGTH) {
            return false;
        }
        if (relative.charAt(0) == '/' || relative.charAt(relative.length() - 1) == '/') {
            return false;
        }
        for (int i = 0; i < relative.length(); i++) {
            char c = relative.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    /** {@code rel} → {@code ".mgs-previews/<rel>"}；非法路径返回空串（调用方据此放弃，不抛）。 */
    public static String previewRel(String relative) {
        return isSafeRelativePath(relative) ? DIR_NAME + "/" + relative : "";
    }

    /**
     * 远端对象路径 → 相对 root 的路径（与注册表/相册无关的纯字符串运算）。
     *
     * <p>{@code remotePath} 不在 {@code remoteRoot} 之下时返回 {@code null}：那说明注册表记的是
     * 别的目标（用户改过 root），这时往 {@code .mgs-previews} 写任何东西都是错的。
     */
    public static String relativeOf(String remoteRoot, String remotePath) {
        if (remotePath == null || remotePath.isEmpty()) {
            return null;
        }
        String root = remoteRoot == null ? "" : remoteRoot;
        String relative;
        try {
            relative = AutoDownloadPolicy.relativePath(root, remotePath);
        } catch (Throwable ignored) {
            return null;
        }
        return isSafeRelativePath(relative) ? relative : null;
    }

    /**
     * 远端对象路径 → 预览图的远端路径（相对 base URL，可直接交给 {@link WebDavClient}）。
     *
     * <p>结果与 OS4 的 {@code preview_url()} 同形：
     * {@code <root>/.mgs-previews/<rel>}（root 为空时是 {@code .mgs-previews/<rel>}）。
     */
    public static String previewRemotePath(String remoteRoot, String remotePath) {
        String relative = relativeOf(remoteRoot, remotePath);
        if (relative == null) {
            return null;
        }
        return WebDavClient.joinPath(remoteRoot == null ? "" : remoteRoot, DIR_NAME + "/" + relative);
    }

    /**
     * 这张图配不配当"仅下预览"的结果：非空、不超过 64MB、并且确实比原图小（否则省不了流量）。
     *
     * <p>{@code originalLength <= 0} 表示远端长度未知（老服务器/探测失败），此时不比大小 ——
     * 只要预览本身合法就接受，避免因为"不知道原图多大"而把用户晾在原地。
     */
    public static boolean shouldAcceptPreview(long previewLength, long originalLength) {
        if (previewLength <= 0L || previewLength > MAX_PREVIEW_BYTES) {
            return false;
        }
        return originalLength <= 0L || previewLength < originalLength;
    }

    /**
     * 把一张已经生成好的预览图 best-effort 传到 {@code <root>/.mgs-previews/<rel>}。
     *
     * <p>顺序与 Native 的 {@code put_preview} 一致：先逐段 MKCOL 父目录，再 PUT；父目录建不出来
     * 就不 PUT（否则只会换来一个 409）。任何一步失败都返回 {@code false}，不抛。
     *
     * @param expectedLength 生成时记下的预览长度；{@code > 0} 时要求文件仍是这份字节，
     *                       否则说明原路径上的东西已经被别人换掉（例如用户恢复了原图），
     *                       这时把当前字节传上去会把**原图**推进预览目录，必须放弃
     */
    public static boolean upload(Dav dav, String remoteRoot, String remotePath, File preview,
            long expectedLength) {
        String target = previewRemotePath(remoteRoot, remotePath);
        if (dav == null || target == null) {
            logI("event=preview_cloud_skip reason=bad_path remote=" + remotePath);
            return false;
        }
        if (preview == null || !preview.isFile()) {
            logI("event=preview_cloud_skip reason=missing_source path=" + target);
            return false;
        }
        long length = preview.length();
        if (length <= 0L || length > MAX_PREVIEW_BYTES) {
            logI("event=preview_cloud_skip reason=bad_length bytes=" + length + " path=" + target);
            return false;
        }
        if (expectedLength > 0L && length != expectedLength) {
            logI("event=preview_cloud_skip reason=length_changed expected=" + expectedLength
                    + " actual=" + length + " path=" + target);
            return false;
        }
        int slash = target.lastIndexOf('/');
        String parent = slash > 0 ? target.substring(0, slash) : "";
        try {
            if (!parent.isEmpty() && !dav.ensureCollection(parent)) {
                logI("event=preview_cloud_mkcol_failed dir=" + parent);
                return false;
            }
            boolean stored = dav.put(target, preview);
            if (stored) {
                logI("event=preview_cloud_put path=" + target + " bytes=" + length);
            } else {
                logI("event=preview_cloud_put_failed path=" + target + " bytes=" + length);
            }
            return stored;
        } catch (Throwable t) {
            logW("event=preview_cloud_put_failed path=" + target + " bytes=" + length, t);
            return false;
        }
    }

    /**
     * 瘦身成功后的异步镜像入口：只做参数校验与投递，**立即返回**。
     *
     * <p>调用方（{@code SlimHook}）已经拿到了本地瘦身的成功结果，云端镜像是附赠动作：
     * 开关关着、目标没配好、线程池拒绝，都只记日志，绝不影响瘦身返回值。
     */
    public static void uploadAsync(Config config, String remotePath, File preview,
            long previewLength) {
        if (config == null || !config.isSlimUploadPreview()) {
            return;
        }
        if (remotePath == null || remotePath.isEmpty() || preview == null) {
            logI("event=preview_cloud_skip reason=not_configured");
            return;
        }
        final String baseUrl = config.getBaseUrl();
        if (baseUrl == null || baseUrl.isEmpty()) {
            logI("event=preview_cloud_skip reason=no_base_url");
            return;
        }
        final String remoteRoot = config.getRemoteRoot();
        final String username = config.getUsername();
        final String password = config.getPassword();
        try {
            UPLOADER.execute(() -> runAsync(baseUrl, username, password, remoteRoot, remotePath,
                    preview, previewLength));
        } catch (Throwable t) {
            logW("event=preview_cloud_enqueue_failed path=" + remotePath, t);
        }
    }

    private static void runAsync(String baseUrl, String username, String password,
            String remoteRoot, String remotePath, File preview, long previewLength) {
        WebDavClient client = null;
        try {
            client = new WebDavClient(baseUrl, username, password);
            final WebDavClient bound = client;
            upload(new Dav() {
                @Override
                public boolean ensureCollection(String relativeDir) {
                    try {
                        return bound.ensureCollection(relativeDir);
                    } catch (IOException e) {
                        throw new DavException(e);
                    }
                }

                @Override
                public boolean put(String remotePathToWrite, File localFile) {
                    try {
                        return bound.put(remotePathToWrite, localFile);
                    } catch (IOException e) {
                        throw new DavException(e);
                    }
                }
            }, remoteRoot, remotePath, preview, previewLength);
        } catch (Throwable t) {
            logW("event=preview_cloud_upload_failed path=" + remotePath, t);
        } finally {
            if (client != null) {
                try {
                    client.close();
                } catch (Throwable ignored) {
                    // 关连接失败不影响已写完的字节
                }
            }
        }
    }

    /**
     * 试取一次云端预览：成功（且大小合理）返回 {@code true}，其它一切都是 {@code false}。
     *
     * <p>调用方必须把 {@code false} 当成"云端没有预览"继续下原图 —— 不丢图是硬约束；
     * 404/410（云端确实没有）与网络错误在这里不区分处理结果，只影响日志。
     */
    public static boolean fetchPreview(Fetcher fetcher, String remotePath, File destination,
            long originalLength) {
        if (fetcher == null || remotePath == null || destination == null) {
            return false;
        }
        try {
            fetcher.fetch(remotePath, destination);
        } catch (Throwable failure) {
            if (isMissingPreview(failure)) {
                logI("event=preview_cloud_miss remote=" + remotePath + " reason=absent");
            } else {
                logI("event=preview_cloud_miss remote=" + remotePath + " reason=" + failure);
            }
            return false;
        }
        long length = destination.isFile() ? destination.length() : 0L;
        if (!shouldAcceptPreview(length, originalLength)) {
            logI("event=preview_cloud_miss remote=" + remotePath + " reason=bad_payload bytes="
                    + length + " original=" + originalLength);
            return false;
        }
        return true;
    }

    /**
     * 这次补齐下载要不要走"仅下预览"。
     *
     * <p>四个条件缺一不可：用户显式打开 {@code restore_preview_only}；模块瘦身总开关开着
     * （关掉瘦身就没有预览生态，也没有意义去取别人的预览）；不是自动补齐（自动补齐要的是
     * 原图）；不是高清/原图请求。扩展名再限一次 {@code jpg/jpeg/heic/heif} —— 只有这些容器
     * 会被原地瘦身写成预览，其它格式在 {@code .mgs-previews} 里根本不会有文件，去问一次
     * 只多花一个往返。
     */
    public static boolean shouldTryPreviewOnly(Config config, boolean autoDownload,
            boolean highQualityRequested, String fileName) {
        if (config == null || !config.isRestorePreviewOnly() || !config.isSlimEnabled()) {
            return false;
        }
        if (autoDownload || highQualityRequested) {
            return false;
        }
        return InplaceSlimPolicy.canOverwriteInPlace(fileName);
    }

    /** 这次失败是不是"云端没有预览"（404/410）。沿 cause 链找，带上限防止自引用。 */
    public static boolean isMissingPreview(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof WebDavClient.HttpStatusException) {
                int code = ((WebDavClient.HttpStatusException) current).code;
                return code == 404 || code == 410;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 预览直下失败之后要不要回退原图：**任何**失败都要回退。
     *
     * <p>保留成函数而不是在调用点写死 {@code true}，是为了让"绝不因为预览缺失而丢图"
     * 这条承诺在单测里可被指名验证。
     */
    public static boolean shouldFallBackToOriginal(Throwable failure) {
        return true;
    }

    private static ThreadFactory daemonThreads() {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "mgs-preview-cloud-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** 运行时异常包装：接口不能声明 IOException，upload 又会统包 Throwable。 */
    private static final class DavException extends RuntimeException {
        DavException(IOException cause) {
            super(cause);
        }
    }

    private static void logI(String message) {
        try {
            Logger.i(message);
        } catch (Throwable ignored) {
            // 单测/无框架环境里日志不可用时不能影响主流程
        }
    }

    private static void logW(String message, Throwable failure) {
        try {
            Logger.w(message, failure);
        } catch (Throwable ignored) {
            // 同上
        }
    }
}
