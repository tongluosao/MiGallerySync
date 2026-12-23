package com.tongluosao.gallerysync.hook;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.GallerySnapshot;
import com.tongluosao.gallerysync.core.Logger;
import com.tongluosao.gallerysync.core.MetaV2;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 模块自驱的"脏行扫描"：不依赖相册自己那轮批量上传事件。
 *
 * <p><b>为什么需要它</b>：OS1/OS3 上模块的上传入口**只有**一个 —— 相册调
 * {@code UpDownloadManager.invokeList} 时被 {@code GalleryHooks} 接住。而相册只在自己那套
 * 排期里枚举脏项（{@code localFlag IN (7,8)}），排期又直接挂在小米云同步上：
 * 用户关掉系统云同步（或从未登录小米账号）之后，{@code invokeList} 再也不会被调到，
 * 于是"系统同步关着，WebDAV 备份就一动不动"。这不是模块的意图，也和 OS4（Dart/Rust Native，
 * 自带队列）完全不一致。
 *
 * <p><b>做法</b>：直接查相册的 {@code cloud} 表，把"还没备份"的行（{@code localFlag IN (7,8)}）
 * 转成 {@link CloudItemReader.Item} 交给 {@link com.tongluosao.gallerysync.core.UploadQueue}。
 * 台账去重由队列负责（done 表按 路径+大小+mtime 记，命中时还会排一次远端确认），所以这里
 * 可以反复扫、不必自己记账 —— 但每轮仍然只取 {@link #MAX_ROWS_PER_SCAN} 行，
 * 免得一次把上万行全转成对象。
 *
 * <p><b>为什么放在相册进程</b>：{@code content://com.miui.gallery.cloud.provider/cloud} 是相册
 * 自己的 provider，注入进来的代码用的是相册 UID，天然有读权限（{@code MetadataRestoreJob}
 * 与 {@code SlimCandidates} 已经在用同一条路径）。模块 App 进程读不到它。
 *
 * <p>这里不做任何"安全判定"：能不能传（体积上限、拒传冷却、注册表保护名单、换账号后的账本）
 * 全在 {@code UploadQueue.enqueue} 里逐项再判一次。本类的判据只有"这行是不是还没备份、路径
 * 是不是本机真实文件"，且是纯函数，JVM 单测直接钉（见 {@code BackupSelfDriveTest}）。
 */
final class BackupSelfDrive {

    /** 与 {@code MetadataRestoreJob} / {@code SlimCandidates} 用的是同一个 provider。 */
    static final String CLOUD_URI = "content://com.miui.gallery.cloud.provider/cloud";

    /** 一轮最多转多少行：队列几秒就能消化这些，扫得再多也只是白占内存。 */
    static final int MAX_ROWS_PER_SCAN = 200;

    /** 相册的"待上传"标记：7=新增待传，8=修改/重试待传（{@code SyncStateInfo} 的脏项也是这两个）。 */
    static final int LOCAL_FLAG_NEW = 7;
    static final int LOCAL_FLAG_RETRY = 8;

    /** 1=图片，2=视频（{@code serverType} 列） */
    static final int SERVER_TYPE_IMAGE = 1;
    static final int SERVER_TYPE_VIDEO = 2;

    private static final String PRIMARY_STORAGE_ROOT = "/storage/emulated/0/";
    private static final String SLIM_DIR = "/.gallerysync-slim/";

    private static final String[] PROJECTION = {
            "_id", "localFile", "size", "serverType", "localFlag", "sha1", "mixedDateTime",
            "serverId", "albumId", "albumName", "description", "isFavorite", "dateTaken",
            "width", "height"
    };

    /**
     * SQL 只做最粗的筛：脏标记、图片/视频、有本地路径、体积与 sha1 像样。
     * 精确判定在 {@link #accepts}（相册 provider 对 SQL 方言的支持并不完全一致，
     * 这条链路宁可在 Java 侧再判一次）。
     */
    private static final String WHERE = "localFlag IN (" + LOCAL_FLAG_NEW + "," + LOCAL_FLAG_RETRY
            + ")"
            + " AND localFile IS NOT NULL"
            + " AND localFile <> ''"
            + " AND serverType IN (" + SERVER_TYPE_IMAGE + "," + SERVER_TYPE_VIDEO + ")"
            + " AND size > 0"
            + " AND sha1 IS NOT NULL"
            + " AND length(sha1) = 40";

    /** 老的先传：用户最想要的是"积压的照片先出去" */
    private static final String SORT_ORDER = "mixedDateTime ASC";

    private BackupSelfDrive() {
    }

    /**
     * 扫一轮。
     *
     * @return 最多 {@link #MAX_ROWS_PER_SCAN} 项；查询失败返回空表（不抛：调用点在相册的
     *         上传队列空闲回调与主线程定时器里，抛出去只会把宿主带下去）
     */
    static List<CloudItemReader.Item> scan(Context context, Config config) {
        if (context == null || config == null || !config.isReady() || !config.isBackupEnabled()) {
            return Collections.emptyList();
        }
        ContentResolver resolver = context.getContentResolver();
        if (resolver == null) {
            Logger.w("event=self_drive_scan_empty reason=no_resolver");
            return Collections.emptyList();
        }
        List<CloudItemReader.Item> items = new ArrayList<>();
        int filtered = 0;
        try (Cursor cursor = resolver.query(Uri.parse(CLOUD_URI), PROJECTION, WHERE, null,
                SORT_ORDER)) {
            if (cursor == null) {
                Logger.w("event=self_drive_scan_empty reason=cursor_null");
                return Collections.emptyList();
            }
            int idIndex = cursor.getColumnIndex("_id");
            int pathIndex = cursor.getColumnIndex("localFile");
            int sizeIndex = cursor.getColumnIndex("size");
            int typeIndex = cursor.getColumnIndex("serverType");
            int flagIndex = cursor.getColumnIndex("localFlag");
            int sha1Index = cursor.getColumnIndex("sha1");
            int dateIndex = cursor.getColumnIndex("mixedDateTime");
            if (idIndex < 0 || pathIndex < 0 || sizeIndex < 0 || typeIndex < 0 || flagIndex < 0) {
                Logger.w("event=self_drive_scan_empty reason=missing_columns");
                return Collections.emptyList();
            }
            while (cursor.moveToNext() && items.size() < MAX_ROWS_PER_SCAN) {
                long id = cursor.getLong(idIndex);
                String raw = cursor.isNull(pathIndex) ? null : cursor.getString(pathIndex);
                String path = normalizePath(raw);
                long size = cursor.getLong(sizeIndex);
                int serverType = cursor.getInt(typeIndex);
                int localFlag = cursor.getInt(flagIndex);
                String sha1 = sha1Index < 0 || cursor.isNull(sha1Index)
                        ? null : cursor.getString(sha1Index);
                if (!accepts(localFlag, serverType, path, size, sha1)) {
                    filtered++;
                    continue;
                }
                boolean video = serverType == SERVER_TYPE_VIDEO;
                long date = dateIndex < 0 || cursor.isNull(dateIndex)
                        ? 0L : cursor.getLong(dateIndex);
                java.util.Map<String, Object> row = new java.util.HashMap<>();
                putColumn(cursor, row, "_id", idIndex);
                putColumn(cursor, row, "localFlag", flagIndex);
                putColumn(cursor, row, "mixedDateTime", dateIndex);
                for (String col : new String[]{"serverId", "albumId", "albumName", "description",
                        "isFavorite", "dateTaken", "width", "height"}) {
                    putColumn(cursor, row, col, cursor.getColumnIndex(col));
                }
                MetaV2.Gallery gallery = GallerySnapshot.fromRow(row, date, Long.toString(id));
                items.add(new CloudItemReader.Item(path, size, priorityFor(serverType), video, date,
                        sha1, Long.toString(id), gallery));
            }
        } catch (Throwable t) {
            Logger.w("event=self_drive_scan_failed detail=" + t, t);
            return Collections.emptyList();
        }
        Logger.i("event=self_drive_scan rows=" + items.size() + " filtered=" + filtered);
        return items;
    }

    /** Copy one cursor column into a row map; absent/null columns are skipped. */
    private static void putColumn(Cursor cursor, java.util.Map<String, Object> row, String name,
            int index) {
        if (index < 0 || cursor.isNull(index)) return;
        int type = cursor.getType(index);
        if (type == Cursor.FIELD_TYPE_INTEGER) {
            row.put(name, cursor.getLong(index));
        } else if (type == Cursor.FIELD_TYPE_FLOAT) {
            row.put(name, cursor.getDouble(index));
        } else {
            row.put(name, cursor.getString(index));
        }
    }

    /**
     * 这一行能不能转成上传项（纯函数）。
     *
     * <p>逐条都对应一个真实的坑：
     * <ul>
     *   <li>{@code localFlag} 不是 7/8 —— 已经备份过、或正在被删除，重复传没有意义；</li>
     *   <li>{@code serverType} 不是图片/视频 —— 相册里还有纯云端的占位行；</li>
     *   <li>路径为空 / 不在主存储上 —— 上传读不到文件（相册自己也传不了）；</li>
     *   <li>落在 {@code .gallerysync-slim} 里 —— 那是模块自己的镜像副本，不是相册原件，
     *       传上去等于把预览当原图；</li>
     *   <li>体积为 0 或没有 40 位 sha1 —— 字节还没落全，传上去只会 0 字节对象。</li>
     * </ul>
     */
    static boolean accepts(int localFlag, int serverType, String path, long size, String sha1) {
        if (localFlag != LOCAL_FLAG_NEW && localFlag != LOCAL_FLAG_RETRY) return false;
        if (serverType != SERVER_TYPE_IMAGE && serverType != SERVER_TYPE_VIDEO) return false;
        if (path == null || path.isEmpty()) return false;
        if (size <= 0L) return false;
        if (!isSafePath(path)) return false;
        if (sha1 == null || sha1.length() != 40) return false;
        return true;
    }

    /** 路径必须落在主存储的相册可见目录里，且不是模块自己的隐藏副本目录。 */
    static boolean isSafePath(String path) {
        if (path == null) return false;
        if (!path.startsWith(PRIMARY_STORAGE_ROOT)) return false;
        if (path.toLowerCase(Locale.US).contains(SLIM_DIR)) return false;
        return !path.endsWith("/");
    }

    /** 上传优先级：2=自动视频 4=自动图片（见 {@link CloudItemReader} 里的同一组常量）。 */
    static int priorityFor(int serverType) {
        return serverType == SERVER_TYPE_VIDEO ? 2 : 4;
    }

    /** 相对路径补主存储前缀，空串按 null 处理（与 {@code CloudItemReader} 同一套兜底）。 */
    static String normalizePath(String raw) {
        if (raw == null) return null;
        String path = raw.trim();
        if (path.isEmpty()) return null;
        if (path.startsWith("/")) return path;
        return PRIMARY_STORAGE_ROOT + path;
    }
}
