package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 镜像落点入库闸门：album 布局下的镜像只是保底副本，<b>不许</b>交给宿主扫描器。
 *
 * <p>真机审计：2872 个镜像文件在 cloud 表里全都有第二行，日期还是下载时刻 —— 因为历史实现
 * 把 {@code DCIM/MiGallerySync} 当普通目录，扫描器每次都把它当相册扫一遍。落点改点目录之后，
 * 这道闸门是第二层保险；而 date/flat 布局里镜像就是正式落点，必须入库，否则用户看不到照片。
 */
public class MirrorIngestGateTest {

    @Test public void albumLayoutMirrorIsHeld() {
        assertTrue(DownloadQueue.mirrorRowSuppressed(Config.LAYOUT_ALBUM,
                DownloadDestinationPolicy.Kind.MIRROR));
    }

    @Test public void albumLayoutAlbumDestinationIsStillIngested() {
        assertFalse(DownloadQueue.mirrorRowSuppressed(Config.LAYOUT_ALBUM,
                DownloadDestinationPolicy.Kind.ALBUM));
    }

    @Test public void dateAndFlatLayoutsKeepIngestingTheirMirror() {
        assertFalse(DownloadQueue.mirrorRowSuppressed(Config.LAYOUT_DATE,
                DownloadDestinationPolicy.Kind.MIRROR));
        assertFalse(DownloadQueue.mirrorRowSuppressed(Config.LAYOUT_FLAT,
                DownloadDestinationPolicy.Kind.MIRROR));
    }

    @Test public void mirrorRootIsAHiddenDirectory() {
        // 点目录是关键：普通可见目录会被 MediaProvider 递归扫成相册第二行
        assertTrue(DownloadQueue.MIRROR_ROOT.startsWith("/storage/emulated/0/DCIM/."));
        assertFalse(DownloadQueue.MIRROR_ROOT.equals(DownloadQueue.LEGACY_MIRROR_ROOT));
        assertTrue(DownloadQueue.hostScanAllowed(DownloadQueue.MIRROR_ROOT + "/a/b.jpg"));
    }
}
