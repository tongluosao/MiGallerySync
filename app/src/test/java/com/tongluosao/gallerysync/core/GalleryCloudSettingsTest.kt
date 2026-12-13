package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1d 深链的"顺序"与"常量"：真机实测结论（t2 / S6）落在代码里，
 * 以后有人调换顺序会被这条用例挡住。
 */
class GalleryCloudSettingsTest {

    @Test
    fun triesImplicitSyncSettingsActionFirst() {
        assertEquals(
            GalleryCloudSettings.Target.IMPLICIT_SYNC_SETTINGS,
            GalleryCloudSettings.candidates().first()
        )
        assertEquals(
            "com.miui.gallery.cloud.provider.SYNC_SETTINGS",
            GalleryCloudSettings.ACTION_SYNC_SETTINGS
        )
    }

    @Test
    fun explicitCloudSettingsComesBeforeSettingsHome() {
        val candidates = GalleryCloudSettings.candidates()
        assertEquals(
            listOf(
                GalleryCloudSettings.Target.IMPLICIT_SYNC_SETTINGS,
                GalleryCloudSettings.Target.CLOUD_SETTINGS,
                GalleryCloudSettings.Target.LEGACY_CLOUD_SETTINGS,
                GalleryCloudSettings.Target.GALLERY_SETTINGS
            ),
            candidates
        )
        // 前三个都算"直达云同步设置"，只有最后一个是设置首页
        assertEquals(3, candidates.count { it.cloudSettings })
        assertEquals(GalleryCloudSettings.Target.GALLERY_SETTINGS, candidates.last())
    }

    @Test
    fun componentNamesMatchDeviceVerifiedClasses() {
        assertEquals("com.miui.gallery", GalleryCloudSettings.GALLERY_PACKAGE)
        // H4 实测可拉起的是 .activity.CloudSettingsActivity，少了这一段就是另一个类
        assertEquals("com.miui.gallery.activity.CloudSettingsActivity", GalleryCloudSettings.CLOUD_SETTINGS_ACTIVITY)
        assertEquals("com.miui.gallery.CloudSettingsActivity", GalleryCloudSettings.LEGACY_CLOUD_SETTINGS_ACTIVITY)
        assertEquals("com.miui.gallery.GallerySettingsActivity", GalleryCloudSettings.GALLERY_SETTINGS_ACTIVITY)
    }

    @Test
    fun outcomeReachabilityFollowsWhatWasOpened() {
        assertTrue(GalleryCloudSettings.Outcome.OPENED_CLOUD.reachedGallery)
        assertTrue(GalleryCloudSettings.Outcome.OPENED_GALLERY_SETTINGS.reachedGallery)
        assertFalse(GalleryCloudSettings.Outcome.NOT_INSTALLED.reachedGallery)
        assertFalse(GalleryCloudSettings.Outcome.FAILED.reachedGallery)
    }
}
