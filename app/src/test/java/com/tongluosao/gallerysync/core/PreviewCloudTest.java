package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.testing.FakeSharedPreferences;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 云端高清预览图 {@code <root>/.mgs-previews/<rel>} 的双向对齐（第 5 波）。
 *
 * <p>这个目录是 OS1/OS3 Java 后端与 OS4 Native 引擎共用的线上协议，所以本测试的第一组用例
 * 只钉路径拼装：必须与 {@code cpp/preview_guard.h::preview_rel} 和
 * {@code cpp/preview_cloud.cpp::preview_url} 逐字一致，否则“平板优化的图、换机的 OS4 直下”
 * 就会静默变成两次 404 + 一次整份原图下载。
 *
 * <p>第二组用纯离线假 {@link PreviewCloud.Dav} 钉 best-effort 语义：先 MKCOL 父目录再 PUT；
 * 目录建不出来绝不 PUT；任何异常都只返回 false、不向外抛 —— 本地瘦身已经成功，云端镜像
 * 失败不能反过来影响它。
 *
 * <p>第三组钉下载侧：404/410 与任何失败都必须回退原图（不丢图），预览比原图还大同样按 miss
 * 处理（省不了流量）。
 */
public class PreviewCloudTest {

    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    // ------------------------------------------------------------------ 路径拼装

    @Test public void previewPathMatchesTheNativeEngineLayout() {
        assertEquals(".mgs-previews/DCIM/Camera/IMG_0001.jpg",
                PreviewCloud.previewRel("DCIM/Camera/IMG_0001.jpg"));
        // <root>/.mgs-previews/<rel>：与 OS4 preview_url() 同形（相对 base URL）
        assertEquals("MiGallerySync/.mgs-previews/DCIM/Camera/IMG_0001.jpg",
                PreviewCloud.previewRemotePath("MiGallerySync",
                        "MiGallerySync/DCIM/Camera/IMG_0001.jpg"));
        // root 为空时目录直接挂在 base 下
        assertEquals(".mgs-previews/DCIM/IMG_0001.heic",
                PreviewCloud.previewRemotePath("", "DCIM/IMG_0001.heic"));
        // 两端斜杠归一：root/remote 可能来自手改过的配置或旧版本注册表
        assertEquals("MiGallerySync/.mgs-previews/DCIM/IMG_0001.jpg",
                PreviewCloud.previewRemotePath("/MiGallerySync/",
                        "MiGallerySync/DCIM/IMG_0001.jpg"));
        assertEquals(".mgs-previews/a.jpg", PreviewCloud.previewRemotePath(null, "a.jpg"));
        assertEquals(".mgs-previews/a.jpg", PreviewCloud.previewRemotePath("", "/a.jpg"));
    }

    @Test public void remotePathsOutsideTheConfiguredRootAreNeverMirrored() {
        assertNull(PreviewCloud.previewRemotePath("MiGallerySync", "OtherRoot/DCIM/a.jpg"));
        // remotePath 恰好等于 root（没有文件名）时拼不出合法的 .mgs-previews 路径
        assertNull(PreviewCloud.previewRemotePath("MiGallerySync", "MiGallerySync"));
        assertNull(PreviewCloud.previewRemotePath("MiGallerySync", ""));
        assertNull(PreviewCloud.previewRemotePath("MiGallerySync", null));
    }

