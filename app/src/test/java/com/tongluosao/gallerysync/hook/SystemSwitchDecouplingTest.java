package com.tongluosao.gallerysync.hook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.TrashQueue;
import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Test;

/**
 * OS1/OS3 "系统相册开关 → 模块行为"这条耦合的解绑结果。
 *
 * <p>三类判据都是纯函数，这里逐条钉死：
 * <ul>
 *   <li>{@link NativeDownloadHook#policyAllows} —— 原来的实现要读宿主的
 *       {@code GalleryPreferences$Sync.isAutoDownload()}、{@code DownloadType}、
 *       {@code BatchDownloadManager.checkCondition()}；现在只看模块自己的开关，
 *       加上"前台或充电"这条省电启发式。</li>
 *   <li>{@link TrashQueue#allowsSync} —— 相册的"仅删本地"（{@code deleteOptions==1}）
 *       不再能一票否决模块回收站。</li>
 *   <li>{@link BackupSelfDrive} —— 系统同步关掉之后，"哪些行该传"改由模块自己判。</li>
 * </ul>
 */
public class SystemSwitchDecouplingTest {

    private static Config config(boolean backup, boolean autoDownload) {
        return Config.from(new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("backup_enabled", backup)
                .put("auto_download_remote_only", autoDownload));
    }

    // ------------------------------------------------------------------
    // 下载：只看模块开关
    // ------------------------------------------------------------------

    @Test public void downloadGateIgnoresHostFlagsAndUsesModuleSwitches() {
        Config on = config(true, true);
        assertTrue(NativeDownloadHook.policyAllows(on, true, false));
        assertTrue(NativeDownloadHook.policyAllows(on, false, true));
        assertFalse("既不在前台也没充电：省电启发式仍要拦住",
                NativeDownloadHook.policyAllows(on, false, false));
    }

    @Test public void downloadGateStopsWhenModuleSwitchesAreOff() {
        assertFalse(NativeDownloadHook.policyAllows(config(true, false), true, true));
        assertFalse(NativeDownloadHook.policyAllows(config(false, true), true, true));
        assertFalse(NativeDownloadHook.policyAllows(null, true, true));
    }

    @Test public void downloadGateIsOffWhenBackendIsNotConfigured() {
        Config notReady = Config.from(new FakeSharedPreferences());
        assertFalse(NativeDownloadHook.policyAllows(notReady, true, true));
    }

    // ------------------------------------------------------------------
    // 删除：模块回收站开关优先于相册的"仅删本地"
    // ------------------------------------------------------------------

    @Test public void backupAloneCannotAuthorizeRemoteTrash() {
        assertFalse(TrashQueue.allowsSync(null));
        assertFalse(TrashQueue.allowsSync(Config.from(new FakeSharedPreferences()
                .put("base_url", "https://dav.example").put("replace_mode", "replace")
                .put("trash_sync_enabled", false))));
    }

    @Test public void remoteTrashRequiresEnabledBackupAndConfiguredReplaceMode() {
        FakeSharedPreferences prefs = new FakeSharedPreferences().put("trash_sync_enabled", true)
                .put("replace_mode", "replace").put("backup_enabled", true);
        assertFalse(TrashQueue.allowsSync(Config.from(prefs)));
        prefs.put("base_url", "https://dav.example");
        assertTrue(TrashQueue.allowsSync(Config.from(prefs)));
        assertFalse(TrashQueue.allowsSync(Config.from(prefs.put("backup_enabled", false))));
        prefs.put("backup_enabled", true).put("replace_mode", "mirror");
        assertFalse(TrashQueue.allowsSync(Config.from(prefs)));
        assertFalse(TrashQueue.allowsSync(Config.from(prefs.put("replace_mode", "off"))));
    }

    // ------------------------------------------------------------------
    // 上传：模块自驱扫描的行筛选
    // ------------------------------------------------------------------

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";
    private static final String PATH = "/storage/emulated/0/DCIM/Camera/IMG_0001.jpg";

    @Test public void dirtyRowsAreAccepted() {
        assertTrue(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 1024L, SHA1));
        assertTrue(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_RETRY,
                BackupSelfDrive.SERVER_TYPE_VIDEO, PATH, 1024L, SHA1));
    }

    @Test public void cleanRowsAreRejected() {
        // 0=已同步，1=仅本地…… 只有 7/8 才是"还没备份"
        assertFalse(BackupSelfDrive.accepts(0, BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 1024L, SHA1));
        assertFalse(BackupSelfDrive.accepts(3, BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 1024L, SHA1));
        assertFalse(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW, 3, PATH, 1024L, SHA1));
    }

    @Test public void incompleteRowsAreRejected() {
        assertFalse(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, null, 1024L, SHA1));
        assertFalse(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, "", 1024L, SHA1));
        assertFalse("0 字节：字节还没落全", BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 0L, SHA1));
        assertFalse(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 1024L, null));
        assertFalse("sha1 不是 40 位", BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, PATH, 1024L, "abc"));
    }

    @Test public void moduleSlimCopiesAreNeverUploadedAsOriginals() {
        String slim = "/storage/emulated/0/DCIM/Camera/.gallerysync-slim/IMG_0001.jpg";
        assertFalse(BackupSelfDrive.accepts(BackupSelfDrive.LOCAL_FLAG_NEW,
                BackupSelfDrive.SERVER_TYPE_IMAGE, slim, 1024L, SHA1));
        // 大小写混写也一样：相册返回的路径不保证大小写
        assertFalse(BackupSelfDrive.isSafePath(
                "/storage/emulated/0/DCIM/Camera/.GallerySync-Slim/IMG_0001.jpg"));
    }

    @Test public void pathsOutsidePrimaryStorageAreRejected() {
        assertFalse(BackupSelfDrive.isSafePath("/data/local/tmp/a.jpg"));
        assertFalse(BackupSelfDrive.isSafePath("DCIM/Camera/a.jpg"));
        assertFalse(BackupSelfDrive.isSafePath("/storage/emulated/0/DCIM/Camera/"));
        assertFalse(BackupSelfDrive.isSafePath(null));
        assertTrue(BackupSelfDrive.isSafePath(PATH));
    }

    @Test public void relativePathsAreNormalizedAgainstPrimaryStorage() {
        assertEquals(PATH, BackupSelfDrive.normalizePath("DCIM/Camera/IMG_0001.jpg"));
        assertEquals(PATH, BackupSelfDrive.normalizePath("  DCIM/Camera/IMG_0001.jpg  "));
        assertEquals(PATH, BackupSelfDrive.normalizePath(PATH));
        assertNull(BackupSelfDrive.normalizePath(null));
        assertNull(BackupSelfDrive.normalizePath("   "));
    }

    @Test public void priorityMatchesCloudItemReader() {
        assertEquals(2, BackupSelfDrive.priorityFor(BackupSelfDrive.SERVER_TYPE_VIDEO));
        assertEquals(4, BackupSelfDrive.priorityFor(BackupSelfDrive.SERVER_TYPE_IMAGE));
    }
}
