package com.tongluosao.gallerysync.core;


import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极简 WebDAV 客户端：MKCOL / PUT / HEAD / OPTIONS / DELETE / PROPFIND，零第三方依赖。
 * 运行在相册进程内，不引入 OkHttp 是为了避免与宿主自带版本冲突并控制模块体积。
 *
 * <p>为什么自己发 HTTP 而不用 {@code HttpURLConnection}：Android 的实现
 * （com.android.okhttp）对请求方法有硬白名单 [OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH]，
 * MKCOL 与 PROPFIND 会在 setRequestMethod 阶段直接抛 ProtocolException，请求根本发不出去。
 * 而"让服务器建目录"必须有 MKCOL —— 用 {@code PUT <dir>/} 代替是不行的：OpenList 挂网盘时它
 * 建出来的是一个 0 字节同名文件，把真目录的路径永久挡死（实测挡死后写文件 404、建子目录 405）。
 *
 * <p>第二个好处是明文 HTTP 不再受平台拦截：targetSdk 28+ 的
 * {@code CleartextURLFilter} 做在平台 HTTP 栈里，而上传跑在相册进程、用的是相册那份
 * network_security_config（4.3.1.6 实测禁明文），模块的 manifest 在那个进程里不被读取。
 * 换自己的出口既绕开了拦截，也一点不碰相册声明的安全边界 —— 反射去改宿主策略不做。
 *
 * <p>TLS 不自己实现：https 用平台 {@code SSLSocketFactory}（系统信任库）包一层，
 * 并在握手前显式开启 {@code endpointIdentificationAlgorithm=HTTPS}，
 * 证书链校验与域名核对仍由平台完成。这一步不能省 —— 裸 SSLSocket 默认**不做**域名核对，
 * 少了它就等于把校验关掉，任何证书都能连上。
 *
 * <p>连接默认复用（HTTP/1.1 keep-alive）。一个文件要发 PUT + HEAD（必要时再 PROPFIND），
 * 一条连接一个请求的话，每张照片都要付两三次 TCP+TLS 握手；上次备份慢主要就慢在这里。
 * 复用的前提是每次都得把响应体排空，否则下一条响应会从半截开始读。排不掉的情况
 * （分块传输、没给 Content-Length、服务器说 close）就当场关掉重新开，不硬凑。
 *
 * <p>不跟随重定向，服务器要重定向就按"复核判不了"处理。
 */
public final class WebDavClient {

    private static final int CONNECT_TIMEOUT = 15_000;
    /** 读超时的固定部分：从写完请求到拿到状态行，正常服务器几秒内一定回 */
    private static final int READ_TIMEOUT_BASE = 30_000;
    /** 读超时按请求体上浮的分母：相当于给 64KB/s 的下限吞吐留够时间 */
    private static final int READ_TIMEOUT_PER_BYTE_MS = 64;
    /**
     * 读超时的上限。
     *
     * <p>2026-10-06 从 10 分钟提到 30 分钟：这里卡的其实是"请求体发完之后，等服务器回第一个字节"。
     * 挂载型后端要把整个请求体转存到网盘（移动云盘那条链路是异步落盘），1.3GB 这种量级处理几分钟
     * 很正常；而反向代理那一层此前只有 60s，用户已在 nginx 上把超时调到 **1800s**。
     * 客户端若还停在 600s，就会变成新的瓶颈 —— 明明服务器愿意等，我们先判超时，
     * 而一次失败要重发整个请求体。两边取同一个数，30 分钟。
     *
     * <p>注意它只作用于**读**（`Socket.setSoTimeout`）：发送请求体那一段不受它管，
     * 所以调大不会让"传一半卡住"的项更难退出。
     */
    private static final int READ_TIMEOUT_MAX = 3_600_000;