    @Test public void unsafeRelativePathsAreRejectedLikePreviewRelSafe() {
        assertFalse(PreviewCloud.isSafeRelativePath(null));
        assertFalse(PreviewCloud.isSafeRelativePath(""));
        assertFalse(PreviewCloud.isSafeRelativePath("/abs/path.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath("trailing/"));
        assertFalse(PreviewCloud.isSafeRelativePath("double//slash.jpg"));
        // ".." 段是重点：远端路径来自注册表，不能跳出 .mgs-previews/
        assertFalse(PreviewCloud.isSafeRelativePath("../escape.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath("a/../b.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath("a/./b.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath("a\\b.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath("a/\u0001/b.jpg"));
        assertFalse(PreviewCloud.isSafeRelativePath(repeat('a', PreviewCloud.MAX_RELATIVE_LENGTH + 1)));
        assertEquals("", PreviewCloud.previewRel("../escape.jpg"));
        assertTrue(PreviewCloud.isSafeRelativePath("DCIM/Camera/IMG_0001.JPG"));
        assertTrue(PreviewCloud.isSafeRelativePath("\u76f8\u518c/IMG 1.jpg"));
    }

    @Test public void traversalInARecordedRemotePathCannotEscapeThePreviewDirectory() {
        assertNull(PreviewCloud.previewRemotePath("root", "root/../etc/passwd"));
        assertNull(PreviewCloud.previewRemotePath("root", "root/DCIM/../../x.jpg"));
        // 反斜杠（Windows 风格的手改配置）在上游 AutoDownloadPolicy.relativePath 里先归一成 '/'，
        // 归一后的结果仍被关在 .mgs-previews/ 之内 —— 不是逃逸，所以这里钉住"归一后仍在目录内"。
        // 直接调用 isSafeRelativePath() 仍然拒绝反斜杠（见上一个用例），那是第二道防线。
        assertEquals("root/.mgs-previews/DCIM/a.jpg",
                PreviewCloud.previewRemotePath("root", "root\\DCIM\\a.jpg"));
    }

    // ------------------------------------------------------------------ 上传侧（best-effort）

    @Test public void uploadCreatesTheCollectionsBeforePutting() throws IOException {
        File preview = previewFile("preview.jpg", "jpeg-bytes");
        RecordingDav dav = new RecordingDav();
        assertTrue(PreviewCloud.upload(dav, "MiGallerySync",
                "MiGallerySync/DCIM/Camera/IMG_1.jpg", preview, preview.length()));
        assertEquals(2, dav.calls.size());
        assertEquals("mkcol:MiGallerySync/.mgs-previews/DCIM/Camera", dav.calls.get(0));
        assertEquals("put:MiGallerySync/.mgs-previews/DCIM/Camera/IMG_1.jpg:" + preview.length(),
                dav.calls.get(1));
    }

    @Test public void uploadIsBestEffortAndNeverThrows() throws IOException {
        File preview = previewFile("preview.jpg", "bytes");

        RecordingDav mkcolFails = new RecordingDav();
        mkcolFails.ensureResult = false;
        assertFalse(PreviewCloud.upload(mkcolFails, "root", "root/a.jpg", preview,
                preview.length()));
        // 目录建不出来就绝不 PUT：否则只会换来一次 409
        assertEquals(1, mkcolFails.calls.size());

        RecordingDav putThrows = new RecordingDav();
        putThrows.putFailure = new IllegalStateException("socket closed");
        assertFalse(PreviewCloud.upload(putThrows, "root", "root/a.jpg", preview,
                preview.length()));

        RecordingDav mkcolThrows = new RecordingDav();
        mkcolThrows.ensureFailure = new IllegalStateException("boom");
        assertFalse(PreviewCloud.upload(mkcolThrows, "root", "root/a.jpg", preview,
                preview.length()));

        RecordingDav refused = new RecordingDav();
        refused.putResult = false;
        assertFalse(PreviewCloud.upload(refused, "root", "root/a.jpg", preview,
                preview.length()));
    }

    @Test public void uploadRefusesWhenTheBytesWereReplacedAfterThePreviewWasWritten()
            throws IOException {
        File preview = previewFile("preview.jpg", "1234567890");
        RecordingDav dav = new RecordingDav();
        // 原路径上的长度变了 = 别人换掉了这份字节（例如用户恢复了原图）：
        // 这时把当前字节传上去会把原图推进预览目录，必须放弃
        assertFalse(PreviewCloud.upload(dav, "root", "root/a.jpg", preview,
                preview.length() + 1L));
        assertTrue(dav.calls.isEmpty());
    }

    @Test public void uploadRefusesMissingOrEmptySources() throws IOException {
        RecordingDav dav = new RecordingDav();
        assertFalse(PreviewCloud.upload(dav, "root", "root/a.jpg", null, 10L));
        File empty = temporaryFolder.newFile("empty.jpg");
        assertFalse(PreviewCloud.upload(dav, "root", "root/a.jpg", empty, 0L));
        File missing = new File(temporaryFolder.getRoot(), "not-there.jpg");
        assertFalse(PreviewCloud.upload(dav, "root", "root/a.jpg", missing, 10L));
        assertTrue(dav.calls.isEmpty());
    }

    @Test public void asyncUploadIsANoOpWhenTheSwitchIsOff() throws IOException {
        File preview = previewFile("preview.jpg", "bytes");
        Config off = Config.from(new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("slim_upload_preview", false));
        // 开关关着：连客户端都不该构造（这里只断言不抛、不阻塞）
        PreviewCloud.uploadAsync(off, "root/a.jpg", preview, preview.length());
        // 目标没配好时同样是一个安静的空操作
        PreviewCloud.uploadAsync(Config.from(new FakeSharedPreferences()), "root/a.jpg", preview,
                preview.length());
    }

    // ------------------------------------------------------------------ 下载侧（不丢图）

    @Test public void previewFetchMissesAndTheCallerFallsBackToTheOriginal() throws IOException {
        File staged = previewFile("staged.jpg", "preview-bytes");
        PreviewCloud.Fetcher missing = (path, file) -> {
            throw new WebDavClient.HttpStatusException(404, "GET failed code=404");
        };
        assertFalse(PreviewCloud.fetchPreview(missing, "root/.mgs-previews/a.jpg", staged, 4096L));
        // 404/410 = 云端确实没有预览；其它状态码/网络错是"这次没拿到"，结果同样是回退
        assertTrue(PreviewCloud.isMissingPreview(new WebDavClient.HttpStatusException(404, "x")));
        assertTrue(PreviewCloud.isMissingPreview(new WebDavClient.HttpStatusException(410, "x")));
        assertFalse(PreviewCloud.isMissingPreview(new WebDavClient.HttpStatusException(500, "x")));
        assertFalse(PreviewCloud.isMissingPreview(new IOException("connection reset")));
        assertFalse(PreviewCloud.isMissingPreview(null));
        // 包在 cause 链里的 404 同样算"云端没有预览"
        assertTrue(PreviewCloud.isMissingPreview(new IOException("wrapped",
                new WebDavClient.HttpStatusException(404, "x"))));
        assertTrue(PreviewCloud.shouldFallBackToOriginal(new IOException("x")));
    }

    @Test public void previewFetchAcceptsOnlyAPlausibleSmallerPayload() throws IOException {
        File staged = previewFile("staged.jpg", "smaller-preview");
        PreviewCloud.Fetcher writesPreview = (path, file) -> Files.write(file.toPath(),
                "smaller-preview".getBytes(StandardCharsets.UTF_8));
        assertTrue(PreviewCloud.fetchPreview(writesPreview, "root/.mgs-previews/a.jpg", staged,
                4096L));
        // 比原图还大：省不了流量，按 miss 处理
        assertFalse(PreviewCloud.fetchPreview(writesPreview, "root/.mgs-previews/a.jpg", staged,
                3L));
        // 远端长度未知：只要预览本身合法就接受
        assertTrue(PreviewCloud.fetchPreview(writesPreview, "root/.mgs-previews/a.jpg", staged,
                0L));

        File empty = temporaryFolder.newFile("empty-preview.jpg");
        assertFalse(PreviewCloud.fetchPreview((path, file) -> { }, "root/.mgs-previews/a.jpg",
                empty, 4096L));
    }

    @Test public void previewPayloadPolicyCapsSizeAndRequiresSavings() {
        assertFalse(PreviewCloud.shouldAcceptPreview(0L, 1000L));
        assertFalse(PreviewCloud.shouldAcceptPreview(-1L, 1000L));
        assertTrue(PreviewCloud.shouldAcceptPreview(500L, 1000L));
        assertFalse(PreviewCloud.shouldAcceptPreview(1000L, 1000L));
        assertTrue(PreviewCloud.shouldAcceptPreview(500L, 0L));
        assertFalse(PreviewCloud.shouldAcceptPreview(PreviewCloud.MAX_PREVIEW_BYTES + 1L, 0L));
    }

    // ------------------------------------------------------------------ 要不要走预览分支

    @Test public void previewOnlyIsTriedOnlyWhenTheUserAskedForIt() {
        Config on = config(true, true);
        assertTrue(PreviewCloud.shouldTryPreviewOnly(on, false, false, "IMG_0001.JPG"));
        assertTrue(PreviewCloud.shouldTryPreviewOnly(on, false, false, "IMG_0001.heic"));
        // 自动补齐要原图 / 高清-原图请求要原图
        assertFalse(PreviewCloud.shouldTryPreviewOnly(on, true, false, "IMG_0001.jpg"));
        assertFalse(PreviewCloud.shouldTryPreviewOnly(on, false, true, "IMG_0001.jpg"));
        // 只有会被原地瘦身写成预览的容器才去问 .mgs-previews（省掉必然 404 的往返）
        assertFalse(PreviewCloud.shouldTryPreviewOnly(on, false, false, "screenshot.png"));
        assertFalse(PreviewCloud.shouldTryPreviewOnly(on, false, false, "movie.mp4"));
        assertFalse(PreviewCloud.shouldTryPreviewOnly(on, false, false, "anim.gif"));
        // 开关没开 / 瘦身总开关关掉：都不走
        assertFalse(PreviewCloud.shouldTryPreviewOnly(config(false, true), false, false, "a.jpg"));
        assertFalse(PreviewCloud.shouldTryPreviewOnly(config(true, false), false, false, "a.jpg"));
        assertFalse(PreviewCloud.shouldTryPreviewOnly(null, false, false, "a.jpg"));
    }

    // ------------------------------------------------------------------ 工具

    private static Config config(boolean restorePreviewOnly, boolean slimEnabled) {
        return Config.from(new FakeSharedPreferences()
                .put("replace_mode", "replace")
                .put("base_url", "https://dav.example.com/remote.php/dav/files/u")
                .put("restore_preview_only", restorePreviewOnly)
                .put("slim_enabled", slimEnabled));
    }

    private File previewFile(String name, String content) throws IOException {
        File file = temporaryFolder.newFile(name);
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    /** 记录调用顺序的离线 WebDAV：不联网、可注入失败。 */
    private static final class RecordingDav implements PreviewCloud.Dav {
        final List<String> calls = new ArrayList<>();
        boolean ensureResult = true;
        boolean putResult = true;
        RuntimeException ensureFailure;
        RuntimeException putFailure;

        @Override public boolean ensureCollection(String relativeDir) {
            calls.add("mkcol:" + relativeDir);
            if (ensureFailure != null) {
                throw ensureFailure;
            }
            return ensureResult;
        }

        @Override public boolean put(String remotePath, File localFile) {
            calls.add("put:" + remotePath + ":" + localFile.length());
            if (putFailure != null) {
                throw putFailure;
            }
            return putResult;
        }
    }
}
