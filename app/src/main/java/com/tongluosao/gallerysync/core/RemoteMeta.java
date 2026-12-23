package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 远端时间旁车：上传时把"这份文件原本属于何时"写在 WebDAV 上，下载/换机后能还原。
 *
 * <p>为什么不能只靠服务器：真机审计确认 WebDAV 的 {@code getlastmodified} 全部是<b>上传时刻</b>
 * （5507 个截屏里只有 2 个与文件名时间吻合），{@code PROPPATCH} 虽然出现在 Allow 里但没有客户端
 * 保证生效，{@code X-OC-MTime} 也只有 Nextcloud 系认。所以时间必须由我们自己保存 —— 一个点目录
 * 里的单行 JSON，和已有的 {@code .mgs-hashes} 旁车并列。
 *
 * <p>格式（单行，UTF-8，≤2KiB）：
 * <pre>
 * {"schema":"mgs-meta/1","length":123,"sha256":"...","mtimeMs":1699,"mtimeSource":"filename",
 *  "takenMs":1699,"takenSource":"filename","tzOffsetMinutes":480,"video":false}
 * </pre>
 *
 * <p>三条硬规则：
 * <ul>
 *   <li>{@code mtimeSource=server} 一律拒收 —— 服务器时间就是上传时间，正是要躲开的那个值；</li>
 *   <li>任何坏输入 parse 返回 null（当作"没有旁车"），绝不抛异常打断上传/下载；</li>
 *   <li>写失败只记日志：旁车是加速/还原用的附加证据，不能让一次上传因此判失败。</li>
 * </ul>
 *
 * <p>路径映射与 {@link RemoteHashes} 完全同构：{@code <root>/.mgs-meta/<相对路径>.mgs-meta.json}，
 * 用 {@code /} 手拼（Windows 上跑单测时 File 会给反斜杠，那就不是 WebDAV 路径了）。
 */
public final class RemoteMeta {

    /** 旁车目录（点开头：宿主扫描器与相册都不看）。 */
    public static final String DIR = ".mgs-meta";
    /** 旁车后缀。 */
    public static final String SUFFIX = ".mgs-meta.json";
    /** 格式版本。 */
    public static final String SCHEMA = "mgs-meta/1";
    /** 单份旁车上限。 */
    public static final int MAX_BYTES = 2048;

    /** 旁车内容。字段都可缺失，缺失即"没有这条证据"。 */
    public static final class Entry {
        public final long length;
        public final String sha256;
        public final long mtimeMs;
        public final String mtimeSource;
        public final long takenMs;
        public final String takenSource;
        public final int tzOffsetMinutes;
        public final boolean video;

        public Entry(long length, String sha256, long mtimeMs, String mtimeSource, long takenMs,
                String takenSource, int tzOffsetMinutes, boolean video) {
            this.length = length;
            this.sha256 = sha256;
            this.mtimeMs = mtimeMs;
            this.mtimeSource = mtimeSource;
            this.takenMs = takenMs;
            this.takenSource = takenSource;
            this.tzOffsetMinutes = tzOffsetMinutes;
            this.video = video;
        }

        /** mtime 是否可用（合法来源 + 合理窗口）。 */
        public boolean hasMtime() {
            return !"server".equalsIgnoreCase(mtimeSource)
                    && CaptureTimePriority.plausible(mtimeMs);
        }

        /** 拍摄时间是否可用。 */
        public boolean hasTaken() {
            return CaptureTimePriority.plausible(takenMs);
        }
    }

    private RemoteMeta() {
    }

    /** Join a root-relative path (no leading slash) onto the remote root. */
    public static String joinRemote(String remoteRoot, String rel) {
        String root = trimRoot(remoteRoot);
        String r = rel == null ? "" : rel.replace('\\', '/');
        while (r.startsWith("/")) r = r.substring(1);
        if (r.isEmpty()) return root.isEmpty() ? "/" : root;
        return (root.isEmpty() ? "/" : root + "/") + r;
    }

    /** Root-relative path of a remote path, '' for the root itself, null when outside the root. */
    public static String relativeFromRoot(String remoteRoot, String remotePath) {
        String root = trimRoot(remoteRoot);
        String path = remotePath == null ? "" : remotePath.trim().replace('\\', '/');
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (root.isEmpty()) {
            return path.startsWith("/") ? path.substring(1) : path;
        }
        if (path.equalsIgnoreCase(root)) return "";
        if (path.regionMatches(true, 0, root, 0, root.length())
                && path.length() > root.length() && path.charAt(root.length()) == '/') {
            return path.substring(root.length() + 1);
        }
        return null;
    }

