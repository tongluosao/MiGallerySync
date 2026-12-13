package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Test;

/**
 * 云端预览两个新键的默认值与读取路径（第 5 波）。
 *
 * <p>默认值必须“偏保守”：
 * <ul>
 *   <li>{@code slim_upload_preview} 默认开 —— 只多传一张已生成的小图，省流量是净收益；</li>
 *   <li>{@code restore_preview_only} 默认关 —— 这是新键，老用户升级后补齐下载必须仍然下原图，
 *       绝不能因为“键不存在”就把一次补齐悄悄降级成预览。</li>
 * </ul>
 */
public class ConfigPreviewCloudTest {

    private static FakeSharedPreferences ready() {
        return new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u");
    }

    @Test public void previewMirrorDefaultsOnSoUpgradesKeepTheBenefit() {
        Config config = Config.from(new FakeSharedPreferences());
        assertTrue(config.isSlimUploadPreview());
        // 换机仅下预览图默认关：升级后的一次补齐仍是原图（画质不降级）
        assertFalse(config.isRestorePreviewOnly());
    }

    @Test public void nullPreferencesFallBackToTheSameDefaults() {
        Config config = Config.from(null);
        assertTrue(config.isSlimUploadPreview());
        assertFalse(config.isRestorePreviewOnly());
    }

    @Test public void explicitValuesAreHonoured() {
        Config off = Config.from(ready().put("slim_upload_preview", false));
        assertFalse(off.isSlimUploadPreview());

        Config on = Config.from(ready()
                .put("slim_upload_preview", true)
                .put("restore_preview_only", true));
        assertTrue(on.isSlimUploadPreview());
        assertTrue(on.isRestorePreviewOnly());
    }

    @Test public void theFlagsAreIndependentOfTheSlimMasterSwitch() {
        // 关掉空间优化不等于关掉预览镜像开关本身：两个键各管一段，判定由调用点组合
        Config slimOff = Config.from(ready()
                .put("slim_enabled", false)
                .put("restore_preview_only", true));
        assertFalse(slimOff.isSlimEnabled());
        assertTrue(slimOff.isRestorePreviewOnly());
        assertTrue(slimOff.isSlimUploadPreview());
    }

    @Test public void configToStringMentionsBothPreviewFlags() {
        // 排查线上问题时，日志里必须能一眼看出这两项是开还是关
        String text = Config.from(ready()
                .put("slim_upload_preview", true)
                .put("restore_preview_only", false)).toString();
        assertTrue(text.contains("uploadPreview=true"));
        assertTrue(text.contains("previewOnly=false"));
    }
}