    /**
     * PUT 发完请求体、等服务器落盘/回响应那一段的读超时下限。
     *
     * <p>为什么单独抬一条：{@link #READ_TIMEOUT_BASE} 的 30 秒原本是给"读数据块"定的，
     * 但 PUT 发完请求体之后那次响应读走的是同一个 {@code SO_TIMEOUT}。真机审计里成功的
     * PUT 有 36/123 次响应等待 ≥15 秒、11/123 次 ≥25 秒，22 次失败全部停在 read≈30000ms ——
     * 也就是说，一台 30 秒后才回 201 的服务器，会让这一项"字节明明已经传完"却记成失败。
     * 120 秒 + 按体积增长的预算才是"等落盘"的合理量级。
     */
    private static final int PUT_RESPONSE_WAIT_MIN_MS = 120_000;
    /** 失败响应只取开头这么多字节进日志，够看清原因又不会把整页 HTML 灌进去 */
    private static final int DETAIL_LIMIT = 240;
    /**
     * 落盘复核的次数与间隔。
     *
     * <p>挂载型存储（OpenList 挂网盘）写进去是异步的：PUT 回 2xx 之后立刻问，
     * 有相当比例会问不到 —— 真机上表现为同一批文件里几个固定的小文件反复
     * "PUT returned 2xx but the server has no such file"，重传 7 次仍然失败。
     * 隔一小会儿再问两轮，就能把"还没来得及落盘"和"服务器根本没写"分开。
     * 代价只在复核失败时付，正常路径一次都不等。
     *
     * <p>窗口长度是**按真机实测放大的**：早先是 3 轮 × 800ms（约 2.4 秒），而 2026-10-06 实测
     * 同一条链路 40 分钟内 `no such file` 251 次、只成功 225 项，且其中一例（
     * `IMG_20260625_183844.jpg`，expected=157142）在 PC 侧独立复核时**确实存在于远端、
     * 长度分毫不差** —— 也就是"其实写成功了却被判失败"。2.4 秒对这条链路的落盘可见延迟太短，
     * 现在逐级拉长到约 44 秒（1s→3s→10s→30s），且**只在还没落盘时才会等满**。
     */
    private static final int VERIFY_ATTEMPTS = 5;
    private static final long[] VERIFY_RETRY_DELAYS = {1_000L, 3_000L, 10_000L, 30_000L};
    /**
     * 解析失败时的重试次数与间隔。
     *
     * <p>代理 VPN 掐住每网络解析器时，NODATA 常常是一次性的；短暂重试能捞回相当一部分。
     * 三次之间共等 1.5 秒 —— 队列本来就在退避，这点等待比整项失败便宜得多。
     */
    private static final int RESOLVE_ATTEMPTS = 3;
    private static final long RESOLVE_RETRY_DELAY = 700L;
    /**
     * 请求地址（baseUrl + path）→ {直链, 过期时刻}。
     *
     * <p>存活时间由 {@link DirectLinkPolicy#ttlFor(long)} 按对象大小给（见
     * {@link #cacheDirectUrl(String, String, long)}）：小对象短、大对象长。
     *
     * <p>OpenList 这类服务端对每个 Range 请求都先回一次 302 跳转到对象存储的签名直链。手机上
     * 这一跳要额外做一次 DNS + TCP + TLS，播放时的"第一个字节"几乎全花在这上面（实测 4.4 秒）。
     * 直链本身带上签名与过期时间，短时间内重复使用是安全的；过期或被拒时下面会把缓存踢掉，
     * 下一次请求自然退回服务器换新直链。
     */
    private static final Map<String, String[]> sDirectUrls = new ConcurrentHashMap<>();
    /** 直链 → 它最初来自哪个请求地址，用于失效时反查。 */
    private static final Map<String, String> sDirectSources = new ConcurrentHashMap<>();
    /**
     * 目录 → {DirectLinkPolicy.DirectoryMode.ordinal(), 过期时刻}。
     *
     * <p>为什么按<b>目录</b>记而不是按对象：同一目录下几百个对象同源，服务器对"整份 GET 是
     * 自己代理还是 302 到存储"的处置也是一致的。学一次就能决定这个目录里所有小对象要不要
     * 花一次 Range 请求去换直链 —— 发现成本因此被摊薄到"每个目录一次"。
     */
    private static final Map<String, long[]> sDirectoryModes = new ConcurrentHashMap<>();
    /** 目录判定的条目上限（目录数很少，超过就整表清空，绝不无限增长）。 */
    private static final int DIRECTORY_MODE_MAX = 256;
    /**
     * 最近一次 {@link #get} 是否走的是缓存的 302 签名直链。
     *
     * <p>停滞看门狗要靠它决定处置：直链停滞 = "作废直链、退回 WebDAV 路径再试一次"，
     * 标准路径停滞 = 直接关连接按失败记账。不能只看缓存里有没有条目 —— 直链可能在
     * 本次传输中途就被内部回落掉了。
     */
    private volatile boolean mLastGetUsedDirectUrl;
    /**
     * 最近一次 {@link #get} 的体是从哪条直链路子拿到的：{@code "cache"}（命中直链缓存，
     * 零跳）或 {@code "redirect"}（主域 302 后直连存储，一跳）；没走直链时为 null。
     *
     * <p>只用于日志：两种都是"体从存储直接下来"，跟"主域代理整份体"是两种量级的速度，
     * 统计直链占比时必须分开看。</p>
     */
    private volatile String mLastDirectVia;
    /**
     * 最近一次 {@link #get} 是否真的被 302 跳转过（不论跳转后用的是直链还是缓存）。
     *
     * <p>它只用来学"这个目录的整份 GET 到底走哪条路"：302 过就说明主域不代理体，
     * 以后不必再花 Range 请求去探直链；没 302 就说明体是从主域慢慢流下来的，
     * 那才值得探。判据是**服务器实际怎么答的**，不是我们怎么配的。
     */
    private volatile boolean mLastGetFollowedRedirect;
    /**
     * 最近一次 {@link #get} 里，直链探测是否真的连上过主域主机。
     *
     * <p>只服务于一个老判据："这条 GET 失败时值不值得换连接再试一次"。原来的判据是
     * {@code mSocket != null}（连已经热着，断了重连大概率能成）。探测会把连接故意关掉，
     * 但它同时也证明了主机可达 —— 所以"连上过"要算进这个判据，否则第一次走探测的对象
     * 一旦失败就少了一次重试机会。
     */
    private volatile boolean mProbeReachedServer;
    /**
     * 本次 {@link #get} 真正在读字节的派生连接（302 跳转后的存储客户端 / 直链客户端）。
     *
     * <p>它们各自持有自己的 socket，不在本实例的 {@code mSocket} 上。看门狗要中止"这一条
     * 传输"时只会调本实例的 {@link #close()} —— 不把子连接一起关掉，阻塞的读仍然会挂到
     * {@code READ_TIMEOUT_MAX}（真机 22 条 {@code stalled} 的现场就是这样：连接被关了，
     * socket 却还在读）。
     */
    private volatile WebDavClient mActiveChildClient;
    /**
     * 目录列表（PROPFIND Depth 1）响应体的上限。
     *
     * <p>默认那点额度（{@link #DETAIL_LIMIT} 级别）只够看错误原因，拿它列目录会被截断成
     * 半个 XML，解析出的名字是残缺的 —— 而"没看见这个名字"会让调用方把已经备份过的文件
     * 再传一遍。
     *
     * <p>**256KB 曾经是个错的上限（2026-10-06 实测）**：一条 {@code <D:response>} 里的
     * href + resourcetype + getcontentlength + getlastmodified 约 300~400 字节，
     * 于是 256KB 只够约 700 项；而真机上 {@code DCIM/Camera} 一个目录就有 **3257 个对象**
     * （PROPFIND 响应 1MB 量级）。后果是**在最大的那个相册里 {@code list()} 永远返回 null**，
     * "远端已有同名就跳过"这条优化一次都没生效过（日志里
     * {@code upload_skip_remote_exists} 计数恒为 0），每个已备份的文件每轮同步都要重传一遍 ——
     * 那个 1.35GB 的视频就是这么被反复重发、每次烧掉整份上行。
     * 现在给到 8MB（约 2 万项），并保留"顶到额度就判截断"的自保：宁可退回逐文件判断，
     * 也不拿半份名单当全部。
     */
    private static final int LIST_BODY_LIMIT = 8 * 1024 * 1024;
    /** 列目录分块响应中断时，换新连接重试一次。 */
    private static final int LIST_INCOMPLETE_RETRIES = 1;
    private static final String PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<propfind xmlns=\"DAV:\"><prop><getcontentlength/><resourcetype/>"
                    + "<getlastmodified/></prop></propfind>";
    /**
     * RFC 4331 配额查询的请求体。
     *
     * <p>只问配额这两个属性：列目录那套 {@link #PROPFIND_BODY} 会被服务器当作普通 PROPFIND
     * 处理，响应里既没有 quota 属性，还要多传一份 resourcetype/lastmodified。
     *
     * <p>前缀 {@code D:} 是任务书里给的形状，但 XML 命名空间必须显式声明
     * （{@code xmlns:D="DAV:"}）—— 裸用未声明的前缀在严格服务器上会被判 400，
     * 那样"某些服务器看不到容量"就会变成一个假缺陷。声明一次只多几十字节。
     */
    private static final String QUOTA_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:quota-available-bytes/>"
                    + "<D:quota-used-bytes/></D:prop></D:propfind>";
    /** 配额响应的留存上限：一个 propstat 几百字节，64KB 足够，又不会为它留出列目录那种额度 */
    private static final int QUOTA_BODY_LIMIT = 64 * 1024;
    /** 命名空间前缀由服务器决定（OpenList 用 D:，别的用 d: 或没有），只认标签名 */
    private static final Pattern CONTENT_LENGTH = Pattern.compile(
            "<[A-Za-z0-9]*:?getcontentlength[^>]*>\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_FOUND_STATUS = Pattern.compile(
            "<D:status>[^<]*404", Pattern.CASE_INSENSITIVE);
    /** PROPFIND 响应里每一条 resource 的 href；前缀同样由服务器决定 */
    private static final Pattern HREF = Pattern.compile(
            "<[A-Za-z0-9]*:?href[^>]*>(.*?)</[A-Za-z0-9]*:?href>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /**
     * 把一个 {@code <response>} 整块切出来。
     *
     * <p>必须整块切：目录列表里每条 response 都带自己的 {@code getcontentlength}，
     * 拿整份 XML 去抓第一个长度，会把所有文件都算成第一个的大小 —— 下载侧据此判
     * "大小一样就不用下"就会漏文件。
     */
    private static final Pattern RESPONSE = Pattern.compile(
            "<[A-Za-z0-9]*:?response[^>]*>(.*?)</[A-Za-z0-9]*:?response>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** 多状态根节点必须完整闭合；断流的 XML 不能当作完整目录名单。 */
    private static final Pattern MULTISTATUS_END = Pattern.compile(
            "</[A-Za-z0-9]*:?multistatus\\s*>", Pattern.CASE_INSENSITIVE);
    /** 最后修改时间；下载侧用它跟本地文件的 mtime 比对 */
    private static final Pattern LAST_MODIFIED = Pattern.compile(
            "<[A-Za-z0-9]*:?getlastmodified[^>]*>([^<]+)",
            Pattern.CASE_INSENSITIVE);

    private final String mBaseUrl;
    private final String mAuthHeader;
    private final boolean mPlainHttp;
    private final boolean mSecure;

    /** Positive directory resolutions live briefly so a busy album is listed only once. */
    private static final long DIRECTORY_CACHE_TTL_MS = 60_000L;
    private static final int DIRECTORY_CACHE_MAX = 128;
    private final Map<String, CachedDirectory> mDirectoryCache = new HashMap<>();

    /** 复用中的连接三件套，同一个客户端连发多个请求时它们一直在；断了就一起置空 */
    private volatile Socket mSocket;
    /** Socket under connect/TLS handshake, visible so a range handle can cancel setup too. */
    private volatile Socket mPendingSocket;
    private OutputStream mOut;
    private BufferedReader mReader;

    /**
     * 只给"上传前探测"那条连接用的元数据读超时覆盖（毫秒，0 = 不覆盖，走
     * {@link WebDavTimeoutPolicy} 的 90 秒预算）。
     *
     * <p>为什么需要（真机 2026-12，平板 824d7c6a）：探测在 {@link UploadQueue} 里有硬截止，
     * 而 {@code Future.cancel(true)} **打断不了阻塞中的 socket 读** —— 线程会一直卡到元数据
     * 那个 90 秒读超时（还要换连接重试一次，最坏 180 秒）。探测池只有一两条线程，一条慢
     * PROPFIND 就等于整池卡死。把探测连接的读超时压到"硬截止 + 一点余量"（九十秒 → 十秒），
     * 池线程就会在 worker 放弃之后一两秒内自己超时退出，把线程还给池子。
     *
     * <p>只能由探测那条连接自己设置：上传/复核/账本自检都靠 90 秒那份预算跑慢后端。
     */
    private volatile int mMetaReadTimeoutMs;

    /**
     * 解析结果的缓存。
     *
     * <p>目标 host 在一次备份里不会变，但每建一条连接都要解析一次域名。
     * 真机上遇到过解析抖动：同一时刻 adb shell 解析 15/15 全通、TCP 443 可达，
     * 相册进程里却连续抛 UnknownHostException（Java 把 EAI_AGAIN 也报成这个），
     * 整个队列因此空转。解析成功一次就记住地址，后续重连直接用 IP，
     * 抖动就再也影响不到已经在跑的这一轮。
     */
    private String mResolvedHost;
    private InetAddress mResolvedAddress;

    /**
     * 请求体发送进度回调。挂在实例上而不是改成 {@code put()} 的参数：每个 worker 各持一个
     * 客户端、且同一时刻只服务一个任务，实例字段天然就绑定了"当前在传的是哪一项"，
     * 不必把回调一路穿过 {@code send/exchange} 的签名。
     */
    public interface ProgressListener {
        /**
         * @param sent 已写进 socket 的字节（不含响应） @param total 本次请求体的总字节
         * @throws IOException 抛出去就**中止这次发送**。这是"在传的大文件要立刻收手"的出口：
         *                     热重载换代时旧队列已经被 shutdown，它没有理由再把剩下的几百 MB
         *                     推上去（真机上见过新旧两代各传一遍同一个 1.3GB 文件，
         *                     服务端对同一路径回 423 Locked）。每 64KB 回调一次，
         *                     所以中止的粒度是 64KB，不是"等整个请求体传完"。
         */
        void onProgress(long sent, long total) throws IOException;
    }

    /** worker 线程写、自己读，跨线程可见性用 volatile */
    private volatile ProgressListener mProgressListener;

    public void setProgressListener(ProgressListener listener) {
        mProgressListener = listener;
    }

    public WebDavClient(String baseUrl, String username, String password) {
        this(baseUrl, buildAuthHeader(username, password));
    }

    WebDavClient(String baseUrl, String authorization) {
        mBaseUrl = trimTrailingSlash(baseUrl);
        mAuthHeader = authorization;
        mPlainHttp = mBaseUrl.regionMatches(true, 0, "http://", 0, 7);
        mSecure = mBaseUrl.regionMatches(true, 0, "https://", 0, 8);
    }

    /**
     * Open one independently connected HTTP byte range for video playback or seeking.
     * Closing the returned response closes its socket, including while a read is blocked.
     * This path never writes a local file and is deliberately separate from full-file download
     * and hash verification.
     */
    public RangeResponse streamRange(String remotePath, long start, long endInclusive)
            throws IOException {
        return newRangeCall(remotePath, start, endInclusive).open();
    }

    /** Resolve the current object from DAV. A cached signed link can still serve
     * the previous revision after a successful PUT. */
    RangeResponse streamOriginal(String remotePath, long expectedSize) throws IOException {
        if (remotePath == null || remotePath.isEmpty() || expectedSize <= 0L) {
            throw new IOException("invalid original verification request");
        }
        WebDavClient isolated = new WebDavClient(mBaseUrl, mAuthHeader);
        URL url = new URL(isolated.mBaseUrl + encodePath(remotePath));
        if (!"https".equalsIgnoreCase(url.getProtocol()) && !"http".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("unsupported WebDAV URL scheme");
        }
        return new RangeCall(isolated, url, 0L, expectedSize - 1L, true).open();
    }

    /**
     * Create a cancellable range operation. Register the returned handle before calling open()
     * when an owner must be able to cancel connection setup as well as an active body read.
     */
    public RangeCall newRangeCall(String remotePath, long start, long endInclusive)
            throws IOException {
        if (remotePath == null || remotePath.isEmpty()) {
            throw new IllegalArgumentException("remotePath must not be empty");
        }
        if (start < 0L || endInclusive < start) {
            throw new IllegalArgumentException("invalid byte range");
        }
        WebDavClient isolated = new WebDavClient(mBaseUrl, mAuthHeader);
        URL url = new URL(isolated.mBaseUrl + encodePath(remotePath));
        String protocol = url.getProtocol();
        if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))) {
            throw new IOException("unsupported WebDAV URL scheme");
        }
        String cached = cachedDirectUrl(url.toString());
        if (cached != null) {
            try {
                URL direct = new URL(cached);
                String directProtocol = direct.getProtocol();
                if ("http".equalsIgnoreCase(directProtocol)
                        || "https".equalsIgnoreCase(directProtocol)) {
                    String origin = directProtocol + "://" + direct.getAuthority();
                    // 签名直链自带授权，不能再带 WebDAV 的凭据（跨域，带了反而会被拒）。
                    WebDavClient directClient = new WebDavClient(origin, null);
                    return new RangeCall(directClient, direct, start, endInclusive);
                }
            } catch (IOException ignored) {
                // 地址坏了就当没缓存
            }
            invalidateDirectUrl(cached);
        }
        return new RangeCall(isolated, url, start, endInclusive);
    }

    /** 记住一次 302 跳转的目的地址，供后续请求直接复用（大小未知，按默认 TTL）。 */
    static void cacheDirectUrl(String requestUrl, String directUrl) {
        cacheDirectUrl(requestUrl, directUrl, -1L);
    }

    /**
     * 记住一次 302 跳转的目的地址，存活时间按对象大小取。
     *
     * <p>直链的发现成本对每个对象都要付一次，所以**任何** GET 都该把它记下来：
     * 整份下载记下来，紧接着的字节复核/旁车读就能直接连存储；重试、断点重来也走快路。
     *
     * @param objectSize 对象大小；{@code < 0} 表示未知。0 字节对象不缓存（见
     *                   {@link DirectLinkPolicy#ttlFor(long)}）
     */
    static void cacheDirectUrl(String requestUrl, String directUrl, long objectSize) {
        if (requestUrl == null || directUrl == null || requestUrl.equals(directUrl)) {
            return;
        }
        long ttlMs = DirectLinkPolicy.ttlFor(objectSize);
        if (ttlMs <= 0L) {
            return;
        }
        long expiresAt = System.currentTimeMillis() + ttlMs;
        sDirectUrls.put(requestUrl, new String[] {directUrl, Long.toString(expiresAt)});
        sDirectSources.put(directUrl, requestUrl);
    }

    /** 取仍然有效的直链；没有或已过期返回 null。 */
    static String cachedDirectUrl(String requestUrl) {
        if (requestUrl == null) {
            return null;
        }
        String[] entry = sDirectUrls.get(requestUrl);
        if (entry == null || entry.length < 2) {
            return null;
        }
        long expiresAt;
        try {
            expiresAt = Long.parseLong(entry[1]);
        } catch (NumberFormatException e) {
            sDirectUrls.remove(requestUrl);
            return null;
        }
        if (System.currentTimeMillis() >= expiresAt) {
            sDirectUrls.remove(requestUrl);
            sDirectSources.remove(entry[0]);
            return null;
        }
        return entry[0];
    }

    /**
     * 取一条仍然有效的直链缓存（连过期时刻一起给判据用）；没有或已过期返回 null。
     *
     * <p>{@link DirectLinkPolicy#shouldTryDirect(long, DirectLinkPolicy.CachedEntry)} 要的是
     * "缓存活着吗"，而不是"缓存里有什么"，所以不能只拿地址。
     */
    static DirectLinkPolicy.CachedEntry liveDirectEntry(String requestUrl) {
        String cached = cachedDirectUrl(requestUrl);
        if (cached == null) {
            return null;
        }
        String[] entry = sDirectUrls.get(requestUrl);
        long expiresAt = 0L;
        if (entry != null && entry.length >= 2) {
            try {
                expiresAt = Long.parseLong(entry[1]);
            } catch (NumberFormatException ignored) {
                expiresAt = 0L;
            }
        }
        return new DirectLinkPolicy.CachedEntry(cached, expiresAt);
    }

    /**
     * 作废一条远端路径的直链缓存，供"这次传输停滞了"的调用方使用。
     *
     * <p>看门狗判定停滞时调用它：直链只是省一次握手，它坏了不代表远端没有这个对象，
     * 下一次 {@link #get} 必须退回原始 WebDAV 路径重新换一条直链，而不是继续拿这条
     * 挂住的签名地址重试（那只会再挂一次）。
     *
     * @param reason 进日志的稳定标识（{@code stalled} / {@code timeout} 一类）
     * @return 是否真的存在一条直链缓存被作废
     */
    public boolean invalidateCachedDirectUrl(String remotePath, String reason) {
        if (remotePath == null || remotePath.isEmpty()) {
            return false;
        }
        try {
            URL url = new URL(mBaseUrl + encodePath(remotePath));
            String requestUrl = url.toString();
            boolean hadDirect = cachedDirectUrl(requestUrl) != null;
            invalidateDirectUrl(requestUrl);
            if (hadDirect) {
                Logger.w("event=direct_url_invalidated reason="
                        + (reason == null || reason.isEmpty() ? "unknown" : reason)
                        + " path=" + url.getPath());
            }
            return hadDirect;
        } catch (IOException e) {
            // 地址本身拼不出来：没有直链可作废，也不影响调用方的重试
            return false;
        }
    }

    /** 最近一次 {@code get()} 是否走了签名直链（停滞处置据此决定"先退直链"还是直接中止）。 */
    public boolean lastGetUsedDirectUrl() {
        return mLastGetUsedDirectUrl;
    }

    /** 直链失效（过期签名、被拒）时同时清掉正反两张表。 */
    static void invalidateDirectUrl(String url) {
        if (url == null) {
            return;
        }
        String source = sDirectSources.remove(url);
        if (source != null) {
            sDirectUrls.remove(source);
        }
        String[] entry = sDirectUrls.remove(url);
        if (entry != null && entry.length > 0) {
            sDirectSources.remove(entry[0]);
        }
    }

    private RangeResponse streamRange(URL url, String authorization, long start,
            long endInclusive, int redirectsLeft, RangeCall call) throws IOException {
        call.setActiveClient(this);
        if (call.isClosed()) {
            throw new IOException("range request was cancelled");
        }
        String host = url.getHost();
        int port = url.getPort() < 0 ? url.getDefaultPort() : url.getPort();
        String target = url.getFile().isEmpty() ? "/" : url.getFile();
        try {
            Socket socket = connect(host, port, call);
            socket.setSoTimeout(READ_TIMEOUT_MAX);
            String range = call.wholeObject ? null : "bytes=" + start + "-" + endInclusive;
            mOut.write(requestHead("GET", host, port, target, null, null, 0L,
                    -1, null, null, range));
            mOut.flush();

            Head head = readHead();
            if (head.code == 301 || head.code == 302 || head.code == 303
                    || head.code == 307 || head.code == 308) {
                if (redirectsLeft <= 0) {
                    throw new IOException("range redirect limit exceeded");
                }
                URL next = downloadRedirect(url, head.location);
                String nextAuthorization = sameOrigin(url, next) ? authorization : null;
                cacheDirectUrl(url.toString(), next.toString());
                close(); // The redirect body is intentionally discarded.
                String origin = next.getProtocol() + "://" + next.getAuthority();
                WebDavClient redirected = new WebDavClient(origin, nextAuthorization);
                return redirected.streamRange(next, nextAuthorization, start, endInclusive,
                        redirectsLeft - 1, call);
            }
            if (head.code != 206 && !(call.wholeObject && head.code == 200)) {
                // 直链过期/被拒时把缓存踢掉，下一次请求退回服务器换新直链。
                invalidateDirectUrl(url.toString());
                throw new IOException("range request failed code=" + head.code);
            }
            ContentRange parsed = null;
            if (head.code == 206) {
                parsed = parseContentRange(head.contentRange);
                if (parsed == null || parsed.start != start || parsed.end > endInclusive
                        || (head.contentLength >= 0L
                            && head.contentLength != parsed.end - parsed.start + 1L)) {
                    throw new IOException("invalid range response");
                }
            }
            if (call.isClosed()) {
                throw new IOException("range request was cancelled");
            }
            return new RangeResponse(this, head.code, head.contentLength, head.contentType,
                    head.contentRange, parsed == null ? -1L : parsed.start,
                    parsed == null ? -1L : parsed.end, parsed == null ? -1L : parsed.total,
                    mReader, head.chunked, call);
        } catch (IOException | RuntimeException e) {
            close();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw e;
        }
    }

    private static ContentRange parseContentRange(String value) {
        if (value == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$")
                .matcher(value.trim());
        if (!matcher.matches()) {
            return null;
        }
        long start = parseLong(matcher.group(1));
        long end = parseLong(matcher.group(2));
        long total = "*".equals(matcher.group(3)) ? -1L : parseLong(matcher.group(3));
        if (start < 0L || end < start || (total >= 0L && end >= total)) {
            return null;
        }
        return new ContentRange(start, end, total);
    }

    private static final class ContentRange {
        final long start;
        final long end;
        final long total;

        ContentRange(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    /** One-shot cancellable operation, including DNS/connect/TLS/header wait and body streaming. */
    public static final class RangeCall implements AutoCloseable {
        private final WebDavClient firstClient;
        private final URL firstUrl;
        private final long start;
        private final long endInclusive;
        private volatile WebDavClient activeClient;
        private volatile RangeResponse response;
        private volatile boolean closed;
        private boolean opened;

        private final boolean wholeObject;

        private RangeCall(WebDavClient firstClient, URL firstUrl, long start, long endInclusive) {
            this(firstClient, firstUrl, start, endInclusive, false);
        }

        private RangeCall(WebDavClient firstClient, URL firstUrl, long start, long endInclusive,
                boolean wholeObject) {
            this.wholeObject = wholeObject;
            this.firstClient = firstClient;
            this.firstUrl = firstUrl;
            this.start = start;
            this.endInclusive = endInclusive;
            this.activeClient = firstClient;
        }

        public RangeResponse open() throws IOException {
            synchronized (this) {
                if (closed) throw new IOException("range request was cancelled");
                if (opened) throw new IOException("range request can only be opened once");
                opened = true;
            }
            RangeResponse openedResponse = firstClient.streamRange(firstUrl,
                    firstClient.mAuthHeader, start, endInclusive, 5, this);
            synchronized (this) {
                if (closed) {
                    openedResponse.close();
                    throw new IOException("range request was cancelled");
                }
                response = openedResponse;
            }
            return openedResponse;
        }

        private void setActiveClient(WebDavClient client) {
            activeClient = client;
            if (closed) client.close();
        }

        private boolean isClosed() {
            return closed;
        }

        private synchronized void responseClosed(RangeResponse closedResponse) {
            if (response == closedResponse) response = null;
            closed = true;
        }

        @Override
        public void close() {
            RangeResponse currentResponse;
            WebDavClient currentClient;
            synchronized (this) {
                if (closed) return;
                closed = true;
                currentResponse = response;
                currentClient = activeClient;
                response = null;
            }
            if (currentResponse != null) currentResponse.closeFromCall();
            else if (currentClient != null) currentClient.close();
        }
    }

    /** One range response and the connection which owns it. Always close after use. */
    public static final class RangeResponse implements AutoCloseable {
        public final int statusCode;
        /** -1 when the server did not send Content-Length. */
        public final long contentLength;
        public final String contentType;
        public final String contentRange;
        /** Parsed values from Content-Range; all are -1 for a non-range response. */
        public final long rangeStart;
        public final long rangeEnd;
        public final long resourceLength;
        private final WebDavClient owner;
        private final RangeCall call;
        private final InputStream body;
        private final AtomicBoolean closed = new AtomicBoolean();

        private RangeResponse(WebDavClient owner, int statusCode, long contentLength,
                String contentType, String contentRange, long rangeStart, long rangeEnd,
                long resourceLength, BufferedReader reader, boolean chunked, RangeCall call) {
            this.owner = owner;
            this.statusCode = statusCode;
            this.contentLength = contentLength;
            this.contentType = contentType;
            this.contentRange = contentRange;
            this.rangeStart = rangeStart;
            this.rangeEnd = rangeEnd;
            this.resourceLength = resourceLength;
            this.call = call;
            this.body = chunked
                    ? new ChunkedReaderInputStream(reader, this)
                    : new ReaderInputStream(reader, contentLength, this);
        }

        public InputStream body() {
            return body;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            owner.close();
            call.responseClosed(this);
        }

        private void closeFromCall() {
            if (closed.compareAndSet(false, true)) owner.close();
        }
    }

    /** Converts the existing ISO-8859-1 response reader back to its original bytes. */
    private static class ReaderInputStream extends InputStream {
        final BufferedReader reader;
        final RangeResponse response;
        long remaining;
        boolean closed;

        ReaderInputStream(BufferedReader reader, long contentLength, RangeResponse response) {
            this.reader = reader;
            this.remaining = contentLength;
            this.response = response;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (closed) {
                throw new IOException("range stream is closed");
            }
            if (target == null) {
                throw new NullPointerException("target");
            }
            if (offset < 0 || length < 0 || length > target.length - offset) {
                throw new IndexOutOfBoundsException();
            }
            if (length == 0) {
                return 0;
            }
            if (remaining == 0L) {
                return -1;
            }
            int wanted = remaining < 0L ? length : (int) Math.min(length, remaining);
            char[] chars = new char[Math.min(wanted, 16 * 1024)];
            int count = reader.read(chars, 0, chars.length);
            if (count < 0) {
                if (remaining > 0L) {
                    throw new EOFException("range response ended early");
                }
                return -1;
            }
            for (int i = 0; i < count; i++) {
                target[offset + i] = (byte) chars[i];
            }
            if (remaining > 0L) {
                remaining -= count;
            }
            return count;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                response.close();
            }
        }
    }

    private static final class ChunkedReaderInputStream extends InputStream {
        private final BufferedReader reader;
        private final RangeResponse response;
        private long chunkRemaining;
        private boolean needChunkTerminator;
        private boolean done;
        private boolean closed;

        ChunkedReaderInputStream(BufferedReader reader, RangeResponse response) {
            this.reader = reader;
            this.response = response;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (closed) {
                throw new IOException("range stream is closed");
            }
            if (length == 0) {
                return 0;
            }
            if (done) {
                return -1;
            }
            if (needChunkTerminator) {
                String terminator = reader.readLine();
                if (terminator == null || !terminator.isEmpty()) {
                    throw new IOException("invalid chunk terminator");
                }
                needChunkTerminator = false;
            }
            if (chunkRemaining == 0L) {
                String sizeLine = reader.readLine();
                if (sizeLine == null) {
                    throw new EOFException("chunked range ended early");
                }
                int semicolon = sizeLine.indexOf(';');
                String size = (semicolon < 0 ? sizeLine : sizeLine.substring(0, semicolon)).trim();
                try {
                    chunkRemaining = Long.parseLong(size, 16);
                } catch (RuntimeException e) {
                    throw new IOException("invalid chunk size");
                }
                if (chunkRemaining < 0L) {
                    throw new IOException("invalid chunk size");
                }
                if (chunkRemaining == 0L) {
                    String trailer;
                    while ((trailer = reader.readLine()) != null && !trailer.isEmpty()) {
                        // Trailers are intentionally ignored.
                    }
                    if (trailer == null) {
                        throw new EOFException("chunked range trailers ended early");
                    }
                    done = true;
                    return -1;
                }
            }
            int wanted = (int) Math.min(Math.min((long) length, chunkRemaining), 16 * 1024L);
            char[] chars = new char[wanted];
            int count = reader.read(chars, 0, wanted);
            if (count < 0) {
                throw new EOFException("chunked range data ended early");
            }
            for (int i = 0; i < count; i++) {
                target[offset + i] = (byte) chars[i];
            }
            chunkRemaining -= count;
            if (chunkRemaining == 0L) {
                needChunkTerminator = true;
            }
            return count;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                response.close();
            }
        }
    }

    /** 只读探测：判断服务器可达性与认证，绝不写入任何东西 */
    public int probe(String remotePath) throws IOException {
        return send("OPTIONS", remotePath, null, null, false).code;
    }

    static boolean matchesStoredSize(long reported, long expected) {
        return reported > 0L && expected > 0L && reported == expected;
    }

    /**
     * 写入是否真的落盘。移动云盘这类挂载会先回 201、再把文件丢掉，
     * 只信状态码就等于"模块以为传完了、云端一个文件都没有、相册又被拦住"。
     *
     * <p>优先使用对象级 PROPFIND，再用 HEAD 和父目录复核。
     * 只有有效的正长度才是落盘证据，0 字节或缺少长度均不能确认成功。
     */
    public boolean storedAs(String remotePath, long expectedSize) throws IOException {
        if (expectedSize <= 0L) return false;
        // 先问一次对象级 PROPFIND（0.3 秒级）：这台 OpenList 对移动客户端的 HEAD 会整条挂住
        // 十几秒，而上传后复核、旁车写入复核、空间优化前确认都走这里，HEAD 一卡全都变慢。
        // 问不出来（-1 不存在 / -2 不支持 / 0 大小未知）再走下面那条 HEAD + 父目录兜底的老路。
        long earlyPropSize = propfindSize(remotePath);
        if (matchesStoredSize(earlyPropSize, expectedSize)) {
            return true;
        }
        int headCode = -1;
        long headLength = -1L;
        int propCode = -1;
        long propSize = -1L;
        for (int attempt = 0; attempt < VERIFY_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                sleepQuietly(verifyRetryDelay(attempt));
            }

            Res head = send("HEAD", remotePath, null, null, false);
            headCode = head.code;
            headLength = head.length;
            if (head.code == 200 && head.length > 0) {
                if (matchesStoredSize(head.length, expectedSize)) {
                    return true;
                }
                // 长度对不上就继续往下用 PROPFIND 复核：HEAD 报的是"GET 会返回多大"，
                // 有些服务器在对象刚写进去时会给出还没稳定的值
            }

            // HEAD 被重定向、不给长度、或报 404 时都还不足以定论，改用 PROPFIND 问对象本身。
            // 这里必须用会抛异常的严格版本：propfind() 把超时/断连都吞成 null，而 null 在这段
            // 里的语义是"服务器不用 WebDAV 语义" —— 一次元数据超时就会被当成"判不了就按通过"，
            // 把没落盘的 PUT 记成成功。复核的方向只能是：没有证据 = 失败，交给队列重传。
            Res prop;
            try {
                prop = propfindStrict(remotePath, 0);
            } catch (IOException e) {
                Logger.w("event=verify_inconclusive expected=" + expectedSize
                        + " head=" + headCode + "/" + headLength
                        + " reason=propfind_transport detail=" + e.getMessage());
                throw e;
            }
            propCode = prop.code;
            if (prop.code == 404
                    || (prop.body != null && NOT_FOUND_STATUS.matcher(prop.body).find())) {
                continue;
            }
            if (prop.code == 401 || prop.code == 403) {
                // 鉴权被拒不是"不会答 PROPFIND"：PUT 能过、复核被拒说明这条路问不出真相
                throw new IOException("auth failed code=" + prop.code + prop.detail
                        + " path=" + remotePath);
            }
            if (prop.code >= 500 || prop.code == 429) {
                // 5xx / 限流是暂时性故障：判失败交给退避重试，别把一次 502 记成传完了
                return false;
            }
            if (prop.code != 207) {
                if (headCode == 401 || headCode == 403) return false;
                break; // 无有效长度，最后尝试父目录
            }
            propSize = contentLengthOf(prop);
            if (matchesStoredSize(propSize, expectedSize)) return true;
            if (propSize <= 0L && headCode == 200 && headLength == 0L) {
                Logger.w("event=verify_empty expected=" + expectedSize + " head_size=0 prop_size=" + propSize);
                return false;
            }
        }
        // 最后一着：问**父目录**（PROPFIND Depth 1）。
        //
        // 这台 OpenList 上有一个已被真机 + PC 双侧钉死的怪现象：**对象级**的 HEAD 与
        // PROPFIND Depth 0 会对**确实存在**的对象回 nginx 的 404 页（Content-Length: 9），
        // 而同一时刻、同一目录的 Depth 1 列目录里那个名字与大小分毫不差。
        // 证据（2026-10-06）：`IMG_20250421_132122.jpg` 的 getlastmodified 是 18:20:57，
        // 客户端 18:22:12 仍收到 404；PC 侧用**完全相同的请求形状**（同一份 PROPFIND body、
        // Depth 0、同样一条长连接的复用/老化都试过）稳定回 207 且长度相等。
        // 一天里这类误判 121 次、39 个不同路径，每一项都被判失败后**永久放弃**
        // （attempts=6 → upload_give_up delay=3600000），而远端其实躺着逐字节正确的对象。
        //
        // 为什么敢用列目录当仲裁：它本来就是模块信任的读路径 —— "远端已有同名就跳过"
        // （upload_skip_remote_exists）走的就是同一次 list()，那个 1.3GB 的视频正是被它收下的。
        // 判据仍然严格：名字相等**且**大小相等才认账；列不出来（null/截断/异常）一律不认。
        // 这不会放宽"必须先发字节再复核"那条硬约束 —— 调用方仍是先发完 body 才进来。
        long listed = listedSize(remotePath);
        if (matchesStoredSize(listed, expectedSize)) {
            Logger.i("event=verify_via_parent_listing expected=" + expectedSize + " listed=" + listed
                    + " note=absent_to_head_and_propfind_but_present_in_listing");
            return true;
        }
        if (listed == LIST_UNKNOWN) {
            // 三种问法都问不出来（连父目录都列不了）：**没有成功的证据，就不能认账**。
            // 这里刻意不学"不支持 PROPFIND 就按通过"那条松动 —— HEAD 与 PROPFIND 都给出了
            // 明确的 404，说明这台服务器是答话的、而且答的是"没有"，只是我们放不了心；
            // 而放宽成 true 会让"回 201 却不落盘"的服务器直接骗过复核（PC 回归里
            // `假写应该失败却成功` 就是被这一条放跑的）。问不出来时照实判失败、交给重试，
            // 代价只是这一项多传一遍，而错判成功的代价是"相册显示已备份、云端其实没有"。
            Logger.w("event=verify_inconclusive expected=" + expectedSize
                    + " note=listing_unavailable_not_counted");
            return false;
        }

        // 三次都问不到：把证据一起记下来，否则下次只能看到"没有这个文件"，
        // 分不清是服务器真没写、还是复核方式对它不适用。
        // raw= 里是**最后那一次 PROPFIND 收到的原始状态行与响应头**：OpenList 挂网盘时
        // 同一路径上 HEAD 会 302 到存储直链、PROPFIND 会 207，所以 404 到底是谁回的、
        // 回的是哪个 URL，只有这一串能定界。
        Logger.w("event=verify_failed expected=" + expectedSize
                + " head=" + headCode + "/" + headLength
                + " prop=" + propCode + "/" + propSize
                + " listed=" + listed
                + " raw=" + lastExchange());
        return false;
    }

    /**
     * PUT 一次；只在服务器明确说"父目录不在"（404/409）时补建目录再试一次。
     * 探测与上传必须走同一条：否则年/月目录还没建起来时，界面报"这个目录收不了文件"
     * 而真实上传其实能成。
     */
    private static final class PutResult {
        final Res response;
        final String path;

        PutResult(Res response, String path) {
            this.response = response;
            this.path = path;
        }
    }

    private PutResult putWithDirFallback(String remotePath, File file, byte[] body)
            throws IOException {
        return putWithDirFallback(remotePath, file, body, 0L);
    }

    private PutResult putWithDirFallback(String remotePath, File file, byte[] body,
            long uploadMtimeMs) throws IOException {
        String target = resolveFilePath(remotePath, true, false);
        Res res = send("PUT", target, file, body, false, -1, 0, null, null, uploadMtimeMs);
        if (res.code == 404 || res.code == 409) {
            String parent = parentOf(target);
            if (!parent.isEmpty()) {
                // A failed PUT can mean a stale cached directory name. Re-list from the root;
                // create only a component whose parent listing confirms it is absent.
                String canonicalParent = resolveCollectionPath(parent, true, true);
                if (canonicalParent != null) {
                    target = joinPath(canonicalParent, leafName(target));
                    res = send("PUT", target, file, body, false, -1, 0, null, null,
                            uploadMtimeMs);
                }
            }
        }
        return new PutResult(res, target);
    }

    private String resolveFilePath(String remotePath, boolean createParent, boolean refresh)
            throws IOException {
        String normalized = normalize(remotePath);
        int slash = normalized.lastIndexOf('/');
        if (slash <= 0) {
            return remotePath;
        }
        String parent = normalized.substring(1, slash);
        String canonicalParent = resolveCollectionPath(parent, createParent, refresh);
        if (canonicalParent == null) {
            throw new IOException("cannot resolve remote directory path=" + parent);
        }
        return joinPath(canonicalParent, normalized.substring(slash + 1));
    }

    /** Resolve a file's parent while keeping its basename byte-for-byte/case exact. */
    public String resolveExistingFilePath(String remotePath) throws IOException {
        return resolveFilePath(remotePath, false, false);
    }

    private static String leafName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** 上传文件；父目录不存在时补建目录并重试一次 */
    public boolean put(String remotePath, File localFile) throws IOException {
        long length = localFile.length();
        if (length <= 0) throw new IOException("empty upload source");
        String sha = OriginalStore.sha256(localFile);
        String actualPath = putSendResolved(remotePath, localFile);
        requireStoredAs(actualPath, length);
        if (!RemoteByteCheck.verifyComplete(this, actualPath, length, sha)) {
            throw new IOException("uploaded object failed SHA-256 verification");
        }
        return true;
    }

    /**
     * 只把请求体发出去，**不复核**。
     *
     * <p>给"发完就走"的上传队列用：PUT 的字节写进 socket 之后，界面上就已经是 100% 了，
     * 后面那几轮 HEAD/PROPFIND（最多 {@link #VERIFY_ATTEMPTS} 轮 × {@link #VERIFY_RETRY_DELAY}）
     * 是在等挂载型存储落盘，跟"这张照片传完了没有"无关，却一直占着上传通道。
     * 拆出来之后复核可以挪到别处做，通道立刻空出来去传下一项。
     *
     * <p><b>调用方必须自己复核</b>（调 {@link #storedAs} 或 {@link #requireStoredAs}），
     * 否则"回了 2xx 却没落盘"的服务器会被当成上传成功 —— 相册那边一写标记就再也不会重传，
     * 那是本模块最不能出现的结果。
     *
     * <p>同样重要的是：**发送与复核的先后顺序不能颠倒**。只做复核不做发送时，
     * 复核问到的"这个路径存在"可能来自上一轮传进去的旧文件、或别的客户端写进去的同名文件，
     * 于是"这次没传"被记成"传成功了"。所以这一条只负责发，判落盘一律交给下面那个方法。
     */
    public void putSend(String remotePath, File localFile) throws IOException {
        putSendResolved(remotePath, localFile);
    }

    /** Send a file and return the server's canonical parent path for subsequent verification. */
    public String putSendResolved(String remotePath, File localFile) throws IOException {
        return putSendResolved(remotePath, localFile, 0L);
    }

    /**
     * 上传文件，并把"这份字节原本属于何时"一起告诉服务器。
     *
     * <p>为什么必须带上：服务器只记得"什么时候收到的"，{@code getlastmodified} 因此等于上传
     * 时刻（真机审计 5507 个截屏里只有 2 个对得上文件名时间）。下次换机/重下时，这就是唯一
     * 还在远端的时间线索之一。{@code X-OC-MTime} 与 {@code Last-Modified} 都发；是否真的生效
     * 由调用方 PROPFIND 回读校验（见 {@link #lastModifiedOf}）。
     *
     * @param modifiedMs 本地文件原始 mtime（毫秒）；≤0 表示不知道，此时不加时间头
     */
    /**
     * 只发 PUT 请求体，**把响应留给另一个线程**（后处理/复核线程）。
     *
     * <p>为什么需要它：大文件（尤其视频）的 PUT 在字节写完之后，服务器可能还要几十秒才回
     * 201/204 —— 这段时间上传 worker 本该去传下一项，却只能抱着 socket 等。把"发"和
     * "收响应"拆开之后，worker 发完就能腾出槽位；响应由复核线程在 {@link PendingPut#await()}
     * 里收。这个拆分<b>不改变</b>"必须先发后验"的顺序：复核一定发生在这份 body 发完之后。
     *
     * <p>连接被搬到返回的句柄上：同一个 worker 的客户端会立刻去服务下一项，不能让两个
     * 线程共用一条 socket。调用方**必须**在 finally 里 {@link PendingPut#close()}。
     *
     * @param modifiedMs 本地文件原始 mtime（毫秒），≤0 表示不知道
     */
    public PendingPut putSendAsync(String remotePath, File localFile, long modifiedMs)
            throws IOException {
        String target = resolveFilePath(remotePath, true, false);
        URL url = new URL(mBaseUrl + encodePath(target));
        String host = url.getHost();
        int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
        String requestTarget = url.getFile().isEmpty() ? "/" : url.getFile();
        long length = localFile.length();
        try {
            Socket socket = connect(host, port);
            socket.setSoTimeout(readTimeoutFor("PUT", length));
            OutputStream out = mOut;
            out.write(requestHead("PUT", host, port, requestTarget, localFile, null, length,
                    -1, null, null, null, true, modifiedMs));
            mLastRequestLine = "PUT len=" + length + " depth=-1";
            writeBody(out, localFile, null, length);
            out.flush();
        } catch (IOException e) {
            dropConnection();
            throw transportFailure("PUT", host, e);
        }
        WebDavClient detached = new WebDavClient(mBaseUrl, mAuthHeader);
        detached.mMetaReadTimeoutMs = mMetaReadTimeoutMs;
        // 搬运连接；这里不能 close，否则刚发完的响应就没了
        detached.mSocket = mSocket;
        detached.mPendingSocket = null;
        detached.mOut = mOut;
        detached.mReader = mReader;
        detached.mResolvedHost = mResolvedHost;
        detached.mResolvedAddress = mResolvedAddress;
        mSocket = null;
        mPendingSocket = null;
        mOut = null;
        mReader = null;
        mResolvedHost = null;
        mResolvedAddress = null;
        return new PendingPut(detached, remotePath, target, localFile, length, modifiedMs);
    }

    /**
     * 已发完请求体、还在等响应的那次 PUT。
     *
     * <p>只允许一个线程收尾；{@link #await()} 之后句柄即可关闭。父目录 404/409 的补建重试
     * 也在这里做 —— 它需要把整份 body 再发一遍，必须仍由"这一项"独占，不能偷偷换连接。
     */
    public static final class PendingPut {
        private final WebDavClient mClient;
        private final String mRequestedPath;
        private final File mFile;
        private final long mLength;
        private final long mModifiedMs;
        private String mResolvedPath;
        private boolean mDone;

        PendingPut(WebDavClient client, String requestedPath, String resolvedPath, File file,
                long length, long modifiedMs) {
            mClient = client;
            mRequestedPath = requestedPath;
            mResolvedPath = resolvedPath;
            mFile = file;
            mLength = length;
            mModifiedMs = modifiedMs;
        }

        /** body 已写出时的服务器路径（补建目录重试后可能变化，以 await() 的返回值为准） */
        public String path() {
            return mResolvedPath;
        }

        /** 收响应并判成功；返回服务器最终接受的路径。可重复调用，只收一次。 */
        public String await() throws IOException {
            if (mDone) {
                return mResolvedPath;
            }
            mDone = true;
            try {
                WebDavClient.Res res = mClient.readResponse("PUT", false, 0);
                if (!res.keepAlive) {
                    mClient.dropConnection();
                }
                if (res.code == 404 || res.code == 409) {
                    // 父目录是发完之后才发现不存在的：补建目录并整份重发一次，
                    // 与同步 putWithDirFallback 的语义保持一致
                    mClient.dropConnection();
                    mResolvedPath = mClient.putWithDirFallback(mRequestedPath, mFile, null,
                            mModifiedMs).path;
                    Logger.d("event=put_response code=" + res.code + " retry=dir_fallback"
                            + " bytes=" + mLength + " mtime=" + mModifiedMs);
                    return mResolvedPath;
                }
                Logger.d("event=put_response code=" + res.code + " bytes=" + mLength
                        + " mtime=" + mModifiedMs + " async=true");
                mClient.requireSuccess(res, "PUT", mResolvedPath);
                return mResolvedPath;
            } finally {
                mClient.dropConnection();
            }
        }

        public void close() {
            mDone = true;
            mClient.dropConnection();
        }
    }

    public String putSendResolved(String remotePath, File localFile, long modifiedMs)
            throws IOException {
        PutResult result = putWithDirFallback(remotePath, localFile, null, modifiedMs);
        Logger.d("event=put_response code=" + result.response.code + " bytes=" + localFile.length()
                + " mtime=" + modifiedMs);
        requireSuccess(result.response, "PUT", result.path);
        return result.path;
    }

    /**
     * 回读一个远端对象自己的 {@code getlastmodified}。
     *
     * <p>上传侧用它验证时间头到底有没有被服务器采纳；下载侧用它作为"旁车与注册表都没有"时
     * 的最后一层参考 —— 但**绝不默认采信**：服务器时间通常就是上传时刻。
     *
     * @return 毫秒时间戳；对象不存在返回 -1，无法解析返回 0（两者都不该被当成有效时间）
     */
    public long lastModifiedOf(String remotePath) throws IOException {
        Res prop = propfind(remotePath, 0);
        if (prop == null) {
            return -2L;
        }
        if (prop.code == 404 || (prop.body != null && NOT_FOUND_STATUS.matcher(prop.body).find())) {
            return -1L;
        }
        if (prop.code != 207 || prop.body == null) {
            return -2L;
        }
        Matcher lastMod = LAST_MODIFIED.matcher(prop.body);
        if (!lastMod.find()) {
            return 0L;
        }
        return parseHttpDate(lastMod.group(1));
    }

    /**
     * 复核落盘，不通过就抛"回了 2xx 却没有这个文件"。
     *
     * <p>与 {@link #put} 里那条判据共用同一个消息模板：调用方捕获到的 reason 必须一致，
     * 否则日志里同一个故障会有两种写法，排查时分不清是发送失败还是复核失败。
     */
    public void requireStoredAs(String remotePath, long expectedSize) throws IOException {
        if (expectedSize <= 0L || !storedAs(remotePath, expectedSize)) {
            throw new IOException("PUT returned 2xx but the server has no such file"
                    + " path=" + remotePath);
        }
    }

    /** 写入一小段内容；失败、以及"回了 2xx 却没落盘"都抛异常。界面用它做真实可写探测 */
    public void putBytes(String remotePath, byte[] body) throws IOException {
        PutResult result = putWithDirFallback(remotePath, null, body);
        requireSuccess(result.response, "PUT", result.path);
        if (!storedAs(result.path, body.length)) {
            throw new IOException("PUT returned " + result.response.code
                    + " but the server has no such file (this storage fakes writes)"
                    + " path=" + result.path);
        }
    }

    /**
     * 直接 PUT 到给定路径，<b>不做父目录解析</b>。
     *
     * <p>为什么需要它（2026-10-20 真机实测）：OpenList + S3 这类后端<b>不支持 MKCOL</b>
     * ——对任意不存在的路径都回 405，但它会跟着 PUT 自动创建虚拟目录（实测
     * {@code PUT MiGallerySync/.mgs-hashes/DCIM/Camera/x.jpg.sha256} 回 201）。
     * 而 {@link #putBytes} 走 {@code resolveFilePath}，要求父目录能先解析出来，
     * 于是这类服务器上"往新目录写第一个文件"必然报 {@code cannot resolve remote directory}。
     *
     * <p>代价是跳过大小写归一：路径按调用方给的原样写入，服务器若做大小写折叠，
     * 可能建出一个只差大小写的并列目录。只给模块自己的命名空间用（全小写、
     * 不会被相册扫描的 {@code .mgs-hashes}），<b>不要</b>拿它传用户照片。
     */
    public void putBytesDirect(String remotePath, byte[] body) throws IOException {
        Res res = send("PUT", remotePath, null, body, false);
        requireSuccess(res, "PUT", remotePath);
        if (!storedAs(remotePath, body.length)) {
            throw new IOException("PUT returned " + res.code
                    + " but the server has no such file (this storage fakes writes)"
                    + " path=" + remotePath);
        }
    }

    /** Probe without ever creating or deleting the user's destination object. */
    public boolean probeLocked(String remotePath) throws IOException {
        return send("HEAD", remotePath, null, null, false).code == 423;
    }

    /** A zero from a listing can mean unknown. Only an explicit file length permits repair. */
    boolean confirmedEmptyFile(String remotePath) throws IOException {
        Res prop = propfind(remotePath, 0);
        if (prop == null || prop.code != 207 || !prop.bodyComplete
                || !hasCompleteMultistatus(prop.body)) return false;
        Matcher responses = RESPONSE.matcher(prop.body);
        if (!responses.find()) return false;
        String block = responses.group(1);
        if (responses.find() || block.matches("(?is).*<\\w*:?collection\\b.*")) return false;
        Matcher href = HREF.matcher(block);
        String path = stripLeading(normalize(remotePath));
        int slash = path.lastIndexOf('/');
        String parent = slash < 0 ? "" : path.substring(0, slash);
        String mount = stripLeading(normalize(pathOfUrl(mBaseUrl)));
        if (!href.find() || !path.substring(slash + 1).equals(nameOfHref(href.group(1), parent, mount))
                || href.find()) return false;
        Matcher lengths = CONTENT_LENGTH.matcher(block);
        return lengths.find() && "0".equals(lengths.group(1)) && !lengths.find()
                && block.matches("(?is).*<\\w*:?getcontentlength\\b[^>]*>\\s*0\\s*</\\w*:?getcontentlength>.*")
                && block.matches("(?is).*<\\w*:?status\\b[^>]*>\\s*HTTP/\\S+\\s+200\\b.*")
                && !block.matches("(?is).*<\\w*:?status\\b[^>]*>\\s*HTTP/\\S+\\s+[345]\\d\\d\\b.*");
    }

    /**
     * 把一个远端对象下载到本地文件。
     *
     * <p>先写同目录下的 {@code <名字>.download.tmp}，整份收完、长度对上之后才
     * {@code renameTo} 到最终名字。这样做只有一个理由：相册扫描是**按文件出现**触发的，
     * 半截文件被扫进去就是一个永远打不开的坏图；进程被杀留下的 tmp 也一眼能认出来
     * （下一轮直接覆盖重下），不会混进相册。
     *
     * <p>长度校验只在服务器给了 {@code Content-Length} 时做（分块传输时它可能没有）：
     * 给不出长度不代表传坏了，但**给了就必须对上**，少了字节的图片同样是坏图。
     *
     * <p>连接是复用的，所以这个方法会先把响应体完整读完（或读到分块结束）；返回前连接
     * 一定处于干净边界。进度按 64KB 回调，与上传共用 {@link ProgressListener}。
     *
     * <p><b>直链不再按大小分流</b>：任何对象都先看直链缓存，命中就直接连存储取体；
     * 没命中、而所在目录已知被主域代理时，先花一次 1 字节 Range 换一条直链再取
     * （见 {@link #probeDirectUrl(String, long)}）。直链不可用（签名过期、被拒、空响应）
     * 立刻退回主域，并由 {@link DirectLinkPolicy#fallbackReason} 记下原因。
     */
    public void get(String remotePath, File destArg) throws IOException {
        get(remotePath, destArg, -1L);
    }

    /**
     * 同 {@link #get(String, File)}，但调用方告诉它对象有多大。
     *
     * <p>大小只影响两件事：直链缓存活多久（{@link DirectLinkPolicy#ttlFor(long)}）、
     * 以及这个目录要不要为它花一次 Range 请求换直链 —— **绝不**影响"配不配走直链"。
     * 知道就传，不知道传 {@code -1}。
     */
    public void get(String remotePath, File destArg, long objectSize) throws IOException {
        // 相对路径的 getParentFile() 是 null，`new File(null, name)` 会抛 NPE。
        // 调用方给的本就是绝对路径，这里只是把这个前提兜住
        File dest = destArg.isAbsolute() ? destArg : destArg.getAbsoluteFile();
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create dir " + parent.getAbsolutePath());
        }
        File tmp = new File(parent, dest.getName() + ".download.tmp");
        long received = 0L;
        boolean drained = false;
        try {
            URL url = new URL(mBaseUrl + encodePath(remotePath));
            String host = url.getHost();
            int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
            String target = url.getFile().isEmpty() ? "/" : url.getFile();
            mLastGetUsedDirectUrl = false;
            mLastDirectVia = null;
            mLastGetFollowedRedirect = false;
            mProbeReachedServer = false;
            // 重试判据按"动手之前连接热不热"取：探测会主动关连接，不能用它之后的状态
            boolean warm = mSocket != null;
            // 统一策略：缓存里有活着的直链就用，跟对象大小无关。大小只决定缓存活多久。
            Long viaDirect = DirectLinkPolicy.shouldTryDirect(objectSize,
                    liveDirectEntry(url.toString()))
                    ? getViaCachedDirectUrl(url, tmp, objectSize) : null;
            if (viaDirect == null
                    && DirectLinkPolicy.shouldProbe(objectSize, directoryMode(remotePath))
                    && probeDirectUrl(remotePath, objectSize)) {
                // 这个目录的整份 GET 是被主域自己代理的（真机实测 0.6–0.75MB/s），
                // 换一条直链再取体（视频走同一类 Range 请求，实测 4.4MB/s）。
                viaDirect = getViaCachedDirectUrl(url, tmp, objectSize);
            }
            if (viaDirect != null) {
                // 直链命中：一次连接、一个请求就把体收回来了，没有 302 那一跳，
                // 也就不需要为"问跳转"再握一次手
                mLastGetUsedDirectUrl = true;
                // 零跳：缓存的签名直链直接连存储
                mLastDirectVia = "cache";
                received = viaDirect;
            } else {
                // 直链这条路可能刚刚自己把连接换掉了（探测必关连接），重试判据要按当前状态取
                boolean reused = warm || mProbeReachedServer;
                try {
                    received = getOnce(host, port, target, tmp, objectSize);
                } catch (IOException e) {
                    dropConnection();
                    if (!reused) {
                        throw transportFailure("GET", host, e);
                    }
                    Logger.d("event=conn_reopen method=GET reason=" + e.getMessage());
                    received = getOnce(host, port, target, tmp, objectSize);
                }
                // 学一次"这个目录的整份 GET 到底跳没跳"：302 过就再也不用探，
                // 没跳就说明体是从主域慢慢流下来的，后面的对象值得先探直链。
                rememberDirectoryMode(remotePath,
                        DirectLinkPolicy.modeAfterTransfer(mLastGetFollowedRedirect));
            }
            drained = true;
        } finally {
            if (!drained) {
                // 没读完就退出：连接里的响应体还在，复用它会串包
                dropConnection();
                tmp.delete();
            }
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            throw new IOException("cannot rename temp file to " + dest.getAbsolutePath());
        }
        if (mLastGetUsedDirectUrl) {
            // size 用实际收到的字节：判据拿的是计划大小，这里给的是证据。
            // via 区分"命中缓存（零跳）"与"302 后直连存储（一跳）"——两者都是体从存储下来，
            // 但只有前者省掉了握手，统计时不能混成一个数。
            Logger.i("event=direct_link_used size=" + received + " path=" + remotePath
                    + " via=" + (mLastDirectVia == null ? "redirect" : mLastDirectVia));
        }
        Logger.d("event=get_done path=" + remotePath + " bytes=" + received);
    }

    /**
     * 一次 GET：读状态行与响应头、把体流式写进 {@code tmp}。
     *
     * @return 实际写入的字节数
     */
    private long getOnce(String host, int port, String target, File tmp, long objectSize)
            throws IOException {
        return getOnce(host, port, target, tmp, 5, objectSize);
    }

    /**
     * 有 302 直链缓存时**直接连存储主机**取体，跳过"问 WebDAV 主机要跳转"那一跳。
     *
     * <p>每个对象两次握手（WebDAV 主机 + 存储主机）是自动下载的主要固定开销：一个对象
     * 几百 KB，握手却和它一样贵。缓存里的直链是按对象大小决定存活时间的
     * （{@link DirectLinkPolicy#ttlFor(long)}），所以小到截图、大到整段视频，同一对象的
     * **重试/复核/预览读**都走这条快路。
     *
     * <p>签名过期或被拒时把缓存踢掉（{@link #invalidateDirectUrl}）并返回 null，
     * 调用方退回普通的两跳路径 —— 既不会因为一条坏缓存下不了文件，
     * 也不会把"直链失败"当成"远端没有这个对象"。
     *
     * @return 实际写入的字节数；没有可用直链、或直链这次不灵时返回 {@code null}
     */
    private Long getViaCachedDirectUrl(URL requestUrl, File tmp, long objectSize) {
        String cached = cachedDirectUrl(requestUrl.toString());
        if (cached == null) {
            return null;
        }
        try {
            URL direct = new URL(cached);
            String protocol = direct.getProtocol();
            if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))) {
                throw new IOException("unsupported direct url scheme");
            }
            // 签名直链自带授权：不能再带 WebDAV 凭据（跨域，带了反而会被拒）
            WebDavClient directClient = new WebDavClient(
                    protocol + "://" + direct.getAuthority(), null);
            directClient.setProgressListener(mProgressListener);
            mActiveChildClient = directClient;
            try {
                int directPort = direct.getPort() < 0 ? direct.getDefaultPort() : direct.getPort();
                long written = directClient.getOnce(direct.getHost(), directPort,
                        direct.getFile().isEmpty() ? "/" : direct.getFile(), tmp, 5, objectSize);
                if (written <= 0L && tmp.length() <= 0L) {
                    // 后端对直连路径回了一个"成功但没有体"的响应：这种连接不会报错，
                    // 只会安静地留个 0 字节临时件，必须当成直链失效退回标准路径。
                    throw new IOException("direct response had no body");
                }
                return written;
            } finally {
                if (mActiveChildClient == directClient) {
                    mActiveChildClient = null;
                }
                directClient.close();
            }
        } catch (IOException | RuntimeException e) {
            invalidateDirectUrl(cached);
            int status = e instanceof HttpStatusException ? ((HttpStatusException) e).code : 0;
            String reason = DirectLinkPolicy.fallbackReason(true, false, status, e);
            Logger.w("event=direct_url_invalidated reason=" + reason
                    + " path=" + requestUrl.getPath());
            // 沿用旧事件名 get_direct_miss；新事件名带 size，便于统计直链占比
            Logger.d("event=get_direct_miss reason=" + reason);
            Logger.i("event=direct_link_miss reason=" + reason
                    + " size=" + objectSize + " path=" + requestUrl.getPath());
            return null;
        }
    }

    /**
     * 直链失败的原因标签（进日志，抓日志靠它分类）。
     *
     * <p>实现在 {@link DirectLinkPolicy#failureReason(Throwable)}：它不带 Android 依赖，
     * 能被纯 JVM 单测直接钉死每一条边界。这里保留旧名，老的调用方与日志格式不变。
     */
    static String directFailureReason(Throwable failure) {
        return DirectLinkPolicy.failureReason(failure);
    }

    private long getOnce(String host, int port, String target, File tmp, int redirectsLeft,
            long objectSize) throws IOException {
        Socket socket = connect(host, port);
        // 下载的读超时要按**响应体**上浮，不能按请求体（GET 的请求体恒为 0）——
        // 一个 600MB 的视频在慢链路上几分钟是常态，用默认 30s 会把好好的下载掐断。
        socket.setSoTimeout(READ_TIMEOUT_MAX);
        OutputStream out = mOut;
        out.write(requestHead("GET", host, port, target, null, null, 0L, -1, null, null));
        out.flush();

        Head head = readHead();
        if (head.code == 301 || head.code == 302 || head.code == 303
                || head.code == 307 || head.code == 308) {
            if (redirectsLeft <= 0) {
                throw new IOException("GET redirect limit exceeded");
            }
            URL current = new URL(mSecure ? "https" : "http", host, port, target);
            URL next = downloadRedirect(current, head.location);
            mLastGetFollowedRedirect = true;
            // 体是 302 之后直连存储拿的（一跳）：也算直链，但记成 redirect 以便区分
            mLastGetUsedDirectUrl = true;
            mLastDirectVia = "redirect";
            // 记住这一次 302 的目的地：同一个对象重试时直接连存储直链，省掉一次
            // "问 WebDAV 主机要跳转"的往返（那是一次 TLS 握手 + 一次请求）。
            // 存活时间按对象大小给：截图几十秒、整段视频十分钟。
            cacheDirectUrl(current.toString(), next.toString(), objectSize);
            // A storage signed URL must never receive the WebDAV account credentials.
            String auth = sameOrigin(current, next) ? mAuthHeader : null;
            // 302 的响应体通常为空。能干净排空就把这条主域连接留着：下一个对象（或下一次
            // 直链探测）就不用再付一次 TCP+TLS 握手 —— 这正是小对象"每张图都多一跳握手"
            // 的由来。排不干净（分块断流、没给长度、服务器说 close）才当场关掉。
            if (!drainRedirectBody(head)) {
                dropConnection();
            }
            String origin = next.getProtocol() + "://" + next.getAuthority();
            WebDavClient redirected = new WebDavClient(origin, auth);
            redirected.setProgressListener(mProgressListener);
            // 真正读体的是这条派生连接：看门狗关本实例时必须能连带关掉它
            mActiveChildClient = redirected;
            try {
                int nextPort = next.getPort() < 0 ? next.getDefaultPort() : next.getPort();
                return redirected.getOnce(next.getHost(), nextPort,
                        next.getFile().isEmpty() ? "/" : next.getFile(), tmp, redirectsLeft - 1,
                        objectSize);
            } finally {
                if (mActiveChildClient == redirected) {
                    mActiveChildClient = null;
                }
                redirected.close();
            }
        }
        if (head.code == 401 || head.code == 403) {
            throw new IOException("auth failed code=" + head.code);
        }
        if (!isSuccess(head.code)) {
            // 失败响应体可能带着原因：读完（有界）再抛，避免把连接留在半截状态
            String detail = head.chunked
                    ? readChunked(mReader, DETAIL_LIMIT)
                    : readCapped(mReader, head.contentLength, DETAIL_LIMIT);
            // Do not log signed redirect URLs or response bodies containing credentials.
            throw new HttpStatusException(head.code, "GET failed code=" + head.code);
        }

        long written;
        try (OutputStream file = new BufferedOutputStream(
                new FileOutputStream(tmp), 64 * 1024)) {
            if (head.chunked) {
                written = copyChunked(mReader, file);
            } else if (head.contentLength >= 0L) {
                written = copyExact(mReader, file, head.contentLength);
            } else {
                written = copyUntilEof(mReader, file);
            }
        }
        if (head.contentLength > 0L && written != head.contentLength) {
            throw new IOException("GET truncated path=" + target
                    + " expected=" + head.contentLength + " got=" + written);
        }
        // 没给长度也没说分块的那种响应：边界判不了，这条用完就关
        boolean bounded = head.chunked || head.contentLength >= 0L;
        boolean keepAlive = bounded && !head.http10
                && (head.keepAlive == null || head.keepAlive.booleanValue());
        if (!keepAlive) {
            dropConnection();
        }
        return written;
    }

    /**
     * 把 302 的响应体排空，报告"这条连接还能不能接着用"。
     *
     * <p>不排空就留着连接是致命的：下一条响应会从这半截体开始解析（真机上表现为
     * {@code conn_reopen reason=malformed status line}）。所以这里只回答一个事实问题，
     * 答不了（没给长度、分块断流、服务器说 close）就返回 false，调用方立刻关连接。
     */
    private boolean drainRedirectBody(Head head) {
        if (head.http10 || Boolean.FALSE.equals(head.keepAlive)) {
            return false;
        }
        if (head.chunked) {
            return readChunkedChecked(mReader, 0).clean;
        }
        if (head.contentLength > 0L) {
            return readCappedChecked(mReader, head.contentLength, 0).clean;
        }
        // 没长度也不分块：体一直延伸到 EOF，这条连接不可能再复用
        return head.contentLength == 0L;
    }

    /**
     * 用一次 1 字节 Range 请求换一条 302 直链，并写进缓存。
     *
     * <p>为什么是 Range 而不是普通 GET：真机上同一个服务器，带 Range 的请求被 302 到存储
     * （视频实测 4.4MB/s），整份 GET 却由主域自己代理（截图 0.6–0.75MB/s）。视频预热走的
     * 就是这条路（{@code WebDavVideoSource.warmUp()}），这里把它变成"探到就缓存、体另取"。
     *
     * <p>只在 {@link DirectLinkPolicy#shouldProbe} 说该探时调用：已经 302 的目录探一次是纯
     * 浪费，探不出直链的目录也不会重复白探。失败一律安静返回 false，由调用方走主域老路。
     *
     * @return 是否真的拿到并缓存了一条直链
     */
    private boolean probeDirectUrl(String remotePath, long objectSize) {
        // 探完还想让主域连接活着：下一个对象（或这次要取体的那条 GET）就不必再握手。
        // 小对象省下来的正是这一次握手，探完就关等于白省。
        boolean keepConnection = false;
        try {
            URL url = new URL(mBaseUrl + encodePath(remotePath));
            String host = url.getHost();
            int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
            String target = url.getFile().isEmpty() ? "/" : url.getFile();
            Socket socket = connect(host, port);
            mProbeReachedServer = true;
            // 探针只等响应头：主域要是不理 1 字节 Range，也不该在这里耗到分钟级
            socket.setSoTimeout(READ_TIMEOUT_BASE);
            OutputStream out = mOut;
            out.write(requestHead("GET", host, port, target, null, null, 0L, -1, null, null,
                    "bytes=0-0", true, 0L));
            out.flush();
            Head head = readHead();
            if (head.code == 301 || head.code == 302 || head.code == 303
                    || head.code == 307 || head.code == 308) {
                if (head.location != null && !head.location.isEmpty()) {
                    URL next = downloadRedirect(url, head.location);
                    cacheDirectUrl(url.toString(), next.toString(), objectSize);
                    rememberDirectoryMode(remotePath,
                            DirectLinkPolicy.modeAfterProbe(true));
                    keepConnection = drainRedirectBody(head);
                    Logger.d("event=direct_link_probe hit=1 size=" + objectSize
                            + " path=" + remotePath);
                    return cachedDirectUrl(url.toString()) != null;
                }
            }
            // 不是 302：这个目录的 Range 也不给直链，记下来别再白探。
            // 这个响应可能带着整份体，一行都不能读 —— 连接只能扔。
            rememberDirectoryMode(remotePath, DirectLinkPolicy.modeAfterProbe(false));
            String reason = head.code >= 400 ? "http_" + head.code : "no_302";
            Logger.d("event=direct_link_probe hit=0 code=" + head.code
                    + " path=" + remotePath);
            // 统计口径：直链要么用上（direct_link_used），要么给出一个原因（direct_link_miss）
            Logger.i("event=direct_link_miss reason=" + reason
                    + " size=" + objectSize + " path=" + remotePath);
            return false;
        } catch (IOException | RuntimeException e) {
            String reason = DirectLinkPolicy.failureReason(e);
            Logger.d("event=direct_link_probe hit=0 reason=" + reason + " path=" + remotePath);
            Logger.i("event=direct_link_miss reason=" + reason
                    + " size=" + objectSize + " path=" + remotePath);
            return false;
        } finally {
            if (!keepConnection) {
                // 响应边界不可信（没排空、或服务器说 close）：留着会串包
                dropConnection();
            }
        }
    }

    /** 这个对象所在目录的直链行为；没学过或已过期都是 {@code UNKNOWN}。 */
    private DirectLinkPolicy.DirectoryMode directoryMode(String remotePath) {
        String key = directoryKey(remotePath);
        if (key == null) {
            return DirectLinkPolicy.DirectoryMode.UNKNOWN;
        }
        long[] entry = sDirectoryModes.get(key);
        if (entry == null || entry.length < 2) {
            return DirectLinkPolicy.DirectoryMode.UNKNOWN;
        }
        if (System.currentTimeMillis() >= entry[1]) {
            sDirectoryModes.remove(key);
            return DirectLinkPolicy.DirectoryMode.UNKNOWN;
        }
        DirectLinkPolicy.DirectoryMode[] values = DirectLinkPolicy.DirectoryMode.values();
        int ordinal = (int) entry[0];
        return ordinal >= 0 && ordinal < values.length
                ? values[ordinal] : DirectLinkPolicy.DirectoryMode.UNKNOWN;
    }

    /** 记住这个目录的直链行为；目录数很少，超过上限就整表清空。 */
    private void rememberDirectoryMode(String remotePath, DirectLinkPolicy.DirectoryMode mode) {
        String key = directoryKey(remotePath);
        if (key == null || mode == null) {
            return;
        }
        if (sDirectoryModes.size() > DIRECTORY_MODE_MAX) {
            sDirectoryModes.clear();
        }
        sDirectoryModes.put(key, new long[] {mode.ordinal(),
                System.currentTimeMillis() + DirectLinkPolicy.DIRECTORY_HINT_TTL_MS});
    }

    /** 目录键带上 baseUrl：不同服务器/不同根目录的行为互不污染。 */
    private String directoryKey(String remotePath) {
        if (remotePath == null || remotePath.isEmpty()) {
            return null;
        }
        return mBaseUrl + "|" + parentOf(remotePath);
    }

    static URL downloadRedirect(URL current, String location) throws IOException {
        if (location == null || location.isEmpty() || location.indexOf('\r') >= 0
                || location.indexOf('\n') >= 0) {
            throw new IOException("invalid GET redirect location");
        }
        URL next = new URL(current, location);
        String protocol = next.getProtocol();
        if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))
                || next.getUserInfo() != null
                || ("https".equalsIgnoreCase(current.getProtocol())
                    && !"https".equalsIgnoreCase(protocol))) {
            throw new IOException("unsafe GET redirect");
        }
        String requestTarget = next.getFile();
        for (int i = 0; i < requestTarget.length(); i++) {
            char c = requestTarget.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                throw new IOException("invalid GET redirect target");
            }
        }
        return next;
    }

    static boolean sameOrigin(URL first, URL second) {
        int firstPort = first.getPort() < 0 ? first.getDefaultPort() : first.getPort();
        int secondPort = second.getPort() < 0 ? second.getDefaultPort() : second.getPort();
        return first.getProtocol().equalsIgnoreCase(second.getProtocol())
                && first.getHost().equalsIgnoreCase(second.getHost()) && firstPort == secondPort;
    }

    /** 按 Content-Length 精确复制，顺便回调进度 */
    private long copyExact(BufferedReader reader, OutputStream out, long length)
            throws IOException {
        char[] buf = new char[64 * 1024];
        long left = length;
        long done = 0L;
        while (left > 0L) {
            int want = (int) Math.min(left, buf.length);
            int n = reader.read(buf, 0, want);
            if (n < 0) {
                break;
            }
            out.write(isoBytes(buf, n));
            done += n;
            left -= n;
            reportProgress(done, length);
        }
        return done;
    }

    /** 分块响应：读到 0 长度块为止，同时把拖尾头吃掉 */
    private long copyChunked(BufferedReader reader, OutputStream out) throws IOException {
        long done = 0L;
        while (true) {
            String sizeLine = reader.readLine();
            if (sizeLine == null) {
                throw new IOException("chunked body ended early");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (Throwable t) {
                throw new IOException("bad chunk size line: " + sizeLine);
            }
            if (size == 0L) {
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    // 拖尾头不关心
                }
                return done;
            }
            char[] buf = new char[64 * 1024];
            long left = size;
            while (left > 0L) {
                int want = (int) Math.min(left, buf.length);
                int n = reader.read(buf, 0, want);
                if (n < 0) {
                    throw new IOException("chunked body ended early");
                }
                out.write(isoBytes(buf, n));
                done += n;
                left -= n;
                reportProgress(done, -1L);
            }
            // 每个块后面是一个 CRLF，readLine 吃掉它
            reader.readLine();
        }
    }

    /** 没给长度也没分块：读到流结束。这类响应之后连接必须丢掉 */
    private long copyUntilEof(BufferedReader reader, OutputStream out) throws IOException {
        char[] buf = new char[64 * 1024];
        long done = 0L;
        while (true) {
            int n = reader.read(buf);
            if (n < 0) {
                return done;
            }
            out.write(isoBytes(buf, n));
            done += n;
            reportProgress(done, -1L);
        }
    }

    /**
     * char[] → byte[]。
     *
     * <p>读线路用的是 ISO-8859-1 的 BufferedReader，一个 char 恰好对应一个字节，
     * 所以这一趟转换是无损的（换成 UTF-8 的 reader 才会把二进制流读坏）。
     */
    private static byte[] isoBytes(char[] buf, int len) {
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            bytes[i] = (byte) (buf[i] & 0xFF);
        }
        return bytes;
    }

    private void reportProgress(long done, long total) {
        ProgressListener listener = mProgressListener;
        if (listener != null) {
            try {
                listener.onProgress(done, total);
            } catch (Throwable t) {
                // 进度回调不该影响传输
            }
        }
    }

    /** 删除远端对象；服务器不支持删除时返回 false，调用方按"尽力清理"处理 */
    public boolean delete(String remotePath) throws IOException {
        Res res = send("DELETE", remotePath, null, null, false);
        return isSuccess(res.code) || res.code == 404;
    }

    /**
     * 把远端对象搬到另一个路径（WebDAV {@code MOVE}）。回收站用它：本地删掉一张照片时，
     * 远端那一份不是删掉而是搬到回收站目录，这样"远端不缺文件"这件事仍然成立，
     * 下载补齐也就不会把它当成"本地缺、远端有"重新拉回来。
     *
     * <p>目标**必须**是完整路径，且本方法不替它建父目录 —— MOVE 的父目录不存在时
     * 服务器回 409，调用方先 {@link #ensureCollection} 再调这里。
     *
     * <p>{@code Overwrite: F} 是刻意的：回收站里若已经有同名文件，**不覆盖**而是让服务器
     * 回 412。回收站里的东西是用户删过的原始副本，同名多半意味着"同一个名字删过两次"，
     * 覆盖等于悄悄丢掉一份。回 412 时调用方会带时间戳后缀再试一次。
     *
     * @return true 表示搬成功（2xx）；404（源本来就没有）也算成功 —— 目的已达成
     */
    public boolean move(String fromPath, String toPath) throws IOException {
        String destination = mBaseUrl + encodePath(toPath);
        Res res = send("MOVE", fromPath, null, null, false, -1, 0, destination, "F");
        return isSuccess(res.code) || res.code == 404;
    }

    /**
     * 远端对象在不在。与 {@link #storedAs} 的区别：只问"有没有这个东西"，不比对大小，
     * 也不做多轮重试 —— 回收站判断用，不需要那么严。
     */
    public boolean exists(String remotePath) {
        try {
            Res head = send("HEAD", remotePath, null, null, false);
            return isSuccess(head.code) || head.code == 301 || head.code == 302
                    || head.code == 307 || head.code == 308;
        } catch (IOException e) {
            return false;
        }
    }

    /** 目录在 / 不在 / 问不出来。第三态是必须的：不能把"问不出来"当成"没有" */
    private static final int COLL_EXISTS = 1;
    private static final int COLL_MISSING = 0;
    private static final int COLL_UNKNOWN = -1;

    /**
     * 问一句"这个目录到底在不在"。
     *
     * <p>先 HEAD（2xx/3xx 算在，OpenList 挂网盘会把 HEAD 302 到存储直链）。HEAD 说 404
     * **不能就此下结论** —— 不少服务器（包括 PC 回归里那个严格替身）对目录根本不支持 HEAD，
     * 一律回 404，于是必须再用一次 PROPFIND Depth 0 确认。两条都明确说"没有"才算没有；
     * 其余情形（不支持 PROPFIND、连接层出错、405/501）一律"问不出来"，
     * 由调用方决定怎么办 —— 把问不出来当成"不在"会让本来正常的服务器被反复 MKCOL。
     */
    private int collectionState(String remotePath) {
        Res head;
        try {
            head = send("HEAD", remotePath, null, null, false);
        } catch (IOException e) {
            return COLL_UNKNOWN;
        }
        if (isSuccess(head.code) || head.code == 301 || head.code == 302 || head.code == 307
                || head.code == 308) {
            return COLL_EXISTS;
        }
        if (head.code != 404 && head.code != 410) {
            return COLL_UNKNOWN;
        }
        Res prop = propfind(remotePath, 0);
        if (prop == null) {
            return COLL_UNKNOWN;
        }
        if (prop.code == 404 || (prop.body != null && NOT_FOUND_STATUS.matcher(prop.body).find())) {
            return COLL_MISSING;
        }
        return prop.code == 207 ? COLL_EXISTS : COLL_UNKNOWN;
    }

    /**
     * 逐级 MKCOL。失败不抛（认证失败除外）：建目录只是"尽力而为"，
     * 探测请求本身失败（服务器直接掐连接）不该让整次上传作废，
     * 能不能写交由随后的文件 PUT 给出真实结论。
     *
     * <p><b>两条自保</b>（都是真机上踩出来的，见 AGENTS.md「建目录」一节）：
     * <ol>
     *   <li><b>已经有了就不建。</b> MKCOL 一个已存在的目录在部分服务器上不是回 405，
     *       而是按自己的命名规则另建一个 `<名字>_<时间戳>`，在父目录里凭空多出一个目录。</li>
     *   <li><b>建完必须回头确认。</b> 服务器可以回 201 却什么都没建出来（根目录下存在一个
     *       仅大小写不同的同名项时实测如此：`MKCOL /Pictures` 回 201，随后
     *       `HEAD /Pictures` 是 302、`PUT /Pictures/x` 是 404）。这时**立刻停手**，
     *       绝不继续往下建 —— 继续建的话，下一级的 MKCOL 会在父目录里再留一个改名目录，
     *       而"重试一次就多一个垃圾目录"，累积起来是几百个。</li>
     * </ol>
     * 第三态（{@link #COLL_UNKNOWN}）不拦：问不出来的服务器不该被这两条挡住。
     */
    public boolean ensureCollection(String relativeDir) throws IOException {
        return resolveCollectionPath(relativeDir) != null;
    }

    /** Resolve each directory component against its parent's complete Depth 1 listing. */
    public String resolveCollectionPath(String relativeDir) throws IOException {
        return resolveCollectionPath(relativeDir, true, false);
    }

    /** Resolve an existing directory for MOVE sources without ever creating it. */
    public String resolveExistingCollectionPath(String relativeDir) throws IOException {
        return resolveCollectionPath(relativeDir, false, false);
    }

    private String resolveCollectionPath(String relativeDir, boolean createMissing,
                                         boolean refresh) throws IOException {
        List<String> segments = new ArrayList<>();
        for (String segment : split(relativeDir == null ? "" : relativeDir)) {
            if (!segment.isEmpty() && !".".equals(segment)) {
                segments.add(segment);
            }
        }
        if (segments.isEmpty()) {
            return "";
        }
        String requestedKey = joinSegments(segments, segments.size());
        if (!refresh) {
            String cached = cachedDirectory(requestedKey);
            if (cached != null) {
                return cached;
            }
        }

        StringBuilder current = new StringBuilder();
        StringBuilder requestedPrefix = new StringBuilder();
        for (String segment : segments) {
            if (requestedPrefix.length() > 0) {
                requestedPrefix.append('/');
            }
            requestedPrefix.append(segment);
            String key = requestedPrefix.toString();
            if (!refresh) {
                String cached = cachedDirectory(key);
                if (cached != null) {
                    current.setLength(0);
                    current.append(cached);
                    continue;
                }
            }

            String parent = current.toString();
            List<RemoteEntry> entries = list(parent);
            if (entries == null) {
                return null;
            }
            DirectoryMatch match = matchDirectory(entries, segment);
            String actual = match.name;
            if (actual == null && match.missing && createMissing) {
                String candidate = joinPath(parent, segment);
                Res result;
                try {
                    result = send("MKCOL", candidate, null, null, false);
                } catch (IOException e) {
                    Logger.d("event=mkdir_failed dir=" + candidate + " reason=" + e.getMessage());
                    return null;
                }
                if (result.code == 401 || result.code == 403) {
                    throw new IOException("auth failed code=" + result.code + result.detail);
                }
                // Never trust MKCOL's status alone. Re-list the same parent and verify the name.
                entries = list(parent);
                if (entries == null) {
                    return null;
                }
                match = matchDirectory(entries, segment);
                actual = match.name;
                if (actual == null) {
                    Logger.w("event=mkdir_unverified dir=" + candidate + " code=" + result.code);
                    return null;
                }
            }
            if (actual == null) {
                return null;
            }
            if (current.length() > 0) {
                current.append('/');
            }
            current.append(actual);
            cacheDirectory(key, current.toString());
        }
        cacheDirectory(requestedKey, current.toString());
        return current.toString();
    }

    /** Exact directory wins; otherwise only one ignore-case directory is safe to reuse. */
    static DirectoryMatch matchDirectory(List<RemoteEntry> entries, String requested) {
        if (entries == null || requested == null) {
            return new DirectoryMatch(null, false);
        }
        for (RemoteEntry entry : entries) {
            if (entry.name.equals(requested)) {
                return entry.dir ? new DirectoryMatch(entry.name, false)
                        : new DirectoryMatch(null, false);
            }
        }
        String folded = null;
        int matches = 0;
        for (RemoteEntry entry : entries) {
            if (entry.name.equalsIgnoreCase(requested)) {
                if (!entry.dir) {
                    return new DirectoryMatch(null, false);
                }
                folded = entry.name;
                matches++;
            }
        }
        if (matches == 1) {
            return new DirectoryMatch(folded, false);
        }
        return new DirectoryMatch(null, matches == 0);
    }

    static final class DirectoryMatch {
        final String name;
        final boolean missing;

        DirectoryMatch(String name, boolean missing) {
            this.name = name;
            this.missing = missing;
        }
    }

    private static final class CachedDirectory {
        final String path;
        final long at;

        CachedDirectory(String path, long at) {
            this.path = path;
            this.at = at;
        }
    }

    private synchronized String cachedDirectory(String key) {
        CachedDirectory cached = mDirectoryCache.get(key);
        if (cached == null) {
            return null;
        }
        if (System.currentTimeMillis() - cached.at >= DIRECTORY_CACHE_TTL_MS) {
            mDirectoryCache.remove(key);
            return null;
        }
        return cached.path;
    }

    private synchronized void cacheDirectory(String key, String path) {
        mDirectoryCache.put(key, new CachedDirectory(path, System.currentTimeMillis()));
        while (mDirectoryCache.size() > DIRECTORY_CACHE_MAX) {
            mDirectoryCache.remove(mDirectoryCache.keySet().iterator().next());
        }
    }

    private static String joinSegments(List<String> segments, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(segments.get(i));
        }
        return out.toString();
    }

    private Res propfind(String remotePath, int depth) {
        return propfind(remotePath, depth, 0);
    }

    /**
     * PROPFIND。{@code cap > 0} 时用它当响应体上限（列目录要给大一点的额度，
     * 默认那点额度会把 XML 截断，解析出的名字残缺）。
     */
    private Res propfind(String remotePath, int depth, int cap) {
        try {
            return propfindStrict(remotePath, depth, cap);
        } catch (Throwable t) {
            // 服务器不支持 PROPFIND 时按"判不了"处理，不把它当成写失败。
            // 注意：调用方若要用"失败"当结论（如 storedAs 的落盘复核），必须走
            // propfindStrict —— 这里吞掉的是"问不出来"，不是"远端没有"。
            Logger.d("event=propfind_failed reason=" + t.getMessage());
            return null;
        }
    }

    /**
     * 会抛异常的 PROPFIND：传输失败、鉴权失败照实往外抛。
     *
     * <p>{@link #propfind(String, int)} 把任何异常都吞成 null（为列目录/探测服务，语义是
     * "判不了"）。落盘复核不能用那个语义：一次 90 秒超时不是"服务器不支持 PROPFIND"，
     * 把它当成后者会让 {@link #storedAs} 直接返回 true —— 明明没证明落盘却记成功，
     * 相册随后清 localFlag，文件就只剩远端一个空名字。
     */
    private Res propfindStrict(String remotePath, int depth) throws IOException {
        return propfindStrict(remotePath, depth, 0);
    }

    private Res propfindStrict(String remotePath, int depth, int cap) throws IOException {
        return send("PROPFIND", remotePath,
                null, PROPFIND_BODY.getBytes(StandardCharsets.UTF_8), true, depth, cap,
                null, null);
    }

    /** 诊断用：取一个对象的 PROPFIND 响应原文（Depth 1 时可列目录），不支持则返回 null */
    public String listRaw(String remotePath, int depth) {
        Res res = propfind(remotePath, depth);
        return res == null ? null : res.code + "\n" + res.body;
    }

    /**
     * 远端有没有这个文件、有多大。<b>不存在返回 {@code -1}，不抛异常</b> ——
     * "没有"是一个正常答案，不是故障。
     *
     * <p>比 {@link #storedAs} 轻：只问一轮、不重试、不比大小。它服务的是"上传前先看看远端
     * 有没有同名文件"这条路径（见 {@code UploadQueue.upload}），那里要的是尽量少请求、
     * 尽量少流量，判错了的代价只是多传一次或少传一次覆盖写。
     *
     * <p>只走 HEAD：HEAD 被重定向（OpenList 挂网盘会把 HEAD 302 到存储直链）或服务器
     * 不支持时才退回 PROPFIND Depth 0。401/403 与连接层失败照常抛，交给队列的重试与熔断。
     *
     * @return 远端对象的字节数；{@code -1} 表示服务器明确说"没有这个对象"
     */
    public long remoteSize(String remotePath) throws IOException {
        Res head = send("HEAD", remotePath, null, null, false);
        if (head.code == 401 || head.code == 403) {
            throw new IOException("auth failed code=" + head.code + head.detail);
        }
        if (head.code == 404) {
            return notFoundUnlessListed(remotePath);
        }
        // 2xx：给了长度就是答案；没给长度（有些服务器 HEAD 不带 Content-Length）再问一次
        if (isSuccess(head.code) && head.length >= 0L) {
            return head.length;
        }
        Res prop = propfind(remotePath, 0);
        if (prop == null) {
            // 不支持 PROPFIND：只有当 HEAD 明确说"有"时才认为它存在，否则判"不知道"。
            // 判"不知道"返回 -1（= 当作不存在，照传一次覆盖写）比判"存在"安全：
            // 后者会直接把这一项记成已备份，而远端可能真的没有
            return isSuccess(head.code) ? 0L : notFoundUnlessListed(remotePath);
        }
        if (prop.code == 404
                || (prop.body != null && NOT_FOUND_STATUS.matcher(prop.body).find())) {
            return notFoundUnlessListed(remotePath);
        }
        if (prop.code != 207) {
            return isSuccess(head.code) ? 0L : notFoundUnlessListed(remotePath);
        }
        long size = contentLengthOf(prop);
        // PROPFIND 只说"有"、没说多大：用 0 表示"存在但大小未知"
        return size < 0L ? 0L : size;
    }

    /**
     * Read the size from object-level metadata only; unlike {@link #remoteSize}, do not fall back
     * to a potentially huge parent directory listing. A positive size is usable as a strict
     * pre-upload skip check; 0 means unknown and -1 means both direct methods said not found.
     */
    public long directRemoteSize(String remotePath) throws IOException {
        Res head = send("HEAD", remotePath, null, null, false);
        if (head.code == 401 || head.code == 403) {
            throw new IOException("auth failed code=" + head.code + head.detail);
        }
        if (isSuccess(head.code) && head.length >= 0L) {
            return head.length;
        }

        Res prop = propfind(remotePath, 0);
        if (prop == null) {
            // 问不出来（不支持 PROPFIND，或超时重试一次后仍超时）：这是"判不了"，不是"没有"。
            // 调用方（UploadQueue.remoteExists 的兜底分支）拿到 0 不会跳过，会照常 PUT；
            // PUT 打到的是**同一条解析好的路径**，语义是覆盖写，幂等 —— 不会留下第二个对象。
            // 所以这里不需要（也不该）把"判不了"升级成失败，那只会让整次上传卡住。
            Logger.d("event=remote_probe_unknown action=proceed remote=" + remotePath);
            return 0L;
        }
        if (prop.code == 207 && prop.bodyComplete && hasCompleteMultistatus(prop.body)) {
            long size = contentLengthOf(prop);
            return size < 0L ? 0L : size;
        }
        return prop.code == 404 ? -1L : 0L;
    }

    /**
     * 只用一次 PROPFIND Depth 0 问对象大小，**不发 HEAD**。
     *
     * <p>为什么单独开一个方法：这台 OpenList 对**移动网络客户端**的 HEAD 时不时整条挂住
     * （实测模块日志里 {@code HEAD ... failed: java.net.SocketTimeoutException} 每次要等十几秒），
     * 而空间优化每张照片都要确认一次"远端原件还在"，HEAD 一卡，整条队列就卡成 20 秒一张。
     * PROPFIND 在这台服务器上 0.3 秒内就能答。
     *
     * @return 正整数=对象大小；0=存在但大小未知；-1=明确不存在；-2=问不出来（不支持/网络失败）
     */
    public long propfindSize(String remotePath) throws IOException {
        Res prop = propfind(remotePath, 0);
        if (prop == null) {
            return -2L;
        }
        if (prop.code == 401 || prop.code == 403) {
            throw new IOException("auth failed code=" + prop.code + prop.detail);
        }
        if (prop.code == 404
                || (prop.body != null && NOT_FOUND_STATUS.matcher(prop.body).find())) {
            return -1L;
        }
        if (prop.code != 207) {
            return -2L;
        }
        long size = contentLengthOf(prop);
        return size < 0L ? 0L : size;
    }

    /**
     * RFC 4331 配额查询：PROPFIND Depth 0 问根集合的 {@code quota-available-bytes} /
     * {@code quota-used-bytes}。
     *
     * <p>为什么是 Depth 0：配额属于集合本身，Depth 1/Infinity 会把整棵目录树的属性都拉一遍，
     * 在大相册上就是几 MB 的响应加十几秒等待 —— 而这里只要两个数字。
     *
     * <p><b>这条路径绝不抛异常</b>，理由与"进度页上的一行参考信息"相称：
     * <ul>
     *   <li>服务器不实现配额（404/403/405/501）是常态，不是故障，返回空即可；</li>
     *   <li>响应被代理截断、回了一页 HTML 错误页、字段是空的，都按"问不到"处理；</li>
     *   <li>连接层失败（超时/断连/DNS）同样吞掉并记一行 debug 日志：上传、下载、
     *       进度帧都不能因为"容量没问到"而中断或变慢。</li>
     * </ul>
     *
     * <p>复用本实例的 keep-alive 连接，所以调用方应当持有一个自己的客户端
     * （或与其它探测共用），用完 {@link #close()}，别让 socket 一直挂在相册进程里。
     *
     * @return 解析出的配额；任何"问不到/认不出"的情况都返回 {@link Optional#empty()}
     */
    public Optional<WebDavQuota.Quota> quota() {
        try {
            Res res = send("PROPFIND", "/", null,
                    QUOTA_BODY.getBytes(StandardCharsets.UTF_8), true, 0, QUOTA_BODY_LIMIT,
                    null, null);
            if (res == null) {
                return Optional.empty();
            }
            if (res.code != 207 && res.code != 200) {
                // 404/403/405/501 = 这台服务器不答配额；5xx 也只是一次没问到，都留给下一个 TTL 周期
                Logger.d("event=quota_unsupported code=" + res.code);
                return Optional.empty();
            }
            Optional<WebDavQuota.Quota> parsed = WebDavQuota.parse(res.body);
            Logger.d("event=quota_query code=" + res.code + " parsed=" + parsed.isPresent());
            return parsed;
        } catch (Throwable t) {
            // 连 Logger 都可能被宿主运行环境搞坏，兜到 Throwable 为止：配额永远不该冒泡
            Logger.d("event=quota_query_failed detail=" + t.getMessage());
            return Optional.empty();
        }
    }

    /** Unknown/404 sizes never authorize a skip; only a positive exact size does. */
    static boolean hasExactSize(long remoteSize, long expectedSize) {
        return expectedSize > 0L && remoteSize == expectedSize;
    }

    /**
     * 在**父目录的列目录结果**里找这个名字的大小（复核的最后一着）。
     *
     * <p>用来绕开"对象级 HEAD/PROPFIND 对已存在的对象回 404"这个怪现象
     * （见 {@link #storedAs} 里的长注释）。
     *
     * <p><b>三态，不能合并</b>：{@link #LIST_UNKNOWN}（列不出来：不支持 PROPFIND、响应被截断、
     * 目录不存在、或抛异常）与 {@code -1}（确实列出了、但里面没有这个名字）是**完全不同**的结论。
     * 合并的后果很重：把"列不出来"当成"没有"，会让 {@link #remoteSize} 报"不存在"，
     * 调用方可能会误覆盖已有原片。
     *
     * @return 字节数（可为 0，表示"有但服务器没给长度"）；名字不在列表里为 {@code -1}；
     *         列不出来为 {@link #LIST_UNKNOWN}
     */
    private long listedSize(String remotePath) {
        int slash = remotePath.lastIndexOf('/');
        if (slash <= 0 || slash == remotePath.length() - 1) {
            return LIST_UNKNOWN;
        }
        String dir = remotePath.substring(0, slash);
        String name = remotePath.substring(slash + 1);
        List<RemoteEntry> entries;
        try {
            entries = list(dir);
        } catch (IOException e) {
            // 列目录自己失败（网络抖动等）不能推断"远端没有"：留痕后返回"不知道"
            Logger.d("event=verify_list_failed reason=" + e.getClass().getSimpleName());
            return LIST_UNKNOWN;
        }
        if (entries == null) {
            // 列不出来。但"父目录本身就不在"是一条**独立的、确凿的**证据：
            // 目录不存在，里面的文件当然不存在 —— 这时可以放心报 -1（否则
            // `MiGallerySync/<不存在的目录>/x.jpg` 这种路径永远问不出"没有"，
            // 队列会一直重试一个不可能成功的目标）。
            if (collectionState(dir) == COLL_MISSING) {
                Logger.d("event=verify_parent_missing");
                return -1L;
            }
            return LIST_UNKNOWN;
        }
        for (RemoteEntry entry : entries) {
            if (!entry.dir && entry.name.equals(name)) {
                return entry.size < 0L ? 0L : entry.size;
            }
        }
        return -1L;
    }

    /** {@link #listedSize} 的三态之一：父目录列不出来（≠"里面没有这个名字"）。 */
    private static final long LIST_UNKNOWN = -2L;

    /**
     * HEAD/PROPFIND 都说"没有"时，再用**父目录的列目录**复核一次，然后才敢说"确实没有"。
     *
     * <p>为什么必须复核（这条是安全闸，漏了会毁数据）：调用方只在**明确得到 -1** 时才敢认为
     * "这个路径上没有东西"。对象级 404 也可能是服务端漏报。
     *
     * <p>所以"不存在"这个结论现在必须三方一致：HEAD 否 + PROPFIND 否 + 父目录列表里也没有。
     * 列目录问不出来（{@link #LIST_UNKNOWN}）时**不能**降级成"不存在"，
     * 而是返回 {@code 0}（"存在但大小未知"）—— 这个状态不能证明对象为空（
     * 只有明确的空文件才可修复）。
     *
     * @return 列目录里查到的大小；列表里也没有才是 {@code -1}；问不出来为 {@code 0}
     */
    private long notFoundUnlessListed(String remotePath) {
        // 先用 Depth:0 只问这一个对象。列父目录是 Depth:1，在 OpenList+S3 的大目录上
        // 一次要几秒到几十秒，而这里只想知道"这个文件在不在"。
        long exact;
        try {
            exact = propfindSize(remotePath);
        } catch (IOException e) {
            exact = -2L;
        }
        if (exact > 0L) {
            return exact;
        }
        if (exact == -1L) {
            return -1L;
        }
        Logger.d("event=probe_fallback_list remote=" + remotePath);
        long listed = listedSize(remotePath);
        if (listed == LIST_UNKNOWN) {
            // 问不出来 → 说"有，但不知道多大"，把"不存在"这个结论留待下次
            return 0L;
        }
        return listed;
    }

    /**
     * 列一个目录下的**直接子项名字**（PROPFIND Depth 1）。
     *
     * <p>省电的关键在这里：一次请求换回整个目录的名字集合，比"每个文件问一次 HEAD"
     * 少几十倍往返。子目录以 {@code name/} 结尾，与文件名区分开。
     *
     * <p>返回 {@code null} 表示"列不出来"（不支持 PROPFIND、响应被截断、目录不存在），
     * 调用方必须把它与"目录是空的"分开：{@code null} 时退回逐文件判断，
     * 空集合时才可以认为"这个目录下什么都没有"。
     */
    public Set<String> listNames(String remoteDir) throws IOException {
        List<RemoteEntry> entries = list(remoteDir);
        if (entries == null) {
            return null;
        }
        Set<String> names = new HashSet<>();
        for (RemoteEntry entry : entries) {
            names.add(entry.dir ? entry.name + "/" : entry.name);
        }
        return names;
    }

    /**
     * 远端目录里的一项：名字、是不是目录、有多大、什么时候改的。
     *
     * <p>{@code size} 是列目录时**顺手带回来的**（PROPFIND 本来就问了 getcontentlength），
     * 所以"远端那一份是不是同一个文件"可以零成本判断 —— 见 {@code UploadQueue.remoteExists}。
     */
    public static final class RemoteEntry {
        /** 名字（不含任何路径与尾斜杠）。{@code listNames} 会给目录补上尾斜杠 */
        public final String name;
        public final boolean dir;
        /** 字节数；未知或目录为 -1 */
        public final long size;
        /** 最后修改时间（毫秒）；服务器没给为 0 */
        public final long lastModified;

        RemoteEntry(String name, boolean dir, long size, long lastModified) {
            this.name = name;
            this.dir = dir;
            this.size = size;
            this.lastModified = lastModified;
        }
    }

    /**
     * 列一个目录下的直接子项（PROPFIND Depth 1）。
     *
     * <p>返回 {@code null} 表示"列不出来"（不支持 PROPFIND、响应被截断、目录不存在），
     * 调用方必须把它与"目录是空的"分开：{@code null} 时退回逐文件判断。
     */
    public List<RemoteEntry> list(String remoteDir) throws IOException {
        Res res = null;
        for (int attempt = 0; attempt <= LIST_INCOMPLETE_RETRIES; attempt++) {
            res = propfind(remoteDir, 1, LIST_BODY_LIMIT);
            if (res == null || res.code == 404 || res.body == null || res.code != 207) {
                return null;
            }
            if (res.body.length() >= LIST_BODY_LIMIT) {
                // 顶到额度说明这一条响应被截断了，缺的名字会被当成"远端没有"而重传一遍。
                // 宁可退回逐文件判断，也不要拿半份名单当全部
                Logger.d("event=list_truncated bytes=" + res.body.length());
                return null;
            }
            if (res.bodyComplete && hasCompleteMultistatus(res.body)) {
                break;
            }
            Logger.d("event=list_incomplete code=" + res.code
                    + " complete=" + res.bodyComplete
                    + " bytes=" + res.body.length()
                    + " attempt=" + (attempt + 1));
            if (attempt == LIST_INCOMPLETE_RETRIES) {
                return null;
            }
            // readResponse 会关闭未完整读取的连接，下一轮自然使用新连接。
            sleepQuietly(250L);
        }
        String self = stripLeading(normalize(remoteDir));
        String basePath = stripLeading(normalize(pathOfUrl(mBaseUrl)));
        List<RemoteEntry> out = new ArrayList<>();
        Matcher response = RESPONSE.matcher(res.body);
        int responseCount = 0;
        while (response.find()) {
            responseCount++;
            String block = response.group(1);
            Matcher href = HREF.matcher(block);
            if (!href.find()) {
                continue;
            }
            String name = nameOfHref(href.group(1), self, basePath);
            if (name == null || name.isEmpty()) {
                continue;
            }
            boolean dir = name.endsWith("/");
            if (dir) {
                name = name.substring(0, name.length() - 1);
            }
            long size = -1L;
            Matcher length = CONTENT_LENGTH.matcher(block);
            if (length.find()) {
                size = parseLong(length.group(1));
            }
            long modified = 0L;
            Matcher lastMod = LAST_MODIFIED.matcher(block);
            if (lastMod.find()) {
                modified = parseHttpDate(lastMod.group(1));
            }
            out.add(new RemoteEntry(name, dir, size, modified));
        }
        if (responseCount == 0) {
            // 207 但没有可识别的 response：协议体形状未知，不能把它当作空目录。
            Logger.d("event=list_unrecognized bytes=" + res.body.length());
            return null;
        }
        return out;
    }

    /** 必须是闭合的 DAV multistatus，且至少有一个可识别 response。 */
    static boolean hasCompleteMultistatus(String body) {
        return body != null
                && RESPONSE.matcher(body).find()
                && MULTISTATUS_END.matcher(body).find();
    }

    /** 解析 HTTP 日期（RFC 1123）；解不开返回 0 —— 下载侧只把它当"要不要重下"的参考 */
    private static long parseHttpDate(String value) {
        try {
            SimpleDateFormat format = new SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
            return format.parse(value.trim()).getTime();
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 反向：把毫秒时间戳写成 RFC 1123 的 GMT 串（Last-Modified 头用）。 */
    static String httpDate(long epochMs) {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'",
                Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
        return format.format(new Date(epochMs));
    }

    /**
     * 把 PROPFIND 里的 href 还原成"这个目录下的一项"，不属于这个目录就返回 null。
     *
     * <p>href 的写法各家不同：有给绝对路径的（{@code /dav/root/DCIM/a.jpg}），有只给相对段的。
     * 所以先减掉服务器挂载点（{@code base_url} 的路径部分，它未必等于 href 的前缀），
     * 再拿"目标目录自己"当边界比对 —— 不能用 base_url 硬拼，否则换个部署结论就变了。
     *
     * @param self     目标目录相对挂载点的路径，无前后斜杠，根目录为空串
     * @param basePath 挂载点路径，无前后斜杠
     */
    private static String nameOfHref(String href, String self, String basePath) {
        String path = href == null ? "" : href.trim();
        if (path.isEmpty()) {
            return null;
        }
        // 绝对 URL（少数服务器给 http://host/...）：只取路径部分
        int scheme = path.indexOf("://");
        if (scheme >= 0) {
            int slash = path.indexOf('/', scheme + 3);
            path = slash < 0 ? "/" : path.substring(slash);
        }
        path = stripLeading(decodeUrl(path));
        boolean dir = path.endsWith("/");
        if (dir) {
            path = path.substring(0, path.length() - 1);
        }
        // 先减掉服务器挂载点（base_url 的路径部分），href 里通常带着它
        if (!basePath.isEmpty()) {
            if (path.equals(basePath)) {
                return null;    // 就是挂载点本身
            }
            if (path.startsWith(basePath + "/")) {
                path = path.substring(basePath.length() + 1);
            }
        }
        if (path.equals(self)) {
            return null;        // 目录自己那一条
        }
        if (!self.isEmpty() && path.startsWith(self + "/")) {
            path = path.substring(self.length() + 1);
        } else if (path.indexOf('/') >= 0) {
            // 还带斜杠说明它不在这个目录下（是别的分支或孙辈），忽略
            return null;
        }
        // 走到这里 path 应该只剩一段名字；少数服务器本来就直接给相对段，也走这条
        if (path.isEmpty() || path.indexOf('/') >= 0) {
            return null;
        }
        return dir ? path + "/" : path;
    }

    private static String stripLeading(String path) {
        String p = path;
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }

    /** 取 URL 的路径部分（用于换算服务器挂载点）；解析不了就返回空 */
    private static String pathOfUrl(String url) {
        try {
            String p = new URL(url).getPath();
            return p == null ? "" : p;
        } catch (Throwable t) {
            return "";
        }
    }

    /** href 里的百分号转义解回原文；解不开就原样返回（宁可名字对不上，也不要抛） */
    private static String decodeUrl(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (Throwable t) {
            return value;
        }
    }

    /** 从 PROPFIND 的响应体里取 getcontentlength；取不到返回 -1（表示"判不了"，不是"没有"） */
    private static long contentLengthOf(Res prop) {
        Matcher m = prop.body == null ? null : CONTENT_LENGTH.matcher(prop.body);
        return m != null && m.find() ? parseLong(m.group(1)) : -1L;
    }

    /**
     * 第 {@code attempt} 轮复核之前的等待。下标越界就取最后一档 ——
     * {@link #VERIFY_ATTEMPTS} 调大时不需要同步改数组，最坏也只是多等一档长间隔。
     */
    private static long verifyRetryDelay(int attempt) {
        int index = Math.min(attempt - 1, VERIFY_RETRY_DELAYS.length - 1);
        return VERIFY_RETRY_DELAYS[Math.max(index, 0)];
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void requireSuccess(Res res, String method, String path) throws IOException {
        if (res.code == 401 || res.code == 403) {
            throw new IOException("auth failed code=" + res.code + res.detail);
        }
        if (!isSuccess(res.code)) {
            throw new IOException(method + " failed code=" + res.code + res.detail
                    + " path=" + path);
        }
    }

    // region 传输层

    /** 一次请求的结果：状态码、Content-Length（没有则 -1）、失败说明、小响应体、连接能否接着用 */
    private static final class Res {
        final int code;
        final long length;
        final String detail;
        final String body;
        final boolean keepAlive;
        /** 响应体完整读到边界；与连接是否可复用分开记录。 */
        final boolean bodyComplete;

        Res(int code, long length, String detail, String body, boolean keepAlive,
                boolean bodyComplete) {
            this.code = code;
            this.length = length;
            this.detail = detail == null ? "" : detail;
            this.body = body;
            this.keepAlive = keepAlive;
            this.bodyComplete = bodyComplete;
        }
    }

    /** 释放复用中的连接。队列不再上传、或目标变了就该调一次，别把相册进程的 socket 一直挂着 */
    public void close() {
        // 正在读字节的派生连接（302 后的存储客户端/直链客户端）也要一起关：只关本实例
        // 那条 socket，阻塞中的读会继续挂到分钟级超时，看门狗等于没生效。
        WebDavClient child = mActiveChildClient;
        if (child != null && child != this) {
            child.close();
        }
        dropConnection();
    }

    private void dropConnection() {
        Socket connected = mSocket;
        Socket pending = mPendingSocket;
        closeQuietly(connected);
        if (pending != connected) closeQuietly(pending);
        mSocket = null;
        mPendingSocket = null;
        mOut = null;
        mReader = null;
        // 连接断了就把解析结果一起丢掉：IP 漂移（CDN/负载均衡换节点）只有重新解析才跟得上
        mResolvedHost = null;
        mResolvedAddress = null;
    }

    private Res send(String method, String remotePath, File file, byte[] body, boolean readBody)
            throws IOException {
        return send(method, remotePath, file, body, readBody, -1);
    }

    /** depth 仅对 PROPFIND 有意义：-1 表示不带该头 */
    private Res send(String method, String remotePath, File file, byte[] body,
            boolean readBody, int depth) throws IOException {
        return send(method, remotePath, file, body, readBody, depth, 0, null, null);
    }

    /**
     * @param bodyCap 响应体留存上限，{@code 0} 表示用默认额度（只够记错误原因）。
     *                列目录必须显式调大，否则 XML 会被截断
     */
    private Res send(String method, String remotePath, File file, byte[] body,
            boolean readBody, int depth, int bodyCap, String destination, String overwrite)
            throws IOException {
        return send(method, remotePath, file, body, readBody, depth, bodyCap, destination,
                overwrite, 0L);
    }

    /**
     * 与上一个同参，额外带"这次 PUT 的文件原本属于何时"（毫秒，0 表示不带时间头）。
     *
     * <p>只走 PUT：时间头是上传语义的一部分，其它方法带上没有意义，还会让请求头多一份
     * 与服务器无关的承诺。
     */
    private Res send(String method, String remotePath, File file, byte[] body,
            boolean readBody, int depth, int bodyCap, String destination, String overwrite,
            long uploadMtimeMs)
            throws IOException {
        URL url = new URL(mBaseUrl + encodePath(remotePath));
        String host = url.getHost();
        int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
        String target = url.getFile().isEmpty() ? "/" : url.getFile();
        long length = sizeOf(file, body);
        // 复用来的连接可能刚好被服务器关掉：这是常态不是故障，换一条新的重试一次就好。
        // 新连接上的失败默认不重试 —— 那说明目标确实有问题，重试只是把同一个错再犯一遍，
        // 大文件还要再付一遍上传流量。
        //
        // 元数据请求是唯一的例外，它的读超时已经放宽到 90 秒（见 WebDavTimeoutPolicy），
        // 但"慢后端"仍可能更慢：真机上就是 PROPFIND 读超时 → conn_reopen → 再超时 →
        // propfind_failed，上传卡在 upload_begin 之后。所以元数据请求撞到
        // SocketTimeoutException 时，换一条**新连接**再试一次，两次都超才判失败；
        // 流式请求（PUT）不在此列，重试等于整份上行再烧一遍。
        boolean reused = mSocket != null;
        int failedAttempts = 0;
        while (true) {
            try {
                return exchange(method, host, port, target, file, body, length, readBody, depth,
                        bodyCap, destination, overwrite, uploadMtimeMs);
            } catch (IOException e) {
                dropConnection();
                failedAttempts++;
                // 有硬截止的调用方（探测）不重试：它的池线程必须尽快还回去，
                // 再试一次只会让"被一条慢 PROPFIND 占住"的时间翻倍
                if (e instanceof SocketTimeoutException
                        && mMetaReadTimeoutMs <= 0
                        && WebDavTimeoutPolicy.shouldRetryAfterTimeout(method, failedAttempts)) {
                    Logger.w("event=meta_retry method=" + method + " attempt=" + failedAttempts
                            + " timeout_ms=" + WebDavTimeoutPolicy.META_READ_TIMEOUT_MS);
                    reused = false;
                    continue;
                }
                if (e instanceof SocketTimeoutException
                        && WebDavTimeoutPolicy.isMetadataMethod(method)) {
                    Logger.w("event=meta_timeout method=" + method
                            + " attempts=" + failedAttempts);
                    throw transportFailure(method, host, e);
                }
                if (reused && failedAttempts == 1) {
                    Logger.d("event=conn_reopen method=" + method + " reason=" + e.getMessage());
                    reused = false;
                    continue;
                }
                throw transportFailure(method, host, e);
            }
        }
    }

    /**
     * 连接层失败：只该记在这一项头上，不计入"目标不可用"的熔断。
     *
     * <p>走到这里的全是**连接层**的失败：连不上、握手断、写到一半被掐、读超时。
     * 服务器自己回的错误码装在 Res 里返回，不会进这个分支。分出来是因为这类失败只能说明
     * "这一项这次没传动"，不能拿来判整台服务器死刑 —— 否则一个 605MB 的视频就能把
     * 连续失败凑满 5 次，让一万两千张照片整批退回小米云。
     */
    public static class TransportFailure extends IOException {
        public TransportFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 服务器**答话**了，但答的是失败码（404/403/…）。
     *
     * <p>为什么要一个类型：下载侧要从"这次失败"里学到东西 —— 404 说明远端对象确实没了，
     * 可以记进 {@link DownloadProbeCache}，接下来的重试在 5 分钟内一次握手都不用花；
     * 而连接层失败（{@link TransportFailure}）什么也证明不了，绝不能写成"远端没有"。
     * 靠解析异常消息里的 {@code code=404} 也能做，但那是拿日志格式当 API。
     *
     * <p>消息文本与旧版完全一致（{@code "GET failed code=404"}），旧调用方与日志格式不变。
     */
    public static class HttpStatusException extends IOException {
        public final int code;

        public HttpStatusException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static TransportFailure transportFailure(String method, String host, IOException e) {
        return new TransportFailure(method + " " + host + " failed: " + e, e);
    }

    private Socket connect(String host, int port) throws IOException {
        return connect(host, port, null);
    }

    /** Range-only connection path checks cancellation as its pending socket is registered. */
    private Socket connect(String host, int port, RangeCall rangeCall) throws IOException {
        ensureRangeActive(rangeCall, null);
        if (mSocket != null && mSocket.isConnected() && !mSocket.isClosed()) {
            return mSocket;
        }
        Socket socket = mSecure
                ? tlsSocket(host, port, rangeCall) : plainSocket(host, port, rangeCall);
        ensureRangeActive(rangeCall, socket);
        mSocket = socket;
        mPendingSocket = null;
        try {
            mOut = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
            // 缓冲层必须跟着连接一起复用：它是读超前的，每次新建就会丢掉上一次多读进来的字节
            mReader = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(socket.getInputStream(), 32 * 1024),
                    StandardCharsets.ISO_8859_1), 8192);
            ensureRangeActive(rangeCall, socket);
        } catch (IOException | RuntimeException e) {
            if (rangeCall != null) close();
            throw e;
        }
        return socket;
    }

    private Res exchange(String method, String host, int port, String target,
            File file, byte[] body, long length, boolean readBody, int depth, int bodyCap,
            String destination, String overwrite, long uploadMtimeMs)
            throws IOException {
        Socket socket = connect(host, port);
        socket.setSoTimeout(readTimeoutFor(method, length));
        try {
            OutputStream out = mOut;
            byte[] headBytes = requestHead(method, host, port, target, file, body, length,
                    depth, destination, overwrite, null, true, uploadMtimeMs);
            // 留一份"这次到底请求了哪个 URL、用哪个方法"的证据，供 verify_failed 打印
            mLastRequestLine = method + " len=" + length + " depth=" + depth;
            out.write(headBytes);
            writeBody(out, file, body, length);
            out.flush();

            Res res = readResponse(method, readBody, bodyCap);
            if (!res.keepAlive) {
                dropConnection();
            }
            return res;
        } catch (IOException e) {
            dropConnection();
            throw e;
        }
    }

    /**
     * 读超时选择。
     *
     * <p><b>流式请求（PUT）</b>按请求体上浮：小文件用短超时，连接被掐时能早点知道，
     * 不至于每个失败都干等两分钟；大文件必须给足时间 —— 服务器往往要先把整个请求体收完、
     * 落盘，才肯回响应，一个 600MB 的视频几十秒根本不够。
     *
     * <p><b>元数据请求（PROPFIND/HEAD/MKCOL/DELETE/OPTIONS…）</b>走固定 90 秒：
     * 它们的请求体只有几百字节，等的是"慢后端算元数据"，照搬流式的按字节算完全对不上
     * 真实耗时（PC 实测同服务器 PROPFIND 冷启动 6.8 秒，而这里按字节算只有 30 秒）。
     * 判定与重试规则见 {@link WebDavTimeoutPolicy}。
     */
    private int readTimeoutFor(String method, long bodyLength) {
        int override = mMetaReadTimeoutMs;
        if (override > 0 && WebDavTimeoutPolicy.isMetadataMethod(method)) {
            return override;
        }
        return defaultReadTimeoutFor(method, bodyLength);
    }

    /**
     * 默认策略下的读超时（包内可见，便于纯逻辑单测）：元数据走 {@link WebDavTimeoutPolicy}，
     * 流式按字节放宽到 {@link #READ_TIMEOUT_MAX}；PUT 额外保证响应等待不少于
     * {@link #PUT_RESPONSE_WAIT_MIN_MS}。大文件/视频上传的 100% 都在发 body，
     * 响应往往在 body 发完后的几十秒才回来，不能让它卡在 30 秒的基础值上。
     */
    static int defaultReadTimeoutFor(String method, long bodyLength) {
        int timeout = WebDavTimeoutPolicy.readTimeoutMs(method, bodyLength,
                READ_TIMEOUT_BASE, READ_TIMEOUT_PER_BYTE_MS, READ_TIMEOUT_MAX);
        if ("PUT".equalsIgnoreCase(method)) {
            // 发完之后等服务器回响应：字节都在路上了，这时超时等于把"已经传完"判成失败
            return Math.max(timeout, PUT_RESPONSE_WAIT_MIN_MS);
        }
        return timeout;
    }

    /**
     * 给这条连接上的**元数据请求**单独指定读超时（毫秒，0 = 恢复默认策略）。
     *
     * <p>只有上传前的探测连接该调用它：见 {@link #mMetaReadTimeoutMs} 的说明。
     * 覆盖值同时也是"元数据超时换连接重试一次"的关闭开关 —— 已经有了硬截止的调用方
     * 不需要在池线程里再赌一次（那只会让线程晚一倍时间才被释放）。
     */
    public void setMetaReadTimeoutMs(int timeoutMs) {
        this.mMetaReadTimeoutMs = Math.max(timeoutMs, 0);
    }

    private Res readResponse(String method, boolean readBody) throws IOException {
        return readResponse(method, readBody, 0);
    }

    /** 状态行 + 响应头。GET 要照着它决定怎么流式读体，所以单独抽出来 */
    private static final class Head {
        final int code;
        final long contentLength;
        final boolean chunked;
        final boolean http10;
        /** 服务器显式说的连接是否留存；没写就是 null */
        final Boolean keepAlive;
        final String location;
        final String contentRange;
        final String contentType;

        Head(int code, long contentLength, boolean chunked, boolean http10, Boolean keepAlive,
                String location, String contentRange, String contentType) {
            this.code = code;
            this.contentLength = contentLength;
            this.chunked = chunked;
            this.http10 = http10;
            this.keepAlive = keepAlive;
            this.location = location;
            this.contentRange = contentRange;
            this.contentType = contentType;
        }
    }

    private Head readHead() throws IOException {
        BufferedReader reader = mReader;
        String statusLine = reader.readLine();
        if (statusLine == null) {
            throw new IOException("connection closed before response");
        }
        int code = parseStatus(statusLine);
        boolean http10 = statusLine.startsWith("HTTP/1.0");
        long contentLength = -1L;
        boolean chunked = false;
        Boolean headerKeepAlive = null;
        String location = null;
        String contentRange = null;
        String contentType = null;
        String line;
        StringBuilder rawHeaders = new StringBuilder(128);
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            // 只留不会包含路径、签名URL或凭据的头；Location/Set-Cookie 等不记录。
            boolean safeDiagnosticHeader = name.equalsIgnoreCase("Content-Length")
                    || name.equalsIgnoreCase("Transfer-Encoding")
                    || name.equalsIgnoreCase("Content-Type")
                    || name.equalsIgnoreCase("Connection");
            if (safeDiagnosticHeader && rawHeaders.length() < 200) {
                rawHeaders.append(rawHeaders.length() == 0 ? "" : " | ")
                        .append(name).append('=').append(value);
            }
            if (name.equalsIgnoreCase("Content-Length")) {
                contentLength = parseLong(value);
            } else if (name.equalsIgnoreCase("Transfer-Encoding")
                    && value.toLowerCase(Locale.US).contains("chunked")) {
                chunked = true;
            } else if (name.equalsIgnoreCase("Connection")) {
                headerKeepAlive = Boolean.valueOf(
                        !value.toLowerCase(Locale.US).contains("close"));
            } else if (name.equalsIgnoreCase("Location")) {
                location = value;
            } else if (name.equalsIgnoreCase("Content-Range")) {
                contentRange = value;
            } else if (name.equalsIgnoreCase("Content-Type")) {
                contentType = value;
            }
        }
        mLastStatusLine = statusLine;
        mLastHeaders = rawHeaders.toString();
        return new Head(code, contentLength, chunked, http10, headerKeepAlive, location,
                contentRange, contentType);
    }

    /** 最近一条响应的状态行与响应头，仅用于诊断日志（见 verify_failed 的 raw=） */
    private String mLastStatusLine = "";
    private String mLastHeaders = "";

    /** 最近一次请求的完整诊断串：状态行 + 响应头 + 实际发的请求行 */
    String lastExchange() {
        return "status=[" + mLastStatusLine + "] hdrs=[" + mLastHeaders
                + "] req=" + mLastRequestLine;
    }

    private String mLastRequestLine = "";

    /**
     * @param bodyCap 响应体留存上限；{@code 0} 用默认额度。列目录必须显式调大
     *                （解析名字需要完整的 XML，截断的名单会被当成"远端没有"）
     */
    private Res readResponse(String method, boolean readBody, int bodyCap) throws IOException {
        BufferedReader reader = mReader;
        Head head = readHead();
        int code = head.code;
        long contentLength = head.contentLength;
        boolean chunked = head.chunked;
        Boolean headerKeepAlive = head.keepAlive;
        boolean http10 = head.http10;

        // HEAD 的 Content-Length 说的是"GET 会返回多大"，它自己没有响应体：
        // 照这个长度去排空会把下一条响应的开头吃掉，连接复用从此错位。
        // 1xx/204/304 同理。
        boolean bodyless = "HEAD".equals(method) || code == 204 || code == 304 || code < 200;

        int cap = bodyCap > 0 ? bodyCap : (readBody ? DETAIL_LIMIT * 20 : DETAIL_LIMIT);
        String snippet;
        boolean drainable;
        if (bodyless) {
            snippet = "";
            drainable = true;
        } else if (chunked) {
            // 分块也要读完：读到 0 长度块为止，之后边界是干净的，连接一样能接着用。
            // 不读就复用，下一条响应会从半截数据开始解析
            // 但"读完了"必须由这一次读自己作证 —— 它中途超时/遇到解析不了的长度行就退出了，
            // 那种情况下面不能再算干净（见 Drain 的注释）
            Drain drain = readChunkedChecked(reader, cap);
            snippet = drain.text;
            drainable = drain.clean;
        } else if (contentLength > 0L) {
            // 有确切长度就能排空，多长的体都不影响复用
            Drain drain = readCappedChecked(reader, contentLength, cap);
            snippet = drain.text;
            drainable = drain.clean;
        } else if (contentLength == 0L) {
            snippet = "";
            drainable = true;
        } else {
            // 没给长度也没说分块：体到连接关闭为止，边界判定不了，这条用完就关
            snippet = readCapped(reader, cap);
            drainable = false;
        }
        boolean keepAlive = drainable && !http10;
        if (headerKeepAlive != null && !headerKeepAlive.booleanValue()) {
            keepAlive = false;
        }
        return new Res(code, contentLength,
                code >= 400 || code == 0 ? oneLine(snippet) : "",
                readBody ? snippet : null,
                keepAlive,
                drainable);
    }


    /**
     * 解析 host 并连出去时，**先绑定到一个真的能出网的 Network**。
     *
     * <p><b>为什么必须绑</b>：这台设备装了 EasyTier（`com.kkrainbow.easytier`），它是**纯组网**
     * 的 VPN —— 路由表里只有 `10.10.0.0/16`、`172.16.10.0/24` 这些网段，**没有默认路由**，
     * 而且它的 `DnsAddresses` 是**空的**。问题出在 UID 路由上：
     * <pre>
     * 13000: from all fwmark 0x0/0x20000 iif lo uidrange 0-10295 lookup tun2
     * 13000: from all fwmark 0x0/0x20000 iif lo uidrange 10297-20295 lookup tun2
     * </pre>
     * 相册的 UID 是 **10261**，落在 `0-10295` 里 —— 于是它的流量被整片送进 `table tun2`，
     * 那张表没有默认路由、也没有 DNS。结果 `InetAddress.getByName()` 的查询根本没有出网口，
     * 返回 **NODATA**，Java 报成
     * `UnknownHostException: No address associated with hostname`。
     *
     * <p>**为什么别的 App 没事**：浏览器这类走**平台 HTTP 栈**，栈会按"哪个网络有到目标的路"
     * 去选网并给 socket 打上对应的 fwmark（`16000: from all fwmark 0x1006f … lookup wlan0`），
     * 于是绕开了那张空表。而本模块在自己的裸线程里直接 `getByName` + `new Socket()`，
     * 吃的就是线程默认的 UID 路由 —— 也就是那张空表。
     *
     * <p><b>做法</b>：不靠线程默认路由。每次解析/连接前，用 `ConnectivityManager` 挑一个
     * **有默认路由、且不是那条纯组网 VPN** 的网络，把解析与建连都显式绑到它上面。
     * 判定见 {@link #pickUsableNetwork()}。
     *
     * <p>缓存仍然保留：解析成功一次就记住 IP，省掉后面的解析。但**绑定不能省** —— 换网、
     * 或 VPN 起来/落下之后，同一个 IP 该走的出口会变。
     */
    private InetAddress addressFor(String host) throws IOException {
        if (mResolvedAddress != null && host.equals(mResolvedHost)) {
            return mResolvedAddress;
        }
        IOException last = null;
        for (int attempt = 0; attempt < RESOLVE_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                sleepQuietly(RESOLVE_RETRY_DELAY);
            }
            InetAddress address = resolveOnUsableNetwork(host);
            if (address != null) {
                mResolvedHost = host;
                mResolvedAddress = address;
                return address;
            }
            last = new java.net.UnknownHostException(
                    "unable to resolve " + host + " on any usable network");
        }
        throw last != null ? last : new IOException("cannot resolve " + host);
    }

    /**
     * 在一个"能出网"的网络上解析域名。
     *
     * <p>先试 {@link #pickUsableNetwork()} 挑出来的那个网络（显式绑定后再解析 —— 这样
     * 解析器用的是**那个网络的** DNS，而不是被 UID 路由送进的空表）；挑不出来时退回
     * 不绑定的默认解析（旧行为，至少在没装 VPN 的设备上仍然有效）。
     *
     * @return 解析不出来返回 null（调用方重试）
     */
    private static InetAddress resolveOnUsableNetwork(String host) {
        // 按优先级把**所有**候选网络都试一遍，而不是只试挑出来的那一个。
        // 真机 2026-10-06 实测：同一个 `Network.getAllByName` 在 13:27 还能解析出
        // 40.115.217.137，13:50 起连续 `InvocationTargetException`（=那个网络这一刻解析不出来），
        // 而设备上 Wi-Fi 本身是好的 —— 只试一个网络等于"挑错了就整批挂"。
        // 逐个试的代价只是几次本地调用，换来的是"任一可用网络能解析就行"
        List<Object> candidates = usableNetworks();
        if (candidates.isEmpty()) {
            logResolveTrouble("event=resolve_network_none"
                    + " reason=" + (hostContext() == null ? "no_host_context" : "no_usable_network"));
        }
        for (Object network : candidates) {
            InetAddress address = queryOnNetwork(network, host);
            if (address != null) {
                rememberGoodNetwork(network);
                // 第一次成功要留一条：这条路径曾经是死代码而没人知道（见 queryOnNetwork），
                // 只有"确实按网络解析成功过"这句话能让下次排查相信它
                if (!sLoggedNetworkResolve) {
                    sLoggedNetworkResolve = true;
                    Logger.i("event=resolve_on_network_ok net=" + network
                            + " host=" + host + " addr=" + address.getHostAddress());
                }
                return address;
            }
        }
        try {
            return InetAddress.getByName(host);
        } catch (Throwable t) {
            logResolveTrouble("event=resolve_default_failed host=" + host + " detail=" + describe(t));
        }
        // 最后一条路：自己发一次 DNS 查询，**套接字绑在那个能出网的网络上**。
        //
        // 为什么前面两条（系统解析器）会全灭而这条能成：Android 的 DNS 会话是按**请求 UID 的
        // 默认网络**建的，而本机这个 EasyTier VPN（tun1）用 `ip rule … uidrange 0-10295
        // lookup tun1` 把相册 UID 10261 的默认网络抢走了，那张表**没有默认路由、DnsAddresses
        // 也是空的**（真机原样：`DnsAddresses: [ ]`）。于是系统解析器返回 NODATA
        // （"No address associated with hostname"），连"在 wlan0 这个 Network 上解析"那条
        // 也走同一个按 UID 选默认网络的机制，照样 NODATA。
        // 但**数据本身是出得去的**：真机上 `ping -I wlan0 223.5.5.5` 0% 丢包、
        // `ping -I tun1 223.5.5.5` 100% 丢包、`ip route get <服务器IP> uid 10261` 走 wlan0。
        // 所以只要把查询包绑到 wlan0 上发出去，答案就能拿到，之后连的也是 wlan0。
        //
        // 与"早先那版自写 DNS 查询已删除"的关系（AGENTS.md 里有记）：那一版的立场是"自己
        // 解出 IP 也没用，包仍从空表发出去" —— 那个判断在当时成立，因为当时**没有**
        // bindSocket。现在解析之后的建连一定会绑网络（见 bindSocketToUsableNetwork），
        // 于是这条路是通的；它只作为系统解析器全部失败之后的**兜底**，不是主路径。
        return resolveWithOwnQuery(host);
    }

    /** 兜底解析：自己构造一次 A 查询，绑网络发出去；拿不到返回 null */
    private static InetAddress resolveWithOwnQuery(String host) {
        // 上一轮凑效的（网络, DNS）先试：解析在每次建连时都会走一遍，不该每次都把
        // 3 个网络 × 3 个服务器全试完（最坏 9 次超时，那是肉眼可见的卡顿）
        Object first = sOwnQueryNetwork;
        String firstServer = sOwnQueryServer;
        if (first != null && firstServer != null) {
            InetAddress hit = tryOwnQuery(first, firstServer, host);
            if (hit != null) {
                return hit;
            }
            sOwnQueryNetwork = null;
            sOwnQueryServer = null;
        }
        for (Object network : usableNetworks()) {
            for (String server : dnsServersFor(network, host)) {
                InetAddress answer = tryOwnQuery(network, server, host);
                if (answer != null) {
                    sOwnQueryNetwork = network;
                    sOwnQueryServer = server;
                    return answer;
                }
            }
        }
        return null;
    }

    private static InetAddress tryOwnQuery(Object network, String server, String host) {
        try {
            InetAddress answer = queryA(server, host, network);
            if (answer != null) {
                rememberGoodNetwork(network);
                Logger.w("event=resolve_own_query_ok host=" + host
                        + " dns=" + server + " addr=" + answer.getHostAddress());
                return answer;
            }
        } catch (Throwable t) {
            // 每次都可能失败，但原因必须留痕（否则又变成一条查不动的死路径）
            logResolveTrouble("event=resolve_own_query_fail dns=" + server + " detail=" + describe(t));
        }
        return null;
    }

    /** 凑效过一次的兜底查询参数（网络 + DNS 服务器），下次先用它 */
    private static volatile Object sOwnQueryNetwork;
    private static volatile String sOwnQueryServer;

    /**
     * 该用哪些 DNS 服务器去问。
     *
     * <p>先问那个网络自己配的（{@code LinkProperties.getDnsServers()}，只取 IPv4 ——
     * 这台设备的 Wi-Fi 把 IPv6 DNS 排在前面，而链路 IPv6 实测连接不通），
     * 再补上两个国内公共解析作为兜底。**不写死单一地址**：那属于把用户的解析权交给一个
     * 我们猜的服务器，而"网络自己配的"才是这台设备的本意。
     */
    private static List<String> dnsServersFor(Object network, String host) {
        List<String> servers = new ArrayList<>();
        try {
            Object cm = connectivityManager();
            if (cm != null) {
                Object lp = cm.getClass()
                        .getMethod("getLinkProperties", Class.forName("android.net.Network"))
                        .invoke(cm, network);
                if (lp != null) {
                    Object list = lp.getClass().getMethod("getDnsServers").invoke(lp);
                    if (list instanceof List) {
                        for (Object one : (List<?>) list) {
                            String text = String.valueOf(one);
                            // InetAddress.toString() 是 "地址/字面量"，末尾那段才是字面量
                            int slash = text.lastIndexOf('/');
                            String literal = slash >= 0 ? text.substring(slash + 1) : text;
                            if (literal.contains(".") && !servers.contains(literal)) {
                                servers.add(literal);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            // 拿不到就只用公共解析
        }
        for (String fallback : new String[]{"223.5.5.5", "119.29.29.29"}) {
            if (!servers.contains(fallback)) {
                servers.add(fallback);
            }
        }
        return servers;
    }

    private static Object connectivityManager() {
        Object context = hostContext();
        if (context == null) {
            return null;
        }
        try {
            return context.getClass().getMethod("getSystemService", String.class)
                    .invoke(context, "connectivity");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 发一次标准 A 查询（UDP，不重试、不递归处理），把 socket 绑在给定网络上。
     *
     * <p>查询报文只问 A 记录：这台服务器的 AAAA 在链路 IPv6 打头时会给一个连不通的地址，
     * 我们要的从来只是那个 IPv4。
     */
    private static InetAddress queryA(String dnsServer, String host, Object network)
            throws IOException {
        byte[] query = buildDnsQueryA(host);
        java.net.DatagramSocket socket = new java.net.DatagramSocket();
        try {
            if (network != null) {
                try {
                    network.getClass().getMethod("bindSocket", java.net.DatagramSocket.class)
                            .invoke(network, socket);
                } catch (Throwable t) {
                    // 绑不上就按默认路由问；问了不应答自然会被下面判失败
                }
            }
            socket.setSoTimeout(OWN_DNS_TIMEOUT);
            java.net.DatagramPacket out = new java.net.DatagramPacket(query, query.length,
                    InetAddress.getByName(dnsServer), 53);
            socket.send(out);
            byte[] buffer = new byte[512];
            java.net.DatagramPacket in = new java.net.DatagramPacket(buffer, buffer.length);
            socket.receive(in);
            return firstAddressInDnsReply(in.getData(), in.getLength());
        } catch (Throwable t) {
            return null;
        } finally {
            socket.close();
        }
    }

    /** 拼一条递归查询 A 记录的 DNS 报文（ID 随机、RD=1） */
    private static byte[] buildDnsQueryA(String host) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int id = (int) (System.nanoTime() & 0xFFFF);
        out.write((id >> 8) & 0xFF);
        out.write(id & 0xFF);
        out.write(0x01); // flags 高字节：RD=1（要我递归）
        out.write(0x00);
        out.write(0x00); // QDCOUNT 高字节
        out.write(0x01); // QDCOUNT 低字节
        out.write(0x00); // ANCOUNT
        out.write(0x00);
        out.write(0x00); // NSCOUNT
        out.write(0x00);
        out.write(0x00); // ARCOUNT
        out.write(0x00);
        for (String label : host.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            out.write(Math.min(bytes.length, 63));
            out.write(bytes, 0, Math.min(bytes.length, 63));
        }
        out.write(0x00); // 名字结束
        out.write(0x00); // QTYPE 高字节
        out.write(0x01); // QTYPE 低字节 = A
        out.write(0x00); // QCLASS 高字节
        out.write(0x01); // QCLASS 低字节 = IN
        return out.toByteArray();
    }

    /**
     * 从应答里取第一条 A 记录。
     *
     * <p>**必须跳过压缩指针**：answer 段的 Name 一般是 `0xC0 xx` 指向报文前面的名字，
     * 不能当真名字去解析（早先那版就是在这里栽过）。做法是按"跳过名字"的规则走指针，
     * 只认 type=1、class=1、长度=4 的 RDATA。
     */
    private static InetAddress firstAddressInDnsReply(byte[] data, int length) {
        if (length < 12) {
            return null;
        }
        int answers = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        if (((data[3] & 0xFF) & 0x0F) != 0) {
            return null; // RCODE 非 0：没有答案
        }
        int at = 12;
        // 跳过 question 段：名字 + 4 字节（QTYPE/QCLASS）
        at = skipDnsName(data, at, length);
        if (at < 0) {
            return null;
        }
        at += 4;
        for (int i = 0; i < answers && at + 10 <= length; i++) {
            at = skipDnsName(data, at, length);
            if (at < 0 || at + 10 > length) {
                return null;
            }
            int type = ((data[at] & 0xFF) << 8) | (data[at + 1] & 0xFF);
            int klass = ((data[at + 2] & 0xFF) << 8) | (data[at + 3] & 0xFF);
            int rdLength = ((data[at + 8] & 0xFF) << 8) | (data[at + 9] & 0xFF);
            int rdAt = at + 10;
            if (type == 1 && klass == 1 && rdLength == 4 && rdAt + 4 <= length) {
                byte[] ip = {data[rdAt], data[rdAt + 1], data[rdAt + 2], data[rdAt + 3]};
                try {
                    return InetAddress.getByAddress(ip);
                } catch (Throwable t) {
                    return null;
                }
            }
            at = rdAt + rdLength;
        }
        return null;
    }

    /** 按 DNS 名字的编码规则跳过一个名字（含压缩指针），返回下一个字段的偏移 */
    private static int skipDnsName(byte[] data, int at, int length) {
        while (at < length) {
            int len = data[at] & 0xFF;
            if (len == 0) {
                return at + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                // 压缩指针：两个字节就是全部
                return at + 2;
            }
            at += 1 + len;
        }
        return -1;
    }

    /**
     * 在指定网络上解析域名（用**那个网络的** DNS，从而绕开 UID 路由送进去的那张空表）。
     *
     * <p>**这里的历史教训值得留着**：本方法原先只反射
     * {@code InetAddress.getAllByName(String, android.net.Network)}，而真机（Android 16）上
     * **根本没有这个方法** —— 2026-10-06 加了诊断日志才看见：
     * <pre>
     *   event=resolve_on_network_failed net=111
     *   detail=java.lang.NoSuchMethodException: java.net.InetAddress.getAllByName
     *          [class java.lang.String, class android.net.Network]
     * </pre>
     * 也就是说"每网络解析"这条修法从写下的那天起就是**死代码**：每次都静默抛异常、静默退回
     * 默认解析（=正好是被 UID 路由坑掉的那条路）。它之所以长期看着"能用"，是因为
     * {@link #addressFor} 会把解析结果缓存进实例 —— 碰巧成功过一次就一直用那个 IP，
     * 直到 {@code dropConnection()} 清掉缓存、而 VPN 的 uidrange 恰好扩到相册的 UID 上
     * （真机 11:20 那次），整批上传才同时崩掉。
     *
     * <p>所以现在按"确实存在"的顺序试：
     * <ol>
     *   <li>{@code Network.getAllByName(String)} —— **公开 API，API 30 起**，这就是正主
     *       （Android 16 上实测存在；它内部失败会包成 {@code InvocationTargetException}）；</li>
     *   <li>{@code InetAddress.getAllByName(String, Network)} —— 某些版本的隐藏入口，兼容用。</li>
     * </ol>
     * 都拿不到才由调用方退回默认解析（老设备、纯 JVM 回归环境走那条）。
     *
     * <p>结果里**优先 IPv4**：这台服务器的 A 记录稳定，而 AAAA 在链路 IPv6 打头时会给一个
     * 连不通的地址（实测过）。
     */
    private static InetAddress queryOnNetwork(Object network, String host) {
        try {
            java.lang.reflect.Method getAllByName =
                    network.getClass().getMethod("getAllByName", String.class);
            InetAddress picked = firstIpv4(getAllByName.invoke(network, host));
            if (picked != null) {
                return picked;
            }
        } catch (Throwable t) {
            // 老运行时（API < 30）没有这个方法：只留痕，不当失败。
            // InvocationTargetException 要把**内层原因**挖出来，那才是"这个网络为什么解析不出来"
            // （真机上外层只有一句 InvocationTargetException，看不出是 DNS 超时还是没配 DNS）
            logResolveTrouble("event=resolve_network_failed net=" + network
                    + " detail=" + describe(t));
        }
        try {
            java.lang.reflect.Method hidden = InetAddress.class.getMethod(
                    "getAllByName", String.class, Class.forName("android.net.Network"));
            InetAddress picked = firstIpv4(hidden.invoke(null, host, network));
            if (picked != null) {
                return picked;
            }
        } catch (Throwable t) {
            // 这个方法在多数版本上不存在，属于预期，不单独喊
        }
        return null;
    }

    /** 反射调用失败时把内层原因（InvocationTargetException 的 target）一起写出来 */
    private static String describe(Throwable t) {
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
            Throwable cause = t.getCause();
            return t.getClass().getSimpleName() + " -> " + cause.getClass().getName()
                    + ": " + cause.getMessage();
        }
        return t.getClass().getName() + ": " + t.getMessage();
    }

    /** 从 {@code InetAddress[]} 里挑一个可用的，优先 IPv4；空/类型不对返回 null */
    private static InetAddress firstIpv4(Object result) {
        if (!(result instanceof InetAddress[])) {
            return null;
        }
        InetAddress[] all = (InetAddress[]) result;
        if (all.length == 0) {
            return null;
        }
        for (InetAddress candidate : all) {
            if (candidate instanceof java.net.Inet4Address) {
                return candidate;
            }
        }
        return all[0];
    }

    /**
     * 解析出问题时的留痕，**每个方向每 30 秒最多一条**。
     *
     * <p>这是链路故障，失败是按项来的（真机上一轮就是 349 条同一条原因），
     * 逐条打会把有用的行淹掉，而这条信息本身在这段时间里是重复的。
     */
    private static void logResolveTrouble(String message) {
        long now = System.currentTimeMillis();
        if (now - sLastResolveLogAt < RESOLVE_LOG_INTERVAL) {
            return;
        }
        sLastResolveLogAt = now;
        Logger.w(message);
    }

    private static volatile long sLastResolveLogAt;
    private static final long RESOLVE_LOG_INTERVAL = 30_000L;
    /** 兜底 DNS 查询的等待上限：超过这个时间没有应答就换下一个服务器/网络 */
    private static final int OWN_DNS_TIMEOUT = 3_000;
    /** "按网络解析成功过"只报一次，避免每次解析都写日志 */
    private static volatile boolean sLoggedNetworkResolve;

    /**
     * 按优先级列出所有"能把包发到公网"的 {@code android.net.Network}。
     *
     * <p>规则（顺序就是优先级）：
     * <ol>
     *   <li>有 `TRANSPORT_WIFI` / `TRANSPORT_ETHERNET` 且**不是** VPN 的 —— 这是最正常的选择；</li>
     *   <li>有 `NET_CAPABILITY_INTERNET` 且不是 VPN 的 —— 覆盖移动网络；</li>
     *   <li>以上都没有才退而取 VPN 网络（例如用户真的用 VPN 全局代理时，它才该被选中）。</li>
     * </ol>
     *
     * <p>**为什么要排除 VPN**：纯组网的 VPN（本机这个 EasyTier）没有默认路由、DNS 也为空，
     * 选它等于把包丢进黑洞。而用户真用 VPN 做全局代理时，那个 VPN 会带默认路由，
     * 第 3 条兜底仍然会选中它 —— 两种情况都不会错。
     *
     * <p>**为什么返回一整个列表而不是一个**（真机 2026-10-06）：挑出来的那个网络**此刻**
     * 可能解析不出来（Android 16 上 `Network.getAllByName` 会抛 InvocationTargetException，
     * 日志里 13:50 起连续 5 次都是它），而设备上另一个网络是好的。解析时逐个试一遍，
     * 代价只是几次本地调用；只试一个就等于"挑错了就整批挂"。
     * 建连（{@code bindSocket}）只用一个，用列表里的第一个。
     *
     * <p>反射访问 `ConnectivityManager`：模块注入在相册进程里，这些是 platform 类，
     * 但为了不给编译期引入 android.net 的较新 API 依赖（minSdk 28），走反射更稳。
     * 拿不到就返回空列表，调用方退回默认解析。
     */
    private static List<Object> usableNetworks() {
        // 上一轮成功的网络排到最前：绝大多数解析都不用再试第二个
        List<Object> out = new ArrayList<>();
        try {
            Class<?> cmCls = Class.forName("android.content.Context");
            Object context = hostContext();
            if (context == null) {
                return out;
            }
            Object cm = context.getClass().getMethod("getSystemService", String.class)
                    .invoke(context, "connectivity");
            if (cm == null) {
                return out;
            }
            java.lang.reflect.Method getNetworks = cm.getClass().getMethod("getAllNetworks");
            Object[] networks = (Object[]) getNetworks.invoke(cm);
            if (networks == null || networks.length == 0) {
                return out;
            }
            java.lang.reflect.Method getCaps =
                    cm.getClass().getMethod("getNetworkCapabilities", Class.forName("android.net.Network"));
            Object wifiFallback = null;
            Object internetFallback = null;
            Object vpnFallback = null;
            for (Object network : networks) {
                Object caps = getCaps.invoke(cm, network);
                if (caps == null) {
                    continue;
                }
                boolean isVpn = hasTransport(caps, "TRANSPORT_VPN");
                boolean hasInternet = hasCapability(caps, "NET_CAPABILITY_INTERNET");
                boolean isWifi = hasTransport(caps, "TRANSPORT_WIFI");
                boolean isEthernet = hasTransport(caps, "TRANSPORT_ETHERNET");
                if (isVpn) {
                    if (vpnFallback == null && hasInternet) {
                        vpnFallback = network;
                    }
                    continue;
                }
                if ((isWifi || isEthernet) && hasInternet && wifiFallback == null) {
                    wifiFallback = network;
                }
                if (hasInternet && internetFallback == null) {
                    internetFallback = network;
                }
            }
            if (wifiFallback != null) {
                out.add(wifiFallback);
            }
            if (internetFallback != null && internetFallback != wifiFallback) {
                out.add(internetFallback);
            }
            if (vpnFallback != null) {
                if (out.isEmpty()) {
                    logResolveTrouble("event=net_pick_vpn_fallback networks=" + networks.length);
                }
                out.add(vpnFallback);
            }
        } catch (Throwable t) {
            logResolveTrouble("event=net_pick_failed detail=" + describe(t));
            return out;
        }
        Object lastGood = sLastGoodNetwork;
        if (lastGood != null) {
            int at = indexOfSameNetwork(out, lastGood);
            if (at > 0) {
                out.remove(at);
                out.add(0, lastGood);
            }
        }
        return out;
    }

    /**
     * 挑一个"能把包发到公网"的网络（建连用：{@code Network.bindSocket} 只接受一个）。
     *
     * <p>就是 {@link #usableNetworks()} 的第一个；拿不到返回 null，调用方退回"不绑网络"。
     */
    private static Object pickUsableNetwork() {
        List<Object> networks = usableNetworks();
        return networks.isEmpty() ? null : networks.get(0);
    }

    /** 记下这次解析成功的网络，下次优先用它 */
    private static void rememberGoodNetwork(Object network) {
        sLastGoodNetwork = network;
    }

    private static volatile Object sLastGoodNetwork;

    /** 两个 {@code Network} 是不是同一个网络（按 NetId 比，不依赖 toString 的格式） */
    private static boolean sameNetwork(Object a, Object b) {
        try {
            java.lang.reflect.Method netId = a.getClass().getMethod("getNetId");
            return netId.invoke(a).equals(netId.invoke(b));
        } catch (Throwable t) {
            return a.toString().equals(b.toString());
        }
    }

    private static int indexOfSameNetwork(List<Object> networks, Object wanted) {
        for (int i = 0; i < networks.size(); i++) {
            if (sameNetwork(networks.get(i), wanted)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasTransport(Object caps, String field) {
        try {
            int wanted = NetworkCapabilitiesFields.transport(field);
            java.lang.reflect.Method has = caps.getClass().getMethod("hasTransport", int.class);
            return wanted != 0 && Boolean.TRUE.equals(has.invoke(caps, wanted));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasCapability(Object caps, String field) {
        try {
            int wanted = NetworkCapabilitiesFields.capability(field);
            java.lang.reflect.Method has = caps.getClass().getMethod("hasCapability", int.class);
            return wanted != 0 && Boolean.TRUE.equals(has.invoke(caps, wanted));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 相册进程的 Context。由 {@code GalleryHooks} 在构造客户端前塞进来；
     * 拿不到就退回"不绑定网络"的旧行为（PC 回归与纯 JVM 环境下没有 android.net）。
     */
    private static volatile Object sHostContext;

    /** 由注入侧设置：给 {@link #pickUsableNetwork()} 一个能取 ConnectivityManager 的 Context */
    public static void setHostContext(Object context) {
        sHostContext = context;
    }

    private static Object hostContext() {
        return sHostContext;
    }

    /** 缓存 {@code NetworkCapabilities} 里的常量值，避免每次反射取字段 */
    private static final class NetworkCapabilitiesFields {
        private static final java.util.Map<String, Integer> TRANSPORTS = new java.util.HashMap<>();
        private static final java.util.Map<String, Integer> CAPABILITIES = new java.util.HashMap<>();

        static {
            for (String name : new String[]{"TRANSPORT_WIFI", "TRANSPORT_ETHERNET", "TRANSPORT_VPN",
                    "TRANSPORT_CELLULAR"}) {
                try {
                    Class<?> cls = Class.forName("android.net.NetworkCapabilities");
                    int value = cls.getField(name).getInt(null);
                    TRANSPORTS.put(name, value);
                } catch (Throwable ignored) {
                    // 拿不到就不认这个 transport，判定自然为 false
                }
            }
            for (String name : new String[]{"NET_CAPABILITY_INTERNET", "NET_CAPABILITY_VALIDATED"}) {
                try {
                    Class<?> cls = Class.forName("android.net.NetworkCapabilities");
                    int value = cls.getField(name).getInt(null);
                    CAPABILITIES.put(name, value);
                } catch (Throwable ignored) {
                    // 同上
                }
            }
        }

        static int transport(String name) {
            Integer value = TRANSPORTS.get(name);
            return value == null ? 0 : value;
        }

        static int capability(String name) {
            Integer value = CAPABILITIES.get(name);
            return value == null ? 0 : value;
        }
    }

    private Socket plainSocket(String host, int port) throws IOException {
        return plainSocket(host, port, null);
    }

    private Socket plainSocket(String host, int port, RangeCall rangeCall) throws IOException {
        Socket socket = new Socket();
        mPendingSocket = socket;
        // A close can win between the range entry check and this registration. Publish the
        // socket first, then check the handle so either side closes it without reconnecting.
        ensureRangeActive(rangeCall, socket);
        InetAddress address = addressFor(host);
        ensureRangeActive(rangeCall, socket);
        // 关键：把**建连**也绑到那个能出网的网络上。
        // 只解析对是不够的 —— 解析出来的 IP 若仍按线程默认的 UID 路由发出去，
        // 一样会掉进那条没有默认路由的 VPN 表（见 addressFor 的说明）。
        // Network.bindSocket 在 minSdk 28 上可用，且是标准做法（平台 HTTP 栈就是这么干的）。
        bindSocketToUsableNetwork(socket);
        ensureRangeActive(rangeCall, socket);
        try {
            socket.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT);
            // 握手阶段也得有上限，否则卡在对端不回应时会一直等下去。
            // exchange() 随后会按请求体大小把它换成真正的读超时
            socket.setSoTimeout(CONNECT_TIMEOUT * 2);
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            if (mPendingSocket == socket) mPendingSocket = null;
            throw e;
        }
    }

    private void ensureRangeActive(RangeCall rangeCall, Socket pending)
            throws IOException {
        if (rangeCall != null && rangeCall.isClosed()) {
            closeQuietly(pending);
            if (mPendingSocket == pending) mPendingSocket = null;
            throw new IOException("range request was cancelled");
        }
    }

    /** 把这条 socket 绑到 {@link #pickUsableNetwork()} 挑出来的网络上；挑不出来就不绑 */
    private static void bindSocketToUsableNetwork(Socket socket) {
        Object network = pickUsableNetwork();
        if (network == null) {
            return;
        }
        try {
            network.getClass().getMethod("bindSocket", java.net.Socket.class)
                    .invoke(network, socket);
        } catch (Throwable t) {
            // 绑不上就按默认路由走，等于旧行为；不能因此让整次上传失败
        }
    }

    private SSLSocket tlsSocket(String host, int port) throws IOException {
        return tlsSocket(host, port, null);
    }

    private SSLSocket tlsSocket(String host, int port, RangeCall rangeCall) throws IOException {
        // 平台默认信任库（Android 上是系统 CA 那套），与 HttpsURLConnection 同源
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        Socket raw = plainSocket(host, port, rangeCall);
        SSLSocket socket;
        try {
            // 这里必须传**主机名**，不能传解析出来的 IP 字面量。两条理由：
            //
            // ① "传 IP 免得 createSocket 再解析一次" 这个担心是不成立的。
            //    本机 Android 的 Conscrypt 里，`OpenSSLSocketFactoryImpl.createSocket(Socket, String,
            //    int, boolean)` 先查一遍 `socket.isConnected()`（没连上直接抛 SocketException），
            //    然后只是把参数克隆一份交给 `Platform.createFileDescriptorSocket` /
            //    `createEngineSocket` —— 整个 conscrypt dex 里 `java/net/InetAddress;->getByName`
            //    出现 **0 次**（证据：把 /apex/com.android.conscrypt/javalib/conscrypt.jar 里的
            //    classes.dex 用 dexdump 全量搜过）。JDK 侧同样不解析。而 socket 此时**已经连上了**
            //    （上面 plainSocket 用我们解析并绑好网络的地址连的），也不可能再解析。
            //
            // ② 传 IP 会**真的**削弱域名核对。JSSE 的会话缓存与域名核对都以 peer host 为键：
            //    传 IP 就等于把 `localhost` 与 `127.0.0.1` 当成同一个 peer，前一次握手留下的会话
            //    会被另一个主机名**复用**，而会话复用会整个跳过证书链与域名核对。
            //    PC 回归那条负向用例正是这么抓出来的：先连 localhost（成功），紧接着连 127.0.0.1
            //    也通过了 —— 而单独连 127.0.0.1 是失败的。传主机名各是各的键，绕不过去。
            socket = (SSLSocket) factory.createSocket(raw, host, port, true);
            // Keep the raw socket cancellable through TLS handshake.
            mPendingSocket = raw;
            ensureRangeActive(rangeCall, raw);
            // SNI 必须补上：某些服务器（含本机这台 OpenList）按 SNI 选证书/走哪套配置
            javax.net.ssl.SSLParameters params = socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            try {
                params.setServerNames(java.util.Collections.singletonList(
                        new javax.net.ssl.SNIHostName(host)));
            } catch (Throwable t) {
                // 极老的平台没有 SNIHostName：退回不支持 SNI，但域名核对照旧
            }
            socket.setSSLParameters(params);
            socket.startHandshake();
            ensureRangeActive(rangeCall, raw);
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(raw);
            if (mPendingSocket == raw) mPendingSocket = null;
            throw e;
        }
    }

    private byte[] requestHead(String method, String host, int port, String target,
            File file, byte[] body, long length, int depth, String destination,
            String overwrite) {
        return requestHead(method, host, port, target, file, body, length, depth,
                destination, overwrite, null);
    }

    private byte[] requestHead(String method, String host, int port, String target,
            File file, byte[] body, long length, int depth, String destination,
            String overwrite, String range) {
        // 带 Range 的旧调用方一律 close：它们读完（或读一半）就把连接扔了，边界不可信。
        // 想复用连接的调用方（直链探测）显式传 keep-alive。
        return requestHead(method, host, port, target, file, body, length, depth,
                destination, overwrite, range, range == null, 0L);
    }

    private byte[] requestHead(String method, String host, int port, String target,
            File file, byte[] body, long length, int depth, String destination,
            String overwrite, String range, boolean keepAlive, long uploadMtimeMs) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
                .append("Host: ").append(hostHeader(host, port)).append("\r\n")
                .append("Connection: ").append(keepAlive ? "keep-alive" : "close")
                .append("\r\n")
                .append("Accept-Encoding: identity\r\n");
        if (mAuthHeader != null) {
            sb.append("Authorization: ").append(mAuthHeader).append("\r\n");
        }
        if (range != null) {
            sb.append("Range: ").append(range).append("\r\n");
        }
        if ("PROPFIND".equals(method)) {
            if (depth >= 0) {
                sb.append("Depth: ").append(depth).append("\r\n");
            }
            sb.append("Content-Type: application/xml; charset=utf-8\r\n")
                    .append("Content-Length: ").append(length).append("\r\n");
        } else if ("PUT".equals(method)) {
            sb.append("Content-Length: ").append(length).append("\r\n")
                    .append("Content-Type: ").append(contentType(file)).append("\r\n");
            if (uploadMtimeMs > 0L) {
                // 时间随字节一起交给服务器：X-OC-MTime 是 Nextcloud/ownCloud 的事实标准，
                // Last-Modified 是 WebDAV 里唯一被普遍接受的"这个对象属于何时"。
                // 两条都发、都不保证生效 —— 生效与否由上传侧 PROPFIND 回读校验（见 UploadQueue）。
                sb.append("X-OC-MTime: ").append(uploadMtimeMs / 1000L).append("\r\n")
                        .append("Last-Modified: ").append(httpDate(uploadMtimeMs)).append("\r\n");
            }
        } else if ("MOVE".equals(method) || "COPY".equals(method)) {
            // Destination 是**绝对 URL**（RFC 4918 要求），且其中的路径必须已百分号转义 ——
            // 调用方传进来的就已经是转义好的完整 URL
            sb.append("Destination: ").append(destination).append("\r\n");
            if (overwrite != null) {
                sb.append("Overwrite: ").append(overwrite).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String hostHeader(String host, int port) {
        // IPv6 字面量必须带方括号，URL.getHost() 返回的就是带括号的形式，直接拼
        if (port == 80 || port == 443) {
            return host;
        }
        return host + ":" + port;
    }

    /**
     * 把请求体写出去；文件按 64KB 一块读、边读边发，每块回调一次进度。
     *
     * <p>由 static 改成实例方法就是为了这个回调：它是"当前这一项传到哪了"的唯一来源
     * （{@code put()} 要等整个请求体发完、服务器复核过才返回，那时才知道结果已经太晚）。
     *
     * <p>回调在下游必须自己节流 —— 这里一个 600MB 的视频会回调上万次。
     *
     * <p>重发（keep-alive 连接被关后重试、404/409 补建目录后重试）会让 sent 归零重涨，
     * 客户端看到进度条回退一次。这比假装前进诚实，也说明那一项确实重传了。
     */
    private void writeBody(OutputStream out, File file, byte[] body, long length)
            throws IOException {
        if (length <= 0) {
            return;
        }
        if (file != null) {
            ProgressListener listener = mProgressListener;
            try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(file))) {
                byte[] buf = new byte[64 * 1024];
                int read;
                long sent = 0;
                while ((read = in.read(buf)) != -1) {
                    out.write(buf, 0, read);
                    sent += read;
                    if (listener != null) {
                        listener.onProgress(sent, length);
                    }
                }
            }
        } else if (body != null) {
            out.write(body);
        }
    }

    private static long sizeOf(File file, byte[] body) {
        if (file != null) {
            return file.length();
        }
        return body == null ? 0L : body.length;
    }

    private static int parseStatus(String statusLine) throws IOException {
        // HTTP/1.1 201 Created。按空白切而不是按单个空格：状态码前多打一个空格的服务器是存在的，
        // 用 split(" ") 会切出空串，把合法响应误判成畸形
        String[] parts = statusLine.trim().split("\\s+");
        int code = parts.length < 2 ? -1 : (int) parseLong(parts[1]);
        if (code <= 0) {
            throw new IOException("malformed status line: " + statusLine);
        }
        return code;
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 读满整段响应体，只留开头一段进日志。
     *
     * <p>复用连接前必须把体排空：留在缓冲里的字节会被下一条响应当成自己的开头读走。
     * 超出日志上限的部分也要跳掉，否则一条连接就废了。
     */
    private static String readCapped(BufferedReader reader, long bodyLen, int cap) {
        int want = (int) Math.min(bodyLen, cap);
        char[] buf = new char[Math.max(want, 0)];
        int total = 0;
        try {
            while (total < want) {
                int n = reader.read(buf, total, want - total);
                if (n < 0) {
                    break;
                }
                total += n;
            }
            long remaining = bodyLen - total;
            while (remaining > 0) {
                long skipped = reader.skip(remaining);
                if (skipped <= 0) {
                    break;
                }
                remaining -= skipped;
            }
        } catch (Throwable t) {
            // 排空与记日志都不该改变这次请求的结论
            Logger.d("event=body_drain_failed read=" + total + "/" + bodyLen);
        }
        return new String(buf, 0, total);
    }

    /** 长度未知时只取开头一段；连接随后会关掉，不需要排空 */
    private static String readCapped(BufferedReader reader, int cap) {
        char[] buf = new char[cap];
        try {
            int read = reader.read(buf);
            return read <= 0 ? "" : new String(buf, 0, read);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 读完一段分块响应体，只留开头一段进日志。
     *
     * <p>分块是 WebDAV 服务器回 201 时的常见形态（不给 Content-Length），
     * 不读完就没法复用连接；读到 0 长度块之后再吃掉拖尾头，边界就是干净的。
     */
    private static String readChunked(BufferedReader reader, int cap) {
        StringBuilder log = new StringBuilder();
        try {
            while (true) {
                String sizeLine = reader.readLine();
                if (sizeLine == null) {
                    return log.toString();
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                long size;
                try {
                    size = Long.parseLong(hex, 16);
                } catch (Throwable t) {
                    Logger.d("event=chunk_size_unparsable line=" + sizeLine);
                    return log.toString();
                }
                if (size == 0L) {
                    // 0 长度块后面是拖尾头，读到空行就结束了
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        // 拖尾头不关心
                    }
                    return log.toString();
                }
                long remaining = size;
                while (remaining > 0) {
                    int want = (int) Math.min(remaining, 4096);
                    char[] buf = new char[want];
                    int total = 0;
                    while (total < want) {
                        int n = reader.read(buf, total, want - total);
                        if (n < 0) {
                            break;
                        }
                        total += n;
                    }
                    if (total <= 0) {
                        return log.toString();
                    }
                    if (log.length() < cap) {
                        log.append(buf, 0, Math.min(total, cap - log.length()));
                    }
                    remaining -= total;
                }
                // 块数据后面的 CRLF
                if (reader.readLine() == null) {
                    return log.toString();
                }
            }
        } catch (Throwable t) {
            Logger.d("event=chunk_read_failed collected=" + log.length());
        }
        return log.toString();
    }

    /**
     * 排空的结果：日志用的开头一段，以及**这次排空到底有没有走到干净边界**。
     *
     * <p>为什么要这个标志（2026-10-06 真机实证）：早先两个排空函数都把异常吞掉然后照常返回，
     * 调用方无条件认为"体读完了、连接可以复用"。可实际上中途超时、遇到解析不了的分块长度行、
     * 或对端断开时，**响应体还剩一截留在 socket 缓冲里**；下一个请求从那里开始读，
     * 读到的就是残留字节 —— 真机日志里表现为
     * {@code conn_reopen reason=malformed status line: 8c37}（这是一行**分块长度**）、
     * {@code 10000}（同样）、以及一大段 {@code </D:propstat></D:response>} 的 XML 尾巴（一次被截断的
     * PROPFIND 列表）。一天里这类被迫重开有 **251 次**，每一次都白费一条连接和一次请求。
     * 所以排空必须自己作证：只有真正读到了终点才算干净，否则把这个连接丢掉重来。
     */
    static final class Drain {
        final String text;
        final boolean clean;

        Drain(String text, boolean clean) {
            this.text = text == null ? "" : text;
            this.clean = clean;
        }
    }

    /** 按 Content-Length 排空并如实报告是否读完 */
    private static Drain readCappedChecked(BufferedReader reader, long bodyLen, int cap) {
        int want = (int) Math.min(bodyLen, cap);
        char[] buf = new char[Math.max(want, 0)];
        int total = 0;
        try {
            while (total < want) {
                int n = reader.read(buf, total, want - total);
                if (n < 0) {
                    // 还没到声明的长度就 EOF：体是残的
                    return new Drain(new String(buf, 0, total), false);
                }
                total += n;
            }
            long remaining = bodyLen - total;
            while (remaining > 0) {
                long skipped = reader.skip(remaining);
                if (skipped <= 0) {
                    return new Drain(new String(buf, 0, total), false);
                }
                remaining -= skipped;
            }
        } catch (Throwable t) {
            // 排空失败不改这次请求的结论，但绝对不能再让这条连接被复用
            Logger.d("event=body_drain_failed read=" + total + "/" + bodyLen);
            return new Drain(new String(buf, 0, total), false);
        }
        return new Drain(new String(buf, 0, total), true);
    }

    /** 分块排空并如实报告是否读到终止块 */
    static Drain readChunkedChecked(BufferedReader reader, int cap) {
        StringBuilder log = new StringBuilder();
        try {
            while (true) {
                String sizeLine = reader.readLine();
                if (sizeLine == null) {
                    return new Drain(log.toString(), false);
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                long size;
                try {
                    size = Long.parseLong(hex, 16);
                } catch (Throwable t) {
                    Logger.d("event=chunk_size_unparsable line=" + sizeLine);
                    return new Drain(log.toString(), false);
                }
                if (size == 0L) {
                    // 0 长度块后面是拖尾头，读到空行才是真正的终点
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        // 拖尾头不关心
                    }
                    return new Drain(log.toString(), line != null);
                }
                long remaining = size;
                while (remaining > 0) {
                    int want = (int) Math.min(remaining, 4096);
                    char[] buf = new char[want];
                    int total = 0;
                    while (total < want) {
                        int n = reader.read(buf, total, want - total);
                        if (n < 0) {
                            break;
                        }
                        total += n;
                    }
                    if (total <= 0) {
                        return new Drain(log.toString(), false);
                    }
                    if (log.length() < cap) {
                        log.append(buf, 0, Math.min(total, cap - log.length()));
                    }
                    remaining -= total;
                }
                // 块数据后面的 CRLF
                if (reader.readLine() == null) {
                    return new Drain(log.toString(), false);
                }
            }
        } catch (Throwable t) {
            Logger.d("event=chunk_read_failed collected=" + log.length());
            return new Drain(log.toString(), false);
        }
    }

    private static String oneLine(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return text.isEmpty() ? "" : " server=" + text;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Throwable ignored) {
            // 连接已经用完，关不掉不影响结果
        }
    }

    // endregion

    // region 路径与杂项

    private static boolean isSuccess(int code) {
        return code >= 200 && code < 300;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String[] split(String path) {
        return path.replace("\\", "/").split("/");
    }

    private static String normalize(String remotePath) {
        if (remotePath == null || remotePath.isEmpty()) {
            return "/";
        }
        return remotePath.startsWith("/") ? remotePath : "/" + remotePath;
    }

    /**
     * 逐段转义后再拼 URL。曾经只有目录段转义、文件名直接拼，而相册里带空格、中文、#、%
     * 的文件名是常态：空格会让请求行在服务端被拆开、# 会被当成 fragment（后半段根本不发出去）、
     * % 会让服务端解出非法序列。顺带把重复的 // 收成单个，手填的根目录带斜杠也不会拼出空段。
     */
    private static String encodePath(String remotePath) {
        String normalized = normalize(remotePath);
        StringBuilder sb = new StringBuilder();
        for (String segment : split(normalized)) {
            if (segment.isEmpty()) {
                continue;
            }
            sb.append('/').append(encode(segment));
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private static String encode(String segment) {
        StringBuilder sb = new StringBuilder();
        for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean keep = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~';
            if (keep) {
                sb.append((char) c);
            } else {
                // 必须钉 Locale：阿拉伯语等区域下 %02X 会输出本地数字，转义串就不是合法 URL 了
                sb.append('%').append(String.format(Locale.US, "%02X", c));
            }
        }
        return sb.toString();
    }

    private static String parentOf(String remotePath) {
        String p = normalize(remotePath);
        int idx = p.lastIndexOf('/');
        return idx <= 0 ? "" : p.substring(1, idx);
    }

    /**
     * 时间分目录规则：{@code yyyy/MM}。上传与配置页的写入探测共用它，
     * 这样"测试连接"验的就是真正要写的那个目录（含建目录那一步），而不是它的父级。
     */
    public static String monthDir(long time) {
        return new SimpleDateFormat("yyyy/MM", Locale.US).format(new Date(time));
    }

    /** 已知的存储根前缀。长的排在前面，免得 /sdcard 先把 /storage/emulated/0 的匹配吃掉 */
    private static final String[] STORAGE_ROOTS = {
            "/storage/self/primary/", "/storage/emulated/0/", "/mnt/sdcard/", "/sdcard/"
    };
    /** 相册目录最多保留几级：再深对"按相册分"没帮助，反而平白多建一堆目录 */
    private static final int ALBUM_MAX_DEPTH = 4;

    /**
     * 从本地绝对路径推出相册目录，也就是相对存储根的那一段。
     *
     * <p>相册界面上是按文件夹分组的，备份只留年/月的话，用户到了 WebDAV 上就分不清
     * 哪张照片来自哪个相册。{@code /storage/emulated/0/DCIM/Camera/IMG.jpg} → {@code DCIM/Camera}。
     *
     * <p>不在已知存储根下（可移动存储）时连卷标一起带上，避免与主存储的同名目录撞车；
     * 完全推不出来时返回空串，由调用方决定退回哪种分法。
     */
    public static String albumDirOf(String absolutePath) {
        if (absolutePath == null) {
            return "";
        }
        String path = absolutePath.trim().replace('\\', '/');
        String relative = null;
        for (String root : STORAGE_ROOTS) {
            if (path.startsWith(root)) {
                relative = path.substring(root.length());
                break;
            }
        }
        if (relative == null && path.startsWith("/storage/")) {
            // /storage/XXXX-XXXX/DCIM/...：卷标一起带上，别和主存储的同名目录混在一起
            relative = path.substring("/storage/".length());
        }
        if (relative == null) {
            return "";
        }
        int lastSlash = relative.lastIndexOf('/');
        if (lastSlash <= 0) {
            // 直接躺在存储根下的文件没有相册目录可言
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int kept = 0;
        for (String segment : relative.substring(0, lastSlash).split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                continue;
            }
            if (kept >= ALBUM_MAX_DEPTH) {
                break;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(segment);
            kept++;
        }
        return sb.toString();
    }

    /**
     * 把两段路径拼成 a/b 形式：去掉首尾斜杠、统一反斜杠、收成单个分隔符，中间的分段保持原样。     * 远端根目录是手填的，前后斜杠与重复斜杠都会拼出空段；上传与界面的写入探测共用这一条，
     * 保证"探测的路径"和"真正要写的路径"是同一个。
     */
    public static String joinPath(String base, String child) {
        String head = base == null ? "" : base.trim().replace('\\', '/');
        while (head.startsWith("/")) {
            head = head.substring(1);
        }
        while (head.endsWith("/")) {
            head = head.substring(0, head.length() - 1);
        }
        String tail = child == null ? "" : child.trim().replace('\\', '/');
        while (tail.startsWith("/")) {
            tail = tail.substring(1);
        }
        return head.isEmpty() ? tail : head + "/" + tail;
    }

    private static String buildAuthHeader(String username, String password) {
        if (username == null || username.isEmpty()) {
            return null;
        }
        String raw = username + ":" + (password == null ? "" : password);
        return "Basic " + base64NoWrap(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Standard base64 without line wrapping (RFC 4648). Pure Java so JVM unit tests do not need
     * android.util.Base64 (which is a stub in the local unit-test runtime).
     */
    static String base64NoWrap(byte[] data) {
        if (data == null || data.length == 0) return "";
        char[] table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            out.append(table[b0 >>> 2]);
            out.append(table[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            out.append(i + 1 < data.length ? table[((b1 & 0x0f) << 2) | (b2 >>> 6)] : '=');
            out.append(i + 2 < data.length ? table[b2 & 0x3f] : '=');
        }
        return out.toString();
    }

    private static String contentType(File file) {
        return file == null ? "text/plain" : guessMime(file.getName());
    }

    private static String guessMime(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".heic")) {
            return "image/heic";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (lower.endsWith(".mov")) {
            return "video/quicktime";
        }
        return "application/octet-stream";
    }

    // endregion
}