    /** Returns the v2 sidecar body when the entry is v2 (read-only helper for callers/tests). */
    public static MetaV2.Envelope parseAny(byte[] raw) {
        return MetaV2.parse(raw);
    }

    /** 旁车路径：{@code <root>/.mgs-meta/<相对路径>.mgs-meta.json}。 */
    public static String metaPathFor(String remoteRoot, String remotePath) {
        String root = trimRoot(remoteRoot);
        String relative = relFromRoot(remoteRoot, remotePath);
        if (relative == null) {
            // outside the root: preserve the legacy RemoteHashes layout (path appended relative to root)
            relative = RemoteHashes.relativeOf(remoteRoot, remotePath);
        }
        StringBuilder out = new StringBuilder(root);
        out.append('/').append(DIR);
        if (!relative.isEmpty() && !"/".equals(relative)) {
            if (relative.charAt(0) != '/') {
                out.append('/');
            }
            out.append(relative);
        }
        return out.append(SUFFIX).toString();
    }

    /**
     * 序列化。任何自相矛盾的内容都返回 null —— 宁可不写，也不写一条会误导还原的证据。
     */
    public static String format(Entry entry) {
        if (entry == null) {
            return null;
        }
        if (entry.length < 0L) {
            return null;
        }
        if (entry.mtimeMs > 0L && !entry.hasMtime()) {
            return null;
        }
        if (entry.takenMs > 0L && !entry.hasTaken()) {
            return null;
        }
        if (entry.mtimeMs <= 0L && entry.takenMs <= 0L) {
            return null;
        }
        StringBuilder out = new StringBuilder(256);
        out.append("{\"schema\":\"").append(SCHEMA).append("\"")
                .append(",\"length\":").append(entry.length);
        if (entry.sha256 != null && entry.sha256.length() == 64) {
            out.append(",\"sha256\":\"").append(entry.sha256.toLowerCase(Locale.US)).append('"');
        }
        if (entry.mtimeMs > 0L) {
            out.append(",\"mtimeMs\":").append(entry.mtimeMs)
                    .append(",\"mtimeSource\":\"").append(entry.mtimeSource).append('"');
        }
        if (entry.takenMs > 0L) {
            out.append(",\"takenMs\":").append(entry.takenMs)
                    .append(",\"takenSource\":\"").append(entry.takenSource).append('"');
        }
        out.append(",\"tzOffsetMinutes\":").append(entry.tzOffsetMinutes)
                .append(",\"video\":").append(entry.video)
                .append("}\n");
        return out.length() <= MAX_BYTES ? out.toString() : null;
    }

