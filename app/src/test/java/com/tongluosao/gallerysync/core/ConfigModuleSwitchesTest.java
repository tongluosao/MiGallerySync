package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Test;

/** 首次安装、旧版显式偏好和上传下载开关的组合。 */
public class ConfigModuleSwitchesTest {

    private static FakeSharedPreferences ready() {
        return new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u");
    }

    private static void assertUnconfigured(Config config) {
        assertTrue(config.isOff());
        assertFalse(config.isReplace());
        assertFalse(config.isBackupEnabled());
        assertFalse(config.isAutoDownload());
        assertFalse(config.isSlimEnabled());
        assertFalse(config.isTrashSyncEnabled());
        assertFalse(config.isSlimUploadPreview());
        assertFalse(config.isRestorePreviewOnly());
        assertFalse(config.isVerboseLog());
        assertFalse(config.isReady());
        assertFalse(AutoDownloadPolicy.moduleAllowsUpload(config));
        assertFalse(AutoDownloadPolicy.moduleAllowsAutoDownload(config));
    }

    @Test public void verboseLoggingExpiresEvenWithoutAnOpenSettingsScreen() {
        long start = 1800000000000L;
        long end = start + Config.VERBOSE_WINDOW_MS;
        assertTrue(Config.VERBOSE_WINDOW_MS == 1800000L);
        assertFalse(Config.verboseActive(0L, start));
        assertFalse(Config.verboseActive(end, start - 1L));
        assertTrue(Config.verboseActive(end, start));
        assertTrue(Config.verboseActive(end, end - 1L));
        assertFalse(Config.verboseActive(end, end));
        assertFalse(Config.verboseActive(end, end + 1L));
        assertFalse(Config.verboseActive(Long.MAX_VALUE, start));
        assertFalse(Config.from(ready().put("verbose_log", true)).isVerboseLog());
        long until = System.currentTimeMillis() + Config.VERBOSE_WINDOW_MS;
        Config loaded = Config.from(ready().put(Config.KEY_VERBOSE_LOG, until));
        assertTrue(loaded.isVerboseLog());
        assertTrue(loaded.getVerboseUntil() == until);
        try {
            Logger.setVerboseUntil(until);
            assertTrue(Logger.isVerbose());
            Logger.setVerboseUntil(System.currentTimeMillis() - 1L);
            assertFalse(Logger.isVerbose());
        } finally {
            Logger.setVerboseUntil(0L);
        }
    }

    @Test public void freshInstallAndMissingFrameworkDoNotTakeOverGallery() {
        assertUnconfigured(Config.from(null));
        assertUnconfigured(Config.from(new FakeSharedPreferences()));
    }

    @Test public void credentialsAloneNeverOptIn() {
        assertUnconfigured(Config.from(new FakeSharedPreferences()
                .put("base_url", "https://dav.example").put("username", "user").put("password", "pw")));
        assertFalse(TrashQueue.allowsSync(Config.from(ready())));
    }

    @Test public void legacyExplicitChoicesSurviveButUnknownModesStayOff() {
        Config oldMirror = Config.from(ready().put("replace_mode", "mirror"));
        assertFalse(oldMirror.isReplace());
        assertTrue(AutoDownloadPolicy.moduleAllowsUpload(oldMirror));
        FakeSharedPreferences prefs = new FakeSharedPreferences().put("base_url", "https://dav.example")
                .put("backup_enabled", true);
        assertTrue(Config.from(prefs).isReplace());
        assertTrue(AutoDownloadPolicy.moduleAllowsUpload(Config.from(prefs)));
        assertUnconfigured(Config.from(prefs.put("replace_mode", "off")));
        assertUnconfigured(Config.from(prefs.put("replace_mode", "unknown")));
    }

    @Test public void explicitOffIsHonoured() {
        Config config = Config.from(ready()
                .put("backup_enabled", false)
                .put("slim_enabled", false)
                .put("trash_sync_enabled", false));
        assertFalse(config.isBackupEnabled());
        assertFalse(config.isSlimEnabled());
        assertFalse(config.isTrashSyncEnabled());
    }

    @Test public void explicitOnIsHonouredEvenWhenTheHostWouldSayOff() {
        // 这三个键与宿主的任何状态都无关：即便设备上小米云同步是关的，读到的仍是模块自己的值
        Config config = Config.from(ready()
                .put("backup_enabled", true)
                .put("slim_enabled", true)
                .put("trash_sync_enabled", true));
        assertTrue(config.isBackupEnabled());
        assertTrue(config.isSlimEnabled());
        assertTrue(config.isTrashSyncEnabled());
    }

    @Test public void uploadGateNeedsConfiguredBackendAndBackupSwitch() {
        assertFalse(AutoDownloadPolicy.moduleAllowsUpload(null));

        Config notReady = Config.from(new FakeSharedPreferences());
        assertFalse("没配 WebDAV 地址时不该上传", AutoDownloadPolicy.moduleAllowsUpload(notReady));

        Config readyButOff = Config.from(ready().put("backup_enabled", false));
        assertFalse(AutoDownloadPolicy.moduleAllowsUpload(readyButOff));

        Config readyAndOn = Config.from(ready());
        assertTrue(AutoDownloadPolicy.moduleAllowsUpload(readyAndOn));
    }

    @Test public void autoDownloadGateAlsoNeedsTheModuleAutoDownloadSwitch() {
        Config on = Config.from(ready().put("auto_download_remote_only", true));
        assertTrue(on.isAutoDownload());
        assertTrue(AutoDownloadPolicy.moduleAllowsAutoDownload(on));

        Config off = Config.from(ready().put("auto_download_remote_only", false));
        assertFalse(off.isAutoDownload());
        assertFalse("关掉原图回填后连判据都不该通过", AutoDownloadPolicy.moduleAllowsAutoDownload(off));

        Config backupOff = Config.from(ready().put("backup_enabled", false)
                .put("auto_download_remote_only", true));
        assertFalse("备份总开关优先", AutoDownloadPolicy.moduleAllowsAutoDownload(backupOff));
    }

    @Test public void offModeStillFailsTheUploadGate() {
        Config off = Config.from(ready().put("replace_mode", "off"));
        assertFalse(off.isReady());
        assertFalse(AutoDownloadPolicy.moduleAllowsUpload(off));
    }
}
