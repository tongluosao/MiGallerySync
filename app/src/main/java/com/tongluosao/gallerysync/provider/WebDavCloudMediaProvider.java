package com.tongluosao.gallerysync.provider;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.CloudMediaProvider;
import android.provider.CloudMediaProviderContract;
import android.util.Log;

import com.tongluosao.gallerysync.core.Config;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * P2.9 —— 模块自己的 {@link CloudMediaProvider}（PoC）。
 *
 * <p><b>为什么要有这个类</b>：OS4（HyperOS 4）起相册把"小米云的云端库"整体收进了系统的
 * Photo Picker / {@code MediaProvider} 的 cloud provider 模型。模块之前的接入点全是
 * {@code com.miui.gallery} 进程里的 hook，一旦相册换实现，那条链路就整段消失。这个 provider
 * 是唯一一条<b>不依赖相册内部实现</b>的对外接口：系统按 {@code android.content.action.CLOUD_MEDIA_PROVIDER}
 * 找到我们，调用下面这几个回调拿目录和字节。
 *
 * <p><b>本轮只做"能不能被认领"</b>：契约要求的方法全部实现、能返回合法游标和可读的文件描述符，
 * 数据来源是（1）{@code files/cloudmedia/index.jsonl} 这个导出的 WebDAV 索引 + （2）一个内置的
 * 演示项。它<b>不做</b>：不主动上传、不主动下载、不监听相册、不做增量同步代次、不实现
 * {@code onGetCapabilities} 之外的搜索/分类/媒体集回调（用父类默认实现，返回空表）。
 * 真机 15 分钟实验只回答一个问题：HyperOS 4 的 Photo Picker 会不会把这个 authority 拉起来。
 *
 * <p><b>索引文件格式</b>（每行一条，{@code \t} 分隔，{@code #} 开头与空行忽略）：
 * <pre>
 * remotePath	sizeBytes	dateTakenMillis	sha1	rowId	localPath
 * DCIM/Camera/IMG_0001.jpg	4312345	1716000000000	&lt;40 位 sha1&gt;	123456	/storage/emulated/0/DCIM/Camera/IMG_0001.jpg
 * </pre>
 * 只有前 3 列必需。{@code localPath} 留空表示"远端有、本地还没有"——这种条目能出现在目录里，
 * 但 {@link #onOpenMedia} 会明确抛 {@link FileNotFoundException}，而不是返回零字节。
 *
 * <p><b>权限</b>：清单里声明的 {@code readPermission} 是系统 MediaProvider 才持有的签名级权限，
 * 第三方应用查不进来。也就是说这个 provider 的数据只会被系统自身读取，不需要我们再判调用方。
 *
 * <p><b>真机实验（约 15 分钟，不改系统、不刷机）</b>：
 * <ol>
 *   <li>{@code adb shell dumpsys package com.tongluosao.gallerysync | grep cloudmedia} 确认 provider 已注册；</li>
 *   <li>触发一次 MediaProvider 的云发现：{@code adb shell content query --uri content://media/cloud}；</li>
 *   <li>打开含 Photo Picker 的入口（相册里"从云端添加"、或任意 {@code ACTION_PICK_IMAGES}）；</li>
 *   <li>看 logcat：{@code adb logcat -s MgsCloudMedia}。出现
 *       {@code event=cloud_media_provider_ready} 说明 provider 被拉起来了，跟着出现
 *       {@code event=query_media} 才算真正被认领；</li>
 *   <li>被认领后在 Picker 里应该能看到"演示"相册里那张蓝底图。</li>
 * </ol>
 * 若 MediaProvider 只认白名单包名（HyperOS 有可能），这里会一条日志都没有 —— 那就是本轮的结论，
 * 记进验收报告，不要为了"让它出现"去改系统。
 *
 * <p><b>JVM 单测</b>：目录逻辑全部在 {@link Catalog} 里（纯 Java，不碰 Android），
 * {@code WebDavCloudMediaProviderTest} 直接钉分页、相册聚合、MIME 推断与索引解析的边界。
 */
public class WebDavCloudMediaProvider extends CloudMediaProvider {

    private static final String TAG = "MgsCloudMedia";

    /** 清单里 {@code android:authorities} 必须与此一致，也用作 media collection id。 */
    static final String AUTHORITY = "com.tongluosao.gallerysync.cloudmedia";
    /** 清单 intent-filter 的 action，系统据此发现 cloud provider。 */
    static final String ACTION_CLOUD_MEDIA_PROVIDER = "android.content.action.CLOUD_MEDIA_PROVIDER";
    /** 系统 MediaProvider 持有的读权限：只有它（Picker 的后端）能查进来。 */
    static final String PERMISSION_MANAGE_CLOUD_MEDIA_PROVIDERS =
            "com.android.providers.media.permission.MANAGE_CLOUD_MEDIA_PROVIDERS";

    /** 索引与演示素材都放在这里（{@code files/cloudmedia}、{@code cache/cloudmedia}）。 */
    static final String INDEX_DIR = "cloudmedia";
    static final String INDEX_FILE = "index.jsonl";
    static final String DEMO_FILE = "demo-1.jpg";
    static final String THUMB_DIR = "thumbs";

    /** 演示项：与真实索引无关，永远存在，用来判断"provider 到底有没有被拉起来"。 */
    static final String DEMO_ID = "demo-1";
    static final String DEMO_REMOTE_PATH = "演示/demo-1.jpg";
    static final String DEMO_ALBUM_ID = "演示";

    static final int PAGE_SIZE_DEFAULT = 100;
    static final int PAGE_SIZE_MAX = 1000;
    static final int MAX_ENTRIES = 20_000;
    /** PoC 自用的升序排序值；系统契约只定义了 {@code SORT_ORDER_DESC_DATE_TAKEN}。 */
    static final int SORT_ORDER_ASC_DATE_TAKEN = 1;

    private static final String[] MEDIA_COLUMNS = new String[]{
            CloudMediaProviderContract.MediaColumns.ID,
            CloudMediaProviderContract.MediaColumns.MIME_TYPE,
            CloudMediaProviderContract.MediaColumns.DATE_TAKEN_MILLIS,
            CloudMediaProviderContract.MediaColumns.SIZE_BYTES,
            CloudMediaProviderContract.MediaColumns.WIDTH,
            CloudMediaProviderContract.MediaColumns.HEIGHT,
            CloudMediaProviderContract.MediaColumns.DURATION_MILLIS,
            CloudMediaProviderContract.MediaColumns.IS_FAVORITE,
            CloudMediaProviderContract.MediaColumns.STANDARD_MIME_TYPE_EXTENSION,
    };

    private static final String[] ALBUM_COLUMNS = new String[]{
            CloudMediaProviderContract.AlbumColumns.ID,
            CloudMediaProviderContract.AlbumColumns.DISPLAY_NAME,
            CloudMediaProviderContract.AlbumColumns.MEDIA_COVER_ID,
            CloudMediaProviderContract.AlbumColumns.MEDIA_COUNT,
            CloudMediaProviderContract.AlbumColumns.DATE_TAKEN_MILLIS,
    };

    private static final String[] DELETED_COLUMNS = new String[]{
            CloudMediaProviderContract.MediaColumns.ID,
            CloudMediaProviderContract.MediaColumns.DATE_TAKEN_MILLIS,
    };

    /** 极小（16x16、713 字节）的合法 JPEG，只为了让演示相册有可解码的缩略图。 */
    private static final String DEMO_JPEG_BASE64 =
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19i" +
            "Z2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2Nj" +
            "Y2NjY2NjY2P/wAARCAAQABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUF" +
            "BAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVW" +
            "V1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi" +
            "4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAEC" +
            "AxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVm" +
            "Z2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq" +
            "8vP09fb3+Pn6/9oADAMBAAIRAxEAPwAZoYLe2zaxSNJGWZnZ853sOzAdAKFaGe3ucWsUbRxhlZGfOd6juxHQmhlhnt7bN1FG0cZV" +
            "ldXznex7KR0IoVYYLe5xdRSNJGFVUV853qe6gdAa9X+uvc8s/9k=";

    /** 应用上下文；{@link #onCreate()} 里取。为 null 表示 provider 不可用。 */
    private Context mAppContext;

    // ------------------------------------------------------------------
    // CloudMediaProvider 回调
    // ------------------------------------------------------------------

    /**
     * API 33 以下直接拒绝：父类在旧系统上不存在，返回 {@code false} 比抛
     * {@code NoClassDefFoundError} 好排查得多。
     */
    @Override
    public boolean onCreate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Log.w(TAG, "event=cloud_media_provider_skip reason=sdk_too_low sdk=" + Build.VERSION.SDK_INT);
            return false;
        }
        Context context = getContext();
        mAppContext = context == null ? null : context.getApplicationContext();
        if (mAppContext == null) {
            Log.w(TAG, "event=cloud_media_provider_skip reason=no_context");
            return false;
        }
        Log.i(TAG, "event=cloud_media_provider_ready authority=" + AUTHORITY
                + " index=" + indexFile().getAbsolutePath()
                + " entries=" + entries().size());
        return true;
    }

    @Override
    public Bundle onGetMediaCollectionInfo(Bundle extras) {
        Bundle info = new Bundle();
        info.putString(CloudMediaProviderContract.MediaCollectionInfo.MEDIA_COLLECTION_ID, AUTHORITY);
        // 同步代次：契约要求非 0。这里直接用索引文件的秒级 mtime —— 换了索引代次就变，
        // Picker 会重新拉目录，PoC 阶段这个语义刚好够。
        info.putInt(CloudMediaProviderContract.MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION,
                (int) generation());
        info.putString(CloudMediaProviderContract.MediaCollectionInfo.ACCOUNT_NAME, accountName());
        return info;
    }

    @Override
    public Cursor onQueryMedia(Bundle extras) {
        Bundle safe = extras == null ? Bundle.EMPTY : extras;
        try {
            List<Entry> all = entries();
            int sortOrder = safe.getInt(CloudMediaProviderContract.EXTRA_SORT_ORDER,
                    CloudMediaProviderContract.SORT_ORDER_DESC_DATE_TAKEN);
            int pageSize = safe.getInt(CloudMediaProviderContract.EXTRA_PAGE_SIZE, PAGE_SIZE_DEFAULT);
            String pageToken = safe.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN);
            String albumId = safe.getString(CloudMediaProviderContract.EXTRA_ALBUM_ID);
            Page page = Catalog.page(all, albumId, sortOrder, pageSize, pageToken);
            Log.i(TAG, "event=query_media album=" + albumId + " pageSize=" + pageSize
                    + " token=" + pageToken + " rows=" + page.entries.size()
                    + " next=" + page.nextPageToken);
            return mediaCursor(page);
        } catch (Throwable t) {
            Log.e(TAG, "event=query_media_failed detail=" + t, t);
            return mediaCursor(new Page(Collections.<Entry>emptyList(), null));
        }
    }

    @Override
    public Cursor onQueryAlbums(Bundle extras) {
        try {
            List<Album> albums = Catalog.albums(entries());
            MatrixCursor cursor = new MatrixCursor(ALBUM_COLUMNS, albums.size());
            for (Album album : albums) {
                cursor.addRow(new Object[]{
                        album.id,
                        album.displayName,
                        album.coverId,
                        album.mediaCount,
                        album.dateTakenMillis,
                });
            }
            Log.i(TAG, "event=query_albums rows=" + albums.size());
            return cursor;
        } catch (Throwable t) {
            Log.e(TAG, "event=query_albums_failed detail=" + t, t);
            return new MatrixCursor(ALBUM_COLUMNS, 0);
        }
    }

    /**
     * 删除同步（P2.9 不做）：返回空表而不是 {@code null}。返回 null 会让 MediaProvider 把
     * "没有删除"当成契约违规并打异常，空游标才是"我们还没有已删除项"的正确表达。
     */
    @Override
    public Cursor onQueryDeletedMedia(Bundle extras) {
        return new MatrixCursor(DELETED_COLUMNS, 0);
    }

    @Override
    public ParcelFileDescriptor onOpenMedia(String mediaId, Bundle extras,
            CancellationSignal cancellationSignal) throws FileNotFoundException {
        File file = resolveFile(mediaId, false);
        Log.i(TAG, "event=open_media id=" + mediaId + " file=" + file.getAbsolutePath()
                + " bytes=" + file.length());
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public AssetFileDescriptor onOpenPreview(String mediaId, Point size, Bundle extras,
            CancellationSignal cancellationSignal) throws FileNotFoundException {
        File file = resolveFile(mediaId, true);
        Log.i(TAG, "event=open_preview id=" + mediaId + " file=" + file.getAbsolutePath()
                + " bytes=" + file.length() + " requested=" + (size == null ? "-" : size.x + "x" + size.y));
        ParcelFileDescriptor pfd =
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        return new AssetFileDescriptor(pfd, 0, file.length());
    }

    // ------------------------------------------------------------------
    // 数据来源
    // ------------------------------------------------------------------

    /** 当前目录：真实索引（若有）+ 演示项。每次查询重读，PoC 阶段不值得缓存。 */
    List<Entry> entries() {
        List<Entry> indexed = Catalog.parseIndex(readIndexLines());
        return Catalog.merge(indexed, Catalog.demoEntries(System.currentTimeMillis()));
    }

    private List<String> readIndexLines() {
        File file = indexFile();
        if (!file.isFile()) {
            return Collections.emptyList();
        }
        try {
            return Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "event=index_read_failed file=" + file.getAbsolutePath() + " detail=" + e);
            return Collections.emptyList();
        }
    }

    File indexFile() {
        return new File(new File(mAppContext.getFilesDir(), INDEX_DIR), INDEX_FILE);
    }

    private File cacheDir() {
        return new File(mAppContext.getCacheDir(), INDEX_DIR);
    }

    private File demoFile() {
        return new File(cacheDir(), DEMO_FILE);
    }

    /**
     * 解析这次要打开的文件。
     *
     * @param preview true 时要缩略图缓存（{@code cache/cloudmedia/thumbs/<id>.jpg}），没有就从
     *                源文件/演示图复制一份；false 时要原图
     */
    private File resolveFile(String mediaId, boolean preview) throws FileNotFoundException {
        if (mediaId == null || mediaId.isEmpty()) {
            throw new FileNotFoundException("empty media id");
        }
        Entry entry = Catalog.find(entries(), mediaId);
        if (entry == null) {
            throw new FileNotFoundException("unknown media id: " + mediaId);
        }
        File source;
        if (entry.demo) {
            source = ensureDemoFile();
        } else if (entry.localPath != null) {
            source = new File(entry.localPath);
            if (!source.isFile()) {
                throw new FileNotFoundException("indexed local file missing: " + entry.localPath);
            }
        } else {
            // 远端有、本地没有：PoC 不做按需下载，必须明确失败而不是给零字节
            throw new FileNotFoundException("remote-only entry, no local copy: " + entry.remotePath);
        }
        if (!preview) {
            return source;
        }
        return ensureThumbnail(entry, source);
    }

    private File ensureThumbnail(Entry entry, File source) throws FileNotFoundException {
        File dir = new File(cacheDir(), THUMB_DIR);
        File thumb = new File(dir, safeName(entry.id) + ".jpg");
        if (thumb.isFile() && thumb.length() > 0) {
            return thumb;
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new FileNotFoundException("cannot create thumb dir: " + dir);
        }
        try {
            Files.copy(source.toPath(), thumb.toPath());
        } catch (IOException | RuntimeException e) {
            throw new FileNotFoundException("thumbnail copy failed: " + e);
        }
        return thumb;
    }

    private synchronized File ensureDemoFile() throws FileNotFoundException {
        File demo = demoFile();
        if (demo.isFile() && demo.length() > 0) {
            return demo;
        }
        File dir = demo.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new FileNotFoundException("cannot create demo dir: " + dir);
        }
        try (FileOutputStream out = new FileOutputStream(demo)) {
            out.write(Catalog.demoJpegBytes());
        } catch (IOException | RuntimeException e) {
            throw new FileNotFoundException("demo materialize failed: " + e);
        }
        return demo;
    }

    private static String safeName(String id) {
        StringBuilder sb = new StringBuilder(id.length());
        for (int i = 0; i < id.length() && sb.length() < 96; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        return sb.length() == 0 ? "entry" : sb.toString();
    }

    private long generation() {
        long millis = indexFile().lastModified();
        return Math.max(1L, millis / 1000L);
    }

    /**
     * 展示名：能读到模块配置就带上 WebDAV 地址，让用户在 Picker 里一眼认出这是哪台服务器。
     * 读不到（模块进程里没有 remote prefs）时降级成固定文案，绝不抛。
     */
    private String accountName() {
        try {
            Config config = Config.from(
                    mAppContext.getSharedPreferences(Config.PREF_GROUP, Context.MODE_PRIVATE));
            if (config != null && config.isReady()) {
                return "WebDAV · " + config.getBaseUrl();
            }
        } catch (Throwable t) {
            Log.d(TAG, "event=account_name_unavailable detail=" + t);
        }
        return "WebDAV · 未配置";
    }

    private Cursor mediaCursor(Page page) {
        MatrixCursor cursor = new MatrixCursor(MEDIA_COLUMNS, page.entries.size());
        for (Entry entry : page.entries) {
            cursor.addRow(new Object[]{
                    entry.id,
                    entry.mimeType,
                    entry.dateTakenMillis,
                    entry.sizeBytes,
                    entry.width,
                    entry.height,
                    entry.durationMillis,
                    0,
                    0,
            });
        }
        if (page.nextPageToken != null) {
            Bundle extras = new Bundle();
            extras.putString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN, page.nextPageToken);
            cursor.setExtras(extras);
        }
        return cursor;
    }

    // ------------------------------------------------------------------
    // 纯 Java 目录模型（不碰 Android，JVM 单测直接钉）
    // ------------------------------------------------------------------

    /** 一条媒体。字段全是 final，{@link #Catalog} 负责构造。 */
    static final class Entry {
        final String id;
        final String remotePath;
        final String mimeType;
        final long dateTakenMillis;
        final long sizeBytes;
        final int width;
        final int height;
        final long durationMillis;
        /** 本地绝对路径；null 表示远端有、本地还没有。 */
        final String localPath;
        final String albumId;
        /** true 表示内置演示项（不是真备份）。 */
        final boolean demo;

        Entry(String id, String remotePath, String mimeType, long dateTakenMillis, long sizeBytes,
                int width, int height, long durationMillis, String localPath, String albumId,
                boolean demo) {
            this.id = id;
            this.remotePath = remotePath;
            this.mimeType = mimeType;
            this.dateTakenMillis = Math.max(0L, dateTakenMillis);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.durationMillis = Math.max(0L, durationMillis);
            this.localPath = localPath;
            this.albumId = albumId == null ? "" : albumId;
            this.demo = demo;
        }

        boolean isVideo() {
            return mimeType != null && mimeType.startsWith("video/");
        }

        String fileName() {
            int slash = remotePath.lastIndexOf('/');
            return slash < 0 ? remotePath : remotePath.substring(slash + 1);
        }
    }

    /** 一个相册（这里的一级目录就是相册，与模块 album 布局一致）。 */
    static final class Album {
        final String id;
        final String displayName;
        final String coverId;
        final int mediaCount;
        final long dateTakenMillis;

        Album(String id, String displayName, String coverId, int mediaCount, long dateTakenMillis) {
            this.id = id == null ? "" : id;
            this.displayName = displayName == null ? "" : displayName;
            this.coverId = coverId;
            this.mediaCount = mediaCount;
            this.dateTakenMillis = dateTakenMillis;
        }
    }

    /** 一页结果；{@code nextPageToken} 为 null 表示没有下一页。 */
    static final class Page {
        final List<Entry> entries;
        final String nextPageToken;

        Page(List<Entry> entries, String nextPageToken) {
            this.entries = entries;
            this.nextPageToken = nextPageToken;
        }
    }

    /**
     * 目录的全部纯逻辑：索引解析、id 生成、MIME 推断、相册聚合、排序分页。
     *
     * <p>刻意不引用任何 Android 类型：{@code android.jar} 的单测桩会抛 {@code Stub!}，
     * 把这一层摘出来以后所有边界都能在 JVM 里跑。
     */
    static final class Catalog {

        private Catalog() {
        }

        /**
         * 解析索引导出文件。
         *
         * <p>容错策略：坏行跳过而不是整份丢掉——这份文件是人工/脚本导出的，一行写坏不该让
         * Picker 整个空掉。同一 id 的重复行只保留第一条（导出工具可能追加写完）。
         */
        static List<Entry> parseIndex(List<String> lines) {
            if (lines == null || lines.isEmpty()) {
                return Collections.emptyList();
            }
            Set<String> seen = new LinkedHashSet<>();
            List<Entry> out = new ArrayList<>();
            for (String raw : lines) {
                if (out.size() >= MAX_ENTRIES) {
                    break;
                }
                if (raw == null) {
                    continue;
                }
                String trimmed = raw.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                // 注意：不能先把整行 trim 再切分。首列是路径，写成空串时行首就是一个制表符，
                // 先 trim 会把它吃掉，后面几列整体左移一列，"空路径"于是变成"路径=size"。
                String[] parts = raw.split("\t", -1);
                if (parts.length < 3) {
                    continue;
                }
                String remotePath = parts[0].trim();
                if (remotePath.isEmpty()) {
                    continue;
                }
                long size = parseLong(parts[1], -1L);
                if (size < 0L) {
                    continue;
                }
                long date = parts.length > 2 ? parseLong(parts[2], 0L) : 0L;
                String sha1 = parts.length > 3 ? emptyToNull(parts[3].trim()) : null;
                String rowId = parts.length > 4 ? emptyToNull(parts[4].trim()) : null;
                String localPath = parts.length > 5 ? emptyToNull(parts[5].trim()) : null;
                String id = mediaId(rowId, sha1, remotePath);
                if (!seen.add(id)) {
                    continue;
                }
                out.add(new Entry(id, remotePath, mimeTypeForPath(remotePath), date, size,
                        0, 0, 0L, localPath, albumIdForPath(remotePath), false));
            }
            return out;
        }

        /** 内置演示项：永远存在，用来区分"provider 没被拉起"和"provider 起来了但索引是空的"。 */
        static List<Entry> demoEntries(long dateTakenMillis) {
            long date = dateTakenMillis <= 0L ? 1L : dateTakenMillis;
            Entry demo = new Entry(DEMO_ID, DEMO_REMOTE_PATH, "image/jpeg", date,
                    demoJpegBytes().length, 16, 16, 0L, null, DEMO_ALBUM_ID, true);
            return Collections.singletonList(demo);
        }

        /** 索引在前、演示项在后；同 id 以索引为准。 */
        static List<Entry> merge(List<Entry> indexed, List<Entry> demo) {
            Map<String, Entry> byId = new LinkedHashMap<>();
            for (Entry entry : safe(indexed)) {
                byId.put(entry.id, entry);
            }
            for (Entry entry : safe(demo)) {
                if (!byId.containsKey(entry.id)) {
                    byId.put(entry.id, entry);
                }
            }
            return new ArrayList<>(byId.values());
        }

        /**
         * 稳定 id：优先相册行号（{@code row:}），其次 sha1（{@code sha1:}），最后退回远端路径。
         *
         * <p>为什么是这个顺序：Picker 会把 id 存进自己的数据库，重扫后必须还指向同一张图。
         * 行号最稳（相册重建行号会变），但它是相册自己给的锚点；sha1 次之；路径最后。
         */
        static String mediaId(String rowId, String sha1, String remotePath) {
            if (rowId != null && !rowId.isEmpty() && !"-".equals(rowId)) {
                return "row:" + rowId;
            }
            if (sha1 != null && sha1.length() == 40) {
                return "sha1:" + sha1.toLowerCase(Locale.ROOT);
            }
            return "path:" + (remotePath == null ? "" : remotePath);
        }

        /** 只认扩展名，够 PoC 用；真接入时要改成读文件头。 */
        static String mimeTypeForPath(String path) {
            if (path == null) {
                return "application/octet-stream";
            }
            int dot = path.lastIndexOf('.');
            if (dot < 0 || dot == path.length() - 1) {
                return "application/octet-stream";
            }
            String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
            switch (ext) {
                case "jpg":
                case "jpeg":
                    return "image/jpeg";
                case "png":
                    return "image/png";
                case "heic":
                    return "image/heic";
                case "heif":
                    return "image/heif";
                case "webp":
                    return "image/webp";
                case "gif":
                    return "image/gif";
                case "dng":
                    return "image/x-adobe-dng";
                case "mp4":
                case "m4v":
                    return "video/mp4";
                case "mov":
                    return "video/quicktime";
                case "mkv":
                    return "video/x-matroska";
                case "3gp":
                    return "video/3gpp";
                case "avi":
                    return "video/x-msvideo";
                default:
                    return "application/octet-stream";
            }
        }

        /** 远端相对路径的父目录就是相册；根目录用空串。 */
        static String albumIdForPath(String remotePath) {
            if (remotePath == null) {
                return "";
            }
            String path = remotePath.replace('\\', '/');
            int slash = path.lastIndexOf('/');
            if (slash <= 0) {
                return "";
            }
            return path.substring(0, slash);
        }

        /** 相册展示名：取相册 id 的最后一段；根目录给一个能读的固定名。 */
        static String albumDisplayName(String albumId) {
            if (albumId == null || albumId.isEmpty()) {
                return "WebDAV 根目录";
            }
            String id = albumId.replace('\\', '/');
            int slash = id.lastIndexOf('/');
            String name = slash < 0 ? id : id.substring(slash + 1);
            return name.isEmpty() ? "WebDAV 根目录" : name;
        }

        /** 按相册聚合；封面取该相册里最新的一张。 */
        static List<Album> albums(List<Entry> entries) {
            Map<String, List<Entry>> grouped = new LinkedHashMap<>();
            for (Entry entry : safe(entries)) {
                List<Entry> bucket = grouped.get(entry.albumId);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    grouped.put(entry.albumId, bucket);
                }
                bucket.add(entry);
            }
            List<Album> out = new ArrayList<>(grouped.size());
            for (Map.Entry<String, List<Entry>> bucket : grouped.entrySet()) {
                List<Entry> items = bucket.getValue();
                Entry cover = items.get(0);
                long latest = cover.dateTakenMillis;
                for (Entry item : items) {
                    if (item.dateTakenMillis > latest) {
                        latest = item.dateTakenMillis;
                        cover = item;
                    }
                }
                out.add(new Album(bucket.getKey(), albumDisplayName(bucket.getKey()),
                        cover.id, items.size(), latest));
            }
            Collections.sort(out, new Comparator<Album>() {
                @Override
                public int compare(Album a, Album b) {
                    if (a.dateTakenMillis != b.dateTakenMillis) {
                        return a.dateTakenMillis > b.dateTakenMillis ? -1 : 1;
                    }
                    return a.id.compareTo(b.id);
                }
            });
            return out;
        }

        /**
         * 排序 + 分页。
         *
         * <p>token 就是一个十进制偏移量。为什么不做游标式的"上一页最后一条"：索引文件是导出的
         * 静态表，翻页期间顺序不会变，偏移量足够，而且好调试（日志里能直接看懂）。
         * token 非法时从 0 开始，而不是抛异常 —— Picker 拿到异常会把整个云端库标成不可用。
         */
        static Page page(List<Entry> entries, String albumId, int sortOrder, int pageSize,
                String pageToken) {
            List<Entry> filtered = new ArrayList<>();
            boolean allAlbums = albumId == null || albumId.isEmpty();
            for (Entry entry : safe(entries)) {
                if (allAlbums || albumId.equals(entry.albumId)) {
                    filtered.add(entry);
                }
            }
            final boolean desc = sortOrder != SORT_ORDER_ASC_DATE_TAKEN;
            Collections.sort(filtered, new Comparator<Entry>() {
                @Override
                public int compare(Entry a, Entry b) {
                    if (a.dateTakenMillis != b.dateTakenMillis) {
                        if (desc) {
                            return a.dateTakenMillis > b.dateTakenMillis ? -1 : 1;
                        }
                        return a.dateTakenMillis < b.dateTakenMillis ? -1 : 1;
                    }
                    return a.id.compareTo(b.id);
                }
            });
            int size = pageSize <= 0 ? PAGE_SIZE_DEFAULT : Math.min(pageSize, PAGE_SIZE_MAX);
            int offset = parseOffset(pageToken, filtered.size());
            if (offset >= filtered.size()) {
                return new Page(Collections.<Entry>emptyList(), null);
            }
            int end = Math.min(filtered.size(), offset + size);
            List<Entry> slice = new ArrayList<>(filtered.subList(offset, end));
            String next = end < filtered.size() ? String.valueOf(end) : null;
            return new Page(slice, next);
        }

        static Entry find(List<Entry> entries, String mediaId) {
            if (mediaId == null) {
                return null;
            }
            for (Entry entry : safe(entries)) {
                if (mediaId.equals(entry.id)) {
                    return entry;
                }
            }
            return null;
        }

        /** 演示图的字节（每次解码一份，调用方可以随意持有）。 */
        static byte[] demoJpegBytes() {
            return Base64.getDecoder().decode(DEMO_JPEG_BASE64);
        }

        private static int parseOffset(String token, int total) {
            if (token == null || token.isEmpty()) {
                return 0;
            }
            try {
                int offset = Integer.parseInt(token.trim());
                return Math.max(0, Math.min(offset, total));
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        private static long parseLong(String raw, long fallback) {
            if (raw == null) {
                return fallback;
            }
            String value = raw.trim();
            if (value.isEmpty()) {
                return fallback;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        private static String emptyToNull(String value) {
            return value == null || value.isEmpty() ? null : value;
        }

        private static List<Entry> safe(List<Entry> entries) {
            return entries == null ? Collections.<Entry>emptyList() : entries;
        }
    }
}
