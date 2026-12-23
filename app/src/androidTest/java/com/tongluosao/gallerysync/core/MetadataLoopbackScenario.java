package com.tongluosao.gallerysync.core;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.TimeZone;

/** Only ever uses synthetic images, app cache and a host fixture over adb reverse. */
final class MetadataLoopbackScenario {
    static void run(Context context, boolean crossNative) throws Exception {
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "meta-test").toFile();
        try {
            WebDavClient dav = new WebDavClient("http://127.0.0.1:18081", "fixture", "fixture");
            if (crossNative) {
                readNative(dav, work, "IMG_20240501_123456.jpg", 1714538096000L);
                readNative(dav, work, "VID_20240501_123456.mp4", 1635861702000L);
            }
            String root = "/MetadataTest";
            String name = "no-capture-time.jpg";
            String path = root + "/" + name;
            File source = new File(work, name);
            Bitmap image = Bitmap.createBitmap(80, 48, Bitmap.Config.ARGB_8888);
            image.eraseColor(0xff9060ef);
            try (FileOutputStream stream = new FileOutputStream(source)) {
                check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream), "jpeg");
            } finally {
                image.recycle();
            }
            long mtime = 1609502400000L;
            check(source.setLastModified(mtime), "mtime");
            com.tongluosao.gallerysync.provider.PickerScenario.run(context, source);
            String sha = digest(source);
            MetaV2 meta = MetaSidecarBuilder.buildForUpload(source, sha, source.length(), mtime,
                    null, "java", "test", System.currentTimeMillis());
            check(meta != null && meta.takenMs == 0L, "no invented capture time");
            dav.ensureCollection(root);
            dav.put(path, source);
            check("missing".equals(MetaSidecar.readRaw(dav, root, path, work).status), "missing");
            MetaSidecar.EnsureResult written = MetaSidecar.ensureForUpload(dav, root, path, meta, work, true);
            check(written.ok, "write " + written.reason);
            check("existing".equals(MetaSidecar.ensureForUpload(dav, root, path, meta, work, true).reason),
                    "idempotence");
            byte[] sidecar = MetaSidecar.readRaw(dav, root, path, work).bytes;
            check(MetaV2Support.boundMeta(sidecar, source.length(), sha) != null, "binding");
            File landed = new File(work, "landed.jpg");
            dav.get(path, landed);
            check(digest(landed).equals(sha), "download");
            MetaRestore.FileOutcome result = apply(landed, sha, sidecar);
            check("ok".equals(result.status) && landed.lastModified() == mtime, "restore " + result.status);
            check(digest(landed).equals(sha), "original preserved");
            check("stale".equals(apply(landed, "0".repeat(64), sidecar).status),
                    "stale");
            check("missing".equals(apply(landed, sha, null).status), "absent");
            check("invalid".equals(apply(landed, sha, new byte[33000]).status), "invalid");
            if (crossNative) dav.putBytes(root + "/java.json", sidecar);
            String metaPath = RemoteMeta.metaPathFor(root, path);
            for (int size : new int[]{33000, 0}) {
                try {
                    dav.putBytesDirect(metaPath, new byte[size]);
                    check(size > 0, "empty upload incorrectly confirmed");
                } catch (java.io.IOException rejected) {
                    if (size != 0 || dav.propfindSize(metaPath) != 0) throw rejected;
                }
                MetaSidecar.EnsureResult invalid = MetaSidecar.ensureForUpload(dav, root, path, meta, work, true);
                check(!invalid.ok && invalid.pending && dav.propfindSize(metaPath) == size,
                        "invalid existing sidecar protected " + size);
            }
        } finally {
            File[] files = work.listFiles();
            if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(work.toPath());
        }
    }

    /** Fixtures are the actual native JPEG/MP4 upload responses, served unchanged. */
    private static void readNative(WebDavClient dav, File work, String name, long taken) throws Exception {
        File landed = new File(work, name);
        String path = "/Native/" + name;
        dav.get(path, landed);
        String sha = digest(landed);
        byte[] raw = MetaSidecar.readRaw(dav, "/Native", path, work).bytes;
        MetaV2 bound = MetaV2Support.boundMeta(raw, landed.length(), sha);
        check(bound != null && "native".equals(bound.generatorBackend), "native binding");
        check(bound.takenMs == taken, "native capture");
        check("ok".equals(apply(landed, sha, raw).status), "native restore");
        check(landed.lastModified() == bound.mtimeMs && digest(landed).equals(sha), "native bytes/time");
    }

    private static MetaRestore.FileOutcome apply(File f, String sha, byte[] bytes) {
        return MetaRestore.applyBytes(f, f.getName(), f.length(), sha, bytes, new JpegExifWriter(),
                0, TimeZone.getDefault(), true, true);
    }

    private static String digest(File f) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f.toPath()));
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }

    private static void check(boolean ok, String stage) {
        if (!ok) throw new AssertionError(stage);
    }
}
