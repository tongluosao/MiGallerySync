package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 远端时间旁车 {@code .mgs-meta}：跨设备/换机后唯一还活着的"原始时间"证据。
 *
 * <p>三条红线逐一钉住：{@code mtimeSource=server} 拒收（服务器时间就是上传时间）、坏 JSON
 * 当"没有旁车"、路径映射必须用 {@code /} 手拼（Windows 单测里的 {@code File} 会给反斜杠）。
 */
public class RemoteMetaTest {

    private static final String ROOT = "/dav/相册";
    private static final String FILE = "/dav/相册/DCIM/Camera/IMG_20240102_123456.jpg";

    @Test public void formatAndParseRoundTrip() {
        RemoteMeta.Entry entry = new RemoteMeta.Entry(123456L, repeat('a', 64), 1704170096000L,
                "filename", 1704170096000L, "filename", 480, false);
        String json = RemoteMeta.format(entry);
        assertNotNull(json);
        assertTrue(json.contains("\"schema\":\"" + RemoteMeta.SCHEMA + "\""));
        RemoteMeta.Entry parsed = RemoteMeta.parse(json.getBytes(StandardCharsets.UTF_8));
        assertNotNull(parsed);
        assertEquals(entry.length, parsed.length);
        assertEquals(entry.sha256, parsed.sha256);
        assertEquals(entry.mtimeMs, parsed.mtimeMs);
        assertEquals("filename", parsed.mtimeSource);
        assertEquals(entry.takenMs, parsed.takenMs);
        assertEquals(480, parsed.tzOffsetMinutes);
        assertFalse(parsed.video);
        assertTrue(parsed.hasMtime());
        assertTrue(parsed.hasTaken());
    }

    @Test public void serverTimeIsNeverAccepted() {
        String json = "{\"schema\":\"mgs-meta/1\",\"length\":1,\"mtimeMs\":1704170096000,"
                + "\"mtimeSource\":\"server\"}";
        assertNull(RemoteMeta.parse(json.getBytes(StandardCharsets.UTF_8)));
        // 即使手写 entry 也格式化不出"server 时间"
        assertNull(RemoteMeta.format(new RemoteMeta.Entry(1L, null, 1704170096000L, "server",
                0L, null, 0, false)));
        RemoteMeta.Entry conflicting = new RemoteMeta.Entry(1L, null, 1704170096000L, "SERVER",
                0L, null, 0, false);
        assertFalse(conflicting.hasMtime());
        assertNull(RemoteMeta.format(conflicting));
    }

    @Test public void brokenContentIsTreatedAsNoSidecar() {
        assertNull(RemoteMeta.parse(null));
        assertNull(RemoteMeta.parse(new byte[0]));
        assertNull(RemoteMeta.parse("not json".getBytes(StandardCharsets.UTF_8)));
        assertNull(RemoteMeta.parse("{\"schema\":\"other/1\"}".getBytes(
                StandardCharsets.UTF_8)));
        // 超过 2KiB 上限
        byte[] huge = new byte[RemoteMeta.MAX_BYTES + 1];
        java.util.Arrays.fill(huge, (byte) 'x');
        assertNull(RemoteMeta.parse(huge));
        // 时间在窗口外（1970）
        assertNull(RemoteMeta.parse(("{\"schema\":\"mgs-meta/1\",\"mtimeMs\":1,"
                + "\"mtimeSource\":\"fs\"}").getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void emptyEvidenceIsNotWritten() {
        assertNull(RemoteMeta.format(new RemoteMeta.Entry(10L, null, 0L, null, 0L, null, 0,
                false)));
        assertNull(RemoteMeta.format(null));
    }

    @Test public void sidecarPathMirrorsTheAlbumPathWithForwardSlashes() {
        assertEquals(ROOT + "/.mgs-meta/DCIM/Camera/IMG_20240102_123456.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT, FILE));
        // 根目录带尾斜杠、以及 Windows 反斜杠输入都要归一
        assertEquals(ROOT + "/.mgs-meta/DCIM/Camera/IMG_20240102_123456.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT + "/", FILE.replace('/', '\\')));
        // 根目录大小写被服务器改写：前缀跟着 root 的写法走，相对段保留原路径大小写
        assertEquals("/DAV/相册/.mgs-meta/DCIM/Camera/IMG_20240102_123456.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor("/DAV/相册", FILE));
    }

    private static String repeat(char c, int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            out.append(c);
        }
        return out.toString();
    }
}
