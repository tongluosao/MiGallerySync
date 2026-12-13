package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * 旧镜像根（{@code DCIM/MiGallerySync}）的护栏：清理之后任何落点都不许再回去，也不许再触发宿主扫描。
 *
 * <p>真机事故链：{@code download_preview_inplace_skipped reason=row_unbound} →
 * {@code download_preview_inplace_fallback local=.../DCIM/MiGallerySync/...} →
 * {@code download_ok dest_kind=mirror} → {@code scan_alias_registered}：模块把用户刚清掉的
 * 镜像自己写了回去，并让相册立刻按新路径建了一行。护栏必须同时挡住"写回去"和"扫回来"。
 */
public class LegacyMirrorGuardTest {

    @Test public void legacyMirrorPathsAreNeverHandedToTheHostScanner() {
        assertFalse(DownloadQueue.hostScanAllowed(
                DownloadQueue.LEGACY_MIRROR_ROOT + "/DCIM/Camera/IMG_20261019_120142.HEIC"));
        assertFalse(DownloadQueue.hostScanAllowed(DownloadQueue.LEGACY_MIRROR_ROOT));
        assertFalse(DownloadQueue.hostScanAllowed(DownloadQueue.LEGACY_MIRROR_ROOT + "/"));
        // 反斜杠写法（拼路径的历史数据）同样挡住
        assertFalse(DownloadQueue.hostScanAllowed(
                DownloadQueue.LEGACY_MIRROR_ROOT.replace('/', '\\') + "\\a.jpg"));
    }

    @Test public void newHiddenMirrorRootMayStillBeScanned() {
        // 新根是点目录（DCIM/.mgs-mirror），相册不会把它当照片目录，扫描它是无害的
        assertTrue(DownloadQueue.hostScanAllowed(
                DownloadQueue.MIRROR_ROOT + "/DCIM/Camera/IMG_20261019_120142.HEIC"));
        assertTrue(DownloadQueue.hostScanAllowed(DownloadQueue.MIRROR_ROOT));
    }

    @Test public void albumPathsStillPassTheGate() {
        assertTrue(DownloadQueue.hostScanAllowed(
                "/storage/emulated/0/DCIM/Camera/IMG_20261019_120142.HEIC"));
        assertTrue(DownloadQueue.hostScanAllowed("/storage/emulated/0/DCIM/Screenshots/Screenshot_20261019_120142.png"));
    }

    @Test public void legacyDestinationIsRetargetedToTheHiddenMirror() {
        File legacy = new File(DownloadQueue.LEGACY_MIRROR_ROOT, "DCIM/Camera/IMG_20261019_120142.HEIC");
        File fixed = DownloadQueue.normalizeDestination(legacy);
        assertEquals(new File(DownloadQueue.MIRROR_ROOT, "DCIM/Camera/IMG_20261019_120142.HEIC"), fixed);
        assertEquals(new File(DownloadQueue.MIRROR_ROOT), DownloadQueue.normalizeDestination(
                new File(DownloadQueue.LEGACY_MIRROR_ROOT)));
    }

    @Test public void albumDestinationsAreLeftAlone() {
        File album = new File("/storage/emulated/0/DCIM/Camera/IMG_20261019_120142.HEIC");
        assertEquals(album, DownloadQueue.normalizeDestination(album));
        assertNull(DownloadQueue.retargetLegacyMirrorPath(album));
    }

    @Test public void pathsThatMerelyStartWithTheLegacyNameAreNotRetargeted() {
        // 分段边界：MiGallerySyncX 不是旧镜像根
        assertNull(DownloadQueue.retargetLegacyMirrorPath(
                new File(DownloadQueue.LEGACY_MIRROR_ROOT + "X/a.jpg")));
        assertNull(DownloadQueue.retargetLegacyMirrorPath(null));
    }
}
