package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Test;

/**
 * 模块三个独立主开关（备份 / 空间优化 / 回收站）的默认值与读取路径。
 *
 * <p>为什么默认<b>必须</b>是开：{@code backup_enabled} 这类键是这一轮新加的，老用户的
 * SharedPreferences 里根本没有；如果默认成关，升级后所有人的 WebDAV 备份会静默停止 ——
 * 那是最难排查的一类回归。所以这里既钉默认值，也钉"显式关掉时确实关掉"。
 *
 * <p>另一个重点是 {@link AutoDownloadPolicy#moduleAllowsUpload(Config)} 与
 * {@link AutoDownloadPolicy#moduleAllowsAutoDownload(Config)}：OS1/OS3 解绑之后，上传与
 * 原图回填的唯一判据就是这两条纯函数（不再看宿主的 isAutoDownload / DownloadType）。
 */
public class ConfigModuleSwitchesTest {

    private static FakeSharedPreferences ready() {
        return new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u");
    }

    @Test public void switchesDefaultToOnForFreshInstallAndForUpgrade() {
        Config config = Config.from(new FakeSharedPreferences());
        assertTrue(config.isBackupEnabled());
        assertTrue(config.isSlimEnabled());
        assertTrue(config.isTrashSyncEnabled());
    }

    @Test public void nullPreferencesFallBackToTheSameDefaults() {
        Config config = Config.from(null);
        assertTrue(config.isBackupEnabled());
        assertTrue(config.isSlimEnabled());
        assertTrue(config.isTrashSyncEnabled());
        // 关掉系统云同步不该顺手关掉模块：默认值必须是"模块自己说了算"
        assertFalse(config.isReady());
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
        Config on = Config.from(ready());
        assertTrue(on.isAutoDownload());
        assertTrue(AutoDownloadPolicy.moduleAllowsAutoDownload(on));

        Config off = Config.from(ready().put("auto_download_remote_only", false));
        assertFalse(off.isAutoDownload());
        assertFalse("关掉原图回填后连判据都不该通过", AutoDownloadPolicy.moduleAllowsAutoDownload(off));

        Config backupOff = Config.from(ready().put("backup_enabled", false));
        assertFalse("备份总开关优先", AutoDownloadPolicy.moduleAllowsAutoDownload(backupOff));
    }

    @Test public void offModeStillFailsTheUploadGate() {
        Config off = Config.from(ready().put("replace_mode", "off"));
        assertFalse(off.isReady());
        assertFalse(AutoDownloadPolicy.moduleAllowsUpload(off));
    }
}