    /**
     * 解析旁车；坏输入（非 JSON、schema 不符、超长、时间来源为 server）一律返回 null。
     */
    public static Entry parse(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{") || !text.endsWith("}")) {
            return null;
        }
        if (!SCHEMA.equals(stringField(text, "schema"))) {
            return null;
        }
        String mtimeSource = stringField(text, "mtimeSource");
        if (mtimeSource != null && "server".equalsIgnoreCase(mtimeSource)) {
            return null;
        }
        long mtimeMs = longField(text, "mtimeMs", 0L);
        long takenMs = longField(text, "takenMs", 0L);
        if (mtimeMs > 0L && !CaptureTimePriority.plausible(mtimeMs)) {
            return null;
        }
        if (takenMs > 0L && !CaptureTimePriority.plausible(takenMs)) {
            return null;
        }
        return new Entry(longField(text, "length", -1L), stringField(text, "sha256"),
                mtimeMs, mtimeSource, takenMs, stringField(text, "takenSource"),
                (int) longField(text, "tzOffsetMinutes", 0L), boolField(text, "video"));
    }

    /** 读 v1 旁车（兼容旧调用方）；v2 旁车读取走 {@link MetaSidecar#readRaw}。 */
    public static Entry readOrNull(WebDavClient client, String remoteRoot, String remotePath,
            File tmpDir) {
        if (client == null || remotePath == null || remotePath.isEmpty()) {
            return null;
        }
        String path = metaPathFor(remoteRoot, remotePath);
        File tmp = null;
        try {
            long size = client.propfindSize(path);
            if (size <= 0L || size > MAX_BYTES) {
                return null;
            }
            if (tmpDir != null && !tmpDir.isDirectory() && !tmpDir.mkdirs()
                    && !tmpDir.isDirectory()) {
                tmpDir = null;
            }
            tmp = tmpDir == null ? File.createTempFile("mgs-meta-read-", ".json")
                    : File.createTempFile("mgs-meta-read-", ".json", tmpDir);
            client.get(path, tmp);
            return parse(readBytes(tmp));
        } catch (Throwable t) {
            Logger.d("event=remote_meta_read_failed path=" + path + " reason=" + t.getMessage());
            return null;
        } finally {
            if (tmp != null && tmp.exists() && !tmp.delete()) {
                Logger.d("event=remote_meta_temp_cleanup_failed path=" + tmp.getAbsolutePath());
            }
        }
    }

    /** 写一份旁车；失败只记日志并返回 false，调用方（上传收尾）绝不受影响。 */
    public static boolean tryWrite(WebDavClient client, String remoteRoot, String remotePath,
            Entry entry) {
        if (client == null || remotePath == null || remotePath.isEmpty()) {
            return false;
        }
        String body = format(entry);
        if (body == null) {
            Logger.d("event=remote_meta_skipped reason=invalid_entry remote=" + remotePath);
            return false;
        }
        String path = metaPathFor(remoteRoot, remotePath);
        try {
            int slash = path.lastIndexOf('/');
            if (slash > 0) {
                client.ensureCollection(path.substring(0, slash));
            }
            client.putBytes(path, body.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Throwable t) {
            Logger.w("event=remote_meta_write_failed path=" + path + " reason=" + t.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------ JSON 小工具

    private static String stringField(String json, String key) {
        String token = "\"" + key + "\":";
        int at = json.indexOf(token);
        if (at < 0) {
            return null;
        }
        int open = json.indexOf('"', at + token.length());
        if (open < 0) {
            return null;
        }
        int close = json.indexOf('"', open + 1);
        if (close < 0) {
            return null;
        }
        return json.substring(open + 1, close);
    }

    private static long longField(String json, String key, long fallback) {
        String token = "\"" + key + "\":";
        int at = json.indexOf(token);
        if (at < 0) {
            return fallback;
        }
        int pos = at + token.length();
        int end = pos;
        while (end < json.length()) {
            char c = json.charAt(end);
            if (c == '-' || (c >= '0' && c <= '9')) {
                end++;
            } else {
                break;
            }
        }
        if (end == pos) {
            return fallback;
        }
        try {
            return Long.parseLong(json.substring(pos, end));
        } catch (NumberFormatException unreadable) {
            return fallback;
        }
    }

    private static boolean boolField(String json, String key) {
        String token = "\"" + key + "\":";
        int at = json.indexOf(token);
        return at >= 0 && json.startsWith("true", at + token.length());
    }

    private static byte[] readBytes(File file) throws IOException {
        int length = (int) Math.min(file.length(), MAX_BYTES);
        byte[] buffer = new byte[length];
        try (InputStream in = new FileInputStream(file)) {
            int total = 0;
            while (total < length) {
                int read = in.read(buffer, total, length - total);
                if (read <= 0) {
                    break;
                }
                total += read;
            }
            if (total == length) {
                return buffer;
            }
            byte[] shorter = new byte[total];
            System.arraycopy(buffer, 0, shorter, 0, total);
            return shorter;
        }
    }

    /** Root relative path from remoteRoot (no leading slash), or null when outside the root. */
    public static String relFromRoot(String remoteRoot, String remotePath) {
        String relative = relativeFromRoot(remoteRoot, remotePath);
        if (relative == null) {
            relative = RemoteHashes.relativeOf(remoteRoot, remotePath);
            if (relative == null || relative.startsWith("/")) return null;
        }
        while (relative.startsWith("/")) relative = relative.substring(1);
        if (relative.length() > 1 && relative.endsWith("/")) {
            relative = relative.substring(0, relative.length() - 1);
        }
        return relative.isEmpty() ? "" : relative;
    }

    /** '/'-joined remote path: root + '/' + relative, without doubling the slash. */
    static String joinPath(String root, String relative) {
        StringBuilder out = new StringBuilder(root == null ? "" : root);
        String r = relative == null ? "" : relative;
        while (r.startsWith("/")) r = r.substring(1);
        if (!r.isEmpty()) {
            if (out.length() == 0) out.append('/');
            else if (out.charAt(out.length() - 1) != '/') out.append('/');
            out.append(r);
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    private static String trimRoot(String remoteRoot) {
        String value = remoteRoot == null ? "" : remoteRoot.trim().replace('\\', '/');
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return "/".equals(value) ? "" : value;
    }

    /** 测试/日志用：把 entry 的结论压成一行。 */
    static String describe(Entry entry) {
        if (entry == null) {
            return "none";
        }
        return "len=" + entry.length + " mtime=" + entry.mtimeMs + "/" + entry.mtimeSource
                + " taken=" + entry.takenMs + "/" + entry.takenSource;
    }
}
