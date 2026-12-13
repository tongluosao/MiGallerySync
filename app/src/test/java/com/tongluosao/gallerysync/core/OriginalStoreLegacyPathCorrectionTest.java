package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 注册表侧回灌根因（R2）：旧记录把 {@code original} 记在 {@code DCIM/MiGallerySync} 下，
 * 清理之后那些文件全不存在，但账本仍认这些路径 —— 下载会按"已登记路径优先"写回旧根。
 * {@link OriginalStore#correctLegacyMirrorRecord} 必须在加载时纠偏/清理它们。
 */
public class OriginalStoreLegacyPathCorrectionTest {

    private File root;
    private String legacyRoot;
    private String mirrorRoot;

    @Before public void setUp() throws Exception {
        root = Files.createTempDirectory("mgs-legacy").toFile();
        legacyRoot = new File(root, "DCIM/MiGallerySync").getAbsolutePath();
        mirrorRoot = new File(root, "DCIM/.mgs-mirror").getAbsolutePath();
    }

    @After public void tearDown() {
        delete(root);
    }

    private static void delete(File file) {
        if (file == null) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) delete(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private OriginalStore.Record record(String original, Set<String> derived) {
        return new OriginalStore.Record("target-key", "/dav/root/DCIM/Camera/IMG_1.jpg", 123456L,
                "a".repeat(64), original, null, "42", "b".repeat(40), 1700000000000L, derived);
    }

    @Test public void missingLegacyOriginalIsDroppedAndRecordBecomesRemoteOnly() {
        Set<String> derived = new LinkedHashSet<>();
        derived.add(legacyRoot + "/DCIM/Camera/slim.jpg");
        OriginalStore.Record corrected = OriginalStore.correctLegacyMirrorRecord(
                record(legacyRoot + "/DCIM/Camera/IMG_1.jpg", derived), legacyRoot, mirrorRoot);

        assertNull(corrected.originalLocalPath);
        assertEquals(OriginalStore.LocalState.REMOTE_ONLY, corrected.localState);
        assertTrue(corrected.derivedPaths.isEmpty());
        // 云端身份必须保留：长度/摘要/原始 mtime 是以后重新校验、恢复时间的唯一依据
        assertEquals(123456L, corrected.originalLength);
        assertEquals("a".repeat(64), corrected.sha256);
        assertEquals(1700000000000L, corrected.originalLocalMtime);
        assertEquals("/dav/root/DCIM/Camera/IMG_1.jpg", corrected.remotePath);
    }

    @Test public void existingOriginalUnderTheNewMirrorIsRewrittenAndStaysOriginal() throws Exception {
        File moved = new File(mirrorRoot, "DCIM/Camera/IMG_1.jpg");
        assertTrue(moved.getParentFile().mkdirs());
        Files.write(moved.toPath(), "bytes".getBytes(StandardCharsets.UTF_8));

        OriginalStore.Record corrected = OriginalStore.correctLegacyMirrorRecord(
                record(legacyRoot + "/DCIM/Camera/IMG_1.jpg", Collections.emptySet()),
                legacyRoot, mirrorRoot);

        assertEquals(moved.getAbsolutePath(), corrected.originalLocalPath);
        assertEquals(OriginalStore.LocalState.ORIGINAL, corrected.localState);
    }

    @Test public void legacyDerivedPathsAreKeptOnlyWhenTheyStillExist() throws Exception {
        File original = new File(mirrorRoot, "DCIM/Camera/IMG_1.jpg");
        File kept = new File(mirrorRoot, "DCIM/Camera/slim.jpg");
        assertTrue(original.getParentFile().mkdirs());
        Files.write(original.toPath(), "orig".getBytes(StandardCharsets.UTF_8));
        Files.write(kept.toPath(), "slim".getBytes(StandardCharsets.UTF_8));

        Set<String> derived = new LinkedHashSet<>();
        derived.add(legacyRoot + "/DCIM/Camera/slim.jpg");
        derived.add(legacyRoot + "/DCIM/Camera/gone.jpg");
        OriginalStore.Record corrected = OriginalStore.correctLegacyMirrorRecord(
                record(legacyRoot + "/DCIM/Camera/IMG_1.jpg", derived), legacyRoot, mirrorRoot);

        assertEquals(Collections.singleton(kept.getAbsolutePath()), corrected.derivedPaths);
    }

    @Test public void recordsOutsideTheLegacyRootAreUntouched() {
        OriginalStore.Record album = record("/storage/emulated/0/DCIM/Camera/IMG_1.jpg",
                Collections.emptySet());
        assertSame(album, OriginalStore.correctLegacyMirrorRecord(album, legacyRoot, mirrorRoot));
    }

    @Test public void legacyNamePrefixWithoutPathBoundaryIsNotTreatedAsTheLegacyRoot() {
        OriginalStore.Record sibling = record(legacyRoot + "X/DCIM/Camera/IMG_1.jpg",
                Collections.emptySet());
        assertSame(sibling, OriginalStore.correctLegacyMirrorRecord(sibling, legacyRoot, mirrorRoot));
        assertNull(OriginalStore.legacyMirrorTail(legacyRoot + "X/a.jpg", legacyRoot));
        assertEquals("/a.jpg", OriginalStore.legacyMirrorTail(legacyRoot + "/a.jpg", legacyRoot));
    }
}
