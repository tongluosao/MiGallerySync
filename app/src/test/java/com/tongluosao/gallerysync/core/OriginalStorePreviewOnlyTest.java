package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

/**
 * 「换机仅下预览图」把云端 {@code .mgs-previews} 预览落到原路径之后，注册表必须写成的形状。
 *
 * <p>重点不是“记录里有没有字段”，而是**上传侧的结论**：{@link PreviewStateRules#blocksUpload}
 * 必须把这份文件判成“不是原图”。否则下一次上传会用这张预览反向覆盖云端原图 —— 那是最严重的
 * 一类数据丢失，且用户当场看不出来（云端体积突然变小、画质永久下降）。
 *
 * <p>这里只测纯函数 {@link OriginalStore#previewOnlyRecord}：真正的
 * {@code registerPreviewOnlyRestore} 要落盘（org.json 在 JVM 单测里是桩），
 * 由它内部调用的就是这条构造规则，所以这里钉住字段即可覆盖状态语义。
 */
public class OriginalStorePreviewOnlyTest {

    private static final String URL = "MiGallerySync/DCIM/Camera/IMG_1.jpg";
    private static final String DEST = "/storage/emulated/0/DCIM/Camera/IMG_1.jpg";
    private static final String PREVIEW_SHA =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    @Test public void aFreshPreviewOnlyRestoreIsBlockedFromUpload() {
        OriginalStore.Record record = OriginalStore.previewOnlyRecord(null, "target-key", URL,
                8192L, DEST, 2048L, PREVIEW_SHA, "jpg");

        assertEquals(OriginalStore.LocalState.INPLACE_PREVIEW, record.getLocalState());
        assertEquals("target-key", record.target);
        assertEquals(URL, record.remotePath);
        assertEquals(8192L, record.originalLength);
        assertEquals(DEST, record.originalLocalPath);
        // 预览写在归属路径上（与原地瘦身一致），没有独立侧车路径
        assertNull(record.previewLocalPath);
        // 主机不知道原图的 SHA-256：宁可留空，也不能编一个
        assertNull(record.sha256);
        assertEquals(2048L, record.getPreviewLength());
        assertEquals(PREVIEW_SHA, record.getPreviewSha256());
        assertEquals("jpg", record.getPreviewFormat());

        // 派生指纹：路径 + 摘要→长度（判“本地已有预览”与上传闸门都靠这两项）
        assertTrue(record.derivedPaths.contains(DEST));
        assertEquals(Long.valueOf(2048L), record.derivedHashes.get(PREVIEW_SHA));

        // 关键结论：上传侧必须拦下这份文件
        assertTrue(PreviewStateRules.blocksUpload(record.getLocalState(), 2048L,
                record.originalLength));
        assertTrue(PreviewStateRules.skipSlimCandidate(record.getLocalState()));
    }

    @Test public void anExistingRecordKeepsItsIdentityAndKnownOriginalDigest() {
        String originalSha = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100";
        OriginalStore.Record existing = new OriginalStore.Record("target-key", URL, 8192L,
                originalSha, DEST, null, "row-42", "sha1-0001", 1_700_000_000_000L,
                Collections.emptySet());

        OriginalStore.Record record = OriginalStore.previewOnlyRecord(existing, "target-key", URL,
                8192L, DEST, 2048L, PREVIEW_SHA, "jpg");

        // 身份与已知的原图摘要原样保留：恢复菜单、上传闸门还要用它们找行
        assertEquals("row-42", record.rowId);
        assertEquals("sha1-0001", record.sha1);
        assertEquals(originalSha, record.sha256);
        assertEquals(1_700_000_000_000L, record.originalLocalMtime);
        assertEquals(OriginalStore.LocalState.INPLACE_PREVIEW, record.getLocalState());
        assertEquals(DEST, record.originalLocalPath);
        // derivedPaths / derivedHashes 是并集，旧条目不能被新登记洗掉
        assertTrue(record.derivedPaths.contains(DEST));
        assertTrue(record.derivedHashes.containsKey(PREVIEW_SHA));
        assertTrue(PreviewStateRules.blocksUpload(record.getLocalState(), 2048L,
                record.originalLength));
    }

    @Test public void anEmptyDigestCannotProduceAUsablePreviewState() {
        OriginalStore.Record record = OriginalStore.previewOnlyRecord(null, "target-key", URL,
                8192L, DEST, 0L, null, null);
        // 没有摘要、没有长度：不能凭空证明“原路径上是预览”，派生指纹保持为空
        assertFalse(record.derivedHashes.containsKey(""));
        assertEquals(0L, record.getPreviewLength());
        assertNull(record.getPreviewSha256());
        // 但状态仍然保守地是 INPLACE_PREVIEW：调用方不会在拿不到摘要时登记（见 registerPreviewOnlyRestore）
        assertEquals(OriginalStore.LocalState.INPLACE_PREVIEW, record.getLocalState());
    }

    @Test public void theRegistrationCanBeUndoneOnlyWhileItIsStillOurs() {
        OriginalStore.Record registered = OriginalStore.previewOnlyRecord(null, "target-key", URL,
                8192L, DEST, 2048L, PREVIEW_SHA, "jpg");
        // 注册表里还是这次登记（长度 + 摘要都一样）：发布失败后可以撤销，否则上传会被永久拦住
        assertTrue(OriginalStore.isSamePreviewOnlyRegistration(registered,
                registered.withLocalState(OriginalStore.LocalState.INPLACE_PREVIEW)));
        // 长度变了（别人换过这份字节）：不撤销，宁可保守拦住上传
        assertFalse(OriginalStore.isSamePreviewOnlyRegistration(registered,
                registered.withPreview(4096L, PREVIEW_SHA, "jpg")));
        // 摘要变了：不是我们记下的那张预览
        assertFalse(OriginalStore.isSamePreviewOnlyRegistration(registered,
                registered.withPreview(2048L, "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                        "jpg")));
        // 空摘要/空记录永远不构成"可以撤销"的证据
        assertFalse(OriginalStore.isSamePreviewOnlyRegistration(
                OriginalStore.previewOnlyRecord(null, "target-key", URL, 8192L, DEST, 0L, null, null),
                registered));
        assertFalse(OriginalStore.isSamePreviewOnlyRegistration(null, registered));
        assertFalse(OriginalStore.isSamePreviewOnlyRegistration(registered, null));
    }

    @Test public void aNormalOriginalRecordIsNotBlockedFromUpload() {
        OriginalStore.Record original = new OriginalStore.Record("target-key", URL, 8192L,
                PREVIEW_SHA, DEST, null, "row-42", "sha1-0001", 0L, Collections.emptySet());
        // 对照组：完整原图（状态 ORIGINAL、长度一致）必须允许上传，否则这套闸门会误伤正常照片
        assertEquals(OriginalStore.LocalState.ORIGINAL, original.getLocalState());
        assertFalse(PreviewStateRules.blocksUpload(original.getLocalState(), 8192L,
                original.originalLength));
        assertNotNull(original.sha256);
    }
}
