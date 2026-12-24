package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Loopback WebDAV tests for the mgs-meta/2 sidecar HTTP layer (spec 7.1 / 7.4 / 10.1):
 * path mapping, trusted hash / state, raw read, ensure-for-upload retry and verification.
 */
public class MetaSidecarHttpTest {

    private static final String ROOT = "/dav/root";
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String AUTH = "Basic " + java.util.Base64.getEncoder()
            .encodeToString("user:pass".getBytes(StandardCharsets.UTF_8));

    /** Tiny in-memory WebDAV server; records every request line and PUT count per path. */
    private static final class MiniDav implements AutoCloseable {
        final ServerSocket server;
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final Map<String, Integer> putCounts = new ConcurrentHashMap<>();
        /** File paths whose PROPFIND 207 response omits getcontentlength (propfindSize -> 0 = unknown). */
        final java.util.Set<String> omitLengthPaths = ConcurrentHashMap.newKeySet();
        final List<String> methods = Collections.synchronizedList(new ArrayList<String>());
        volatile int headStatus = 404;
        volatile int mkcolStatus = 201;
        volatile int putStatus = 201;
        volatile int propfindStatus = 207;
        volatile int getStatus = 200;
        volatile int failNextPuts;
        private final Thread thread;
        private volatile boolean running = true;

        MiniDav() throws Exception {
            server = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
            files.put("/dav/.", new byte[0]);
            files.put("/dav/root/.", new byte[0]);
            thread = new Thread(this::acceptLoop, "mini-dav");
            thread.setDaemon(true);
            thread.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        /** Base URL with the /dav mount path: WebDavClient resolves collection names relative to it. */
        String mount() {
            // Remote paths passed to WebDavClient are absolute ("/dav/root/..."), and the client
            // appends them to the base URL — so the base URL itself must not repeat the mount.
            return url();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket s = server.accept();
                    Thread t = new Thread(() -> handle(s), "mini-dav-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (Exception e) {
                    if (!running) return;
                }
            }
        }

        private void handle(Socket s) {
            try {
                handleConn(s);
            } catch (Throwable t) {
                // connection ended
            }
        }

        private void handleConn(Socket s) throws Exception {
            try (Socket sock = s) {
                sock.setSoTimeout(15000);
                InputStream in = sock.getInputStream();
                boolean first = true;
                while (true) {
                    String requestLine = readLine(in);
                    if (requestLine == null || requestLine.isEmpty()) return;
                    String[] parts = requestLine.split(" ");
                    String method = parts[0];
                    String path = decode(parts[1].replaceAll("\\?.*$", ""));
                    Map<String, String> headers = new LinkedHashMap<>();
                    String line;
                    while ((line = readLine(in)) != null && !line.isEmpty()) {
                        int idx = line.indexOf(':');
                        if (idx > 0) headers.put(line.substring(0, idx).trim().toLowerCase(),
                                line.substring(idx + 1).trim());
                    }
                    int len = 0;
                    if (headers.containsKey("content-length")) {
                        try {
                            len = Integer.parseInt(headers.get("content-length"));
                        } catch (Exception ignored) {
                            len = 0;
                        }
                    }
                    byte[] body = new byte[len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(body, off, len - off);
                        if (n < 0) break;
                        off += n;
                    }
                    if (!AUTH.equals(headers.get("authorization"))) {
                        respond(sock.getOutputStream(), 401, "text/plain", new byte[0], false);
                        return;
                    }
                    methods.add(method + " " + path);
                    boolean keepAlive = first && "keep-alive".equalsIgnoreCase(headers.get("connection"));
                    first = false;
                    OutputStream out = sock.getOutputStream();
                    switch (method) {
                        case "HEAD":
                            respond(out, headStatus, "text/plain", new byte[0], keepAlive);
                            break;
                        case "PROPFIND": {
                            if (propfindStatus != 207) {
                                respond(out, propfindStatus, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            String depth = headers.containsKey("depth") ? headers.get("depth") : "1";
                            boolean isDir = hasDir(path.endsWith("/") && path.length() > 1
                                    ? path.substring(0, path.length() - 1) : path);
                            byte[] f = isDir ? null : files.get(path);
                            if (!isDir && f == null) {
                                respond(out, 404, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            StringBuilder xml = new StringBuilder(
                                    "<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\">");
                            xml.append(respXml(path, isDir, isDir ? 0L : f.length));
                            if (isDir && !"0".equals(depth)) {
                                TreeSet<String> names = new TreeSet<>();
                                String prefix = path.endsWith("/") ? path : path + "/";
                                for (String k : files.keySet()) {
                                    if (!k.startsWith(prefix)) continue;
                                    String rest = k.substring(prefix.length());
                                    if (rest.endsWith("/.")) {
                                        names.add(rest.substring(0, rest.length() - 1));
                                        continue;
                                    }
                                    int slash = rest.indexOf('/');
                                    if (slash < 0) names.add(rest);
                                    else names.add(rest.substring(0, slash) + "/");
                                }
                                for (String n : names) {
                                    boolean d = n.endsWith("/");
                                    String clean = d ? n.substring(0, n.length() - 1) : n;
                                    String childPath = prefix + clean;
                                    if (d) {
                                        xml.append(respXml(childPath, true, 0L));
                                    } else {
                                        byte[] cf = files.get(childPath);
                                        xml.append(respXml(childPath, false, cf == null ? 0L : cf.length));
                                    }
                                }
                            }
                            xml.append("</D:multistatus>");
                            respond(out, 207, "application/xml; charset=utf-8",
                                    xml.toString().getBytes(StandardCharsets.UTF_8), keepAlive);
                            break;
                        }
                        case "GET": {
                            if (getStatus != 200) {
                                respond(out, getStatus, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            byte[] f = files.get(path);
                            if (f == null) respond(out, 404, "text/plain", new byte[0], keepAlive);
                            else respond(out, 200, "application/octet-stream", f, keepAlive);
                            break;
                        }
                        case "PUT": {
                            if (path.endsWith("/")) {
                                respond(out, 405, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            if (failNextPuts > 0) {
                                failNextPuts--;
                                respond(out, 500, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            if (putStatus != 201) {
                                respond(out, putStatus, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            files.put(path, body);
                            putCounts.merge(path, 1, Integer::sum);
                            respond(out, 201, "text/plain", new byte[0], keepAlive);
                            break;
                        }
                        case "MKCOL": {
                            String dir = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                            int sl = dir.lastIndexOf('/');
                            String par = sl <= 0 ? "/" : dir.substring(0, sl);
                            if (!hasDir(par)) {
                                respond(out, 409, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            if (hasDir(dir)) {
                                respond(out, 405, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            if (mkcolStatus != 201) {
                                respond(out, mkcolStatus, "text/plain", new byte[0], keepAlive);
                                break;
                            }
                            files.put(dir + "/.", new byte[0]);
                            respond(out, 201, "text/plain", new byte[0], keepAlive);
                            break;
                        }
                        case "DELETE": {
                            files.remove(path);
                            respond(out, 204, "text/plain", new byte[0], keepAlive);
                            break;
                        }
                        default: {
                            respond(out, 405, "text/plain", new byte[0], keepAlive);
                            break;
                        }
                    }
                    if (!keepAlive) return;
                }
            }
        }

        boolean hasDir(String p) {
            return p.equals("/") || p.isEmpty() || p.equals("/dav") || p.equals("/dav/root")
                    || files.containsKey(p + "/.");
        }

        String respXml(String p, boolean dir, long len) {
            StringBuilder sb = new StringBuilder();
            sb.append("<D:response><D:href>").append(p).append(dir ? "/" : "").append("</D:href>");
            if (dir) {
                sb.append("<D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype>"
                        + "<D:getcontentlength>0</D:getcontentlength></D:prop>"
                        + "<D:status>HTTP/1.1 200 OK</D:status></D:propstat>");
            } else {
                sb.append("<D:propstat><D:prop><D:resourcetype/>");
                if (!omitLengthPaths.contains(p)) {
                    sb.append("<D:getcontentlength>").append(len).append("</D:getcontentlength>");
                }
                sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>");
            }
            sb.append("</D:response>");
            return sb.toString();
        }

        private static void respond(OutputStream out, int status, String type, byte[] body,
                boolean keepAlive) throws Exception {
            String head = "HTTP/1.1 " + status + " X\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + body.length + "\r\nConnection: "
                    + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            if (body.length > 0) out.write(body);
            out.flush();
        }

        private static String readLine(InputStream in) throws Exception {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) {
                if (c == '\n') break;
                if (c != '\r') sb.append((char) c);
                if (sb.length() > 8192) return null;
            }
            return c < 0 && sb.length() == 0 ? null : sb.toString();
        }

        private static String decode(String raw) {
            try {
                return java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8");
            } catch (Exception e) {
                return raw;
            }
        }

        @Override
        public void close() {
            running = false;
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static MetaV2 meta(long length, String sha) {
        MetaV2 m = new MetaV2();
        m.length = length;
        m.sha256 = sha;
        m.kind = "image";
        m.mtimeMs = 1704170096000L;
        m.mtimeSource = "fs";
        m.generatorBackend = "java";
        m.generatorVersion = "1.0";
        m.writtenAtMs = 1704170100000L;
        return m;
    }

    private static File tmpDir() {
        File d = new File(System.getProperty("java.io.tmpdir"), "mgs-meta-test-tmp-" + System.nanoTime());
        d.mkdirs();
        return d;
    }

    @Test public void lockProbeNeverPutsOrDeletesEvenWhenPathIsMissing() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            String p = "/dav/root/photo.jpg";
            assertFalse(client.probeLocked(p));
            dav.headStatus = 423;
            assertTrue(client.probeLocked(p));
            dav.headStatus = 200;
            dav.files.put(p, new byte[]{42});
            assertFalse(client.probeLocked(p));
            assertEquals(Arrays.asList("HEAD " + p, "HEAD " + p, "HEAD " + p), dav.methods);
            assertEquals(42, dav.files.get(p)[0]);
        }
    }

    @Test public void repairRequiresAnExplicitZeroLengthOnTheTargetFile() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            String p = "/dav/root/collection.jpg";
            assertFalse(client.confirmedEmptyFile(p));
            assertFalse(client.confirmedEmptyFile("/dav/root"));
            dav.files.put(p, new byte[]{42});
            assertFalse(client.confirmedEmptyFile(p));
            dav.omitLengthPaths.add(p);
            assertFalse(client.confirmedEmptyFile(p));
            dav.files.put(p, new byte[0]);
            dav.omitLengthPaths.clear();
            assertTrue(client.confirmedEmptyFile(p));
            dav.propfindStatus = 403;
            assertFalse(client.confirmedEmptyFile(p));
        }
    }

    @Test public void metaPathMatchesRemoteHashesRelativeLayout() {
        assertEquals("/dav/root/.mgs-meta/DCIM/Camera/a.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT, ROOT + "/DCIM/Camera/a.jpg"));
        assertEquals("/dav/root/.mgs-meta/DCIM/Camera/a.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT + "/", ROOT + "/DCIM/Camera/a.jpg"));
        assertEquals("/DAV/ROOT/.mgs-meta/DCIM/Camera/a.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT.toUpperCase(), ROOT + "/DCIM/Camera/a.jpg"));
        // non-ASCII paths are stored verbatim in the sidecar path (URL-encoded only on the wire)
        assertEquals("/dav/root/.mgs-meta/DCIM/相机/照片.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT, ROOT + "/DCIM/相机/照片.jpg"));
        assertEquals(RemoteHashes.hashPathFor(ROOT, ROOT + "/DCIM/Camera/a.jpg").replace(".mgs-hashes/", ".mgs-meta/")
                .replace(".sha256", ".mgs-meta.json"),
                RemoteMeta.metaPathFor(ROOT, ROOT + "/DCIM/Camera/a.jpg"));
        // root case is preserved from the configured root; relative rel is matched case-insensitively
        assertEquals("/DAV/ROOT/.mgs-meta/x.jpg.mgs-meta.json",
                RemoteMeta.metaPathFor(ROOT.toUpperCase(), ROOT + "/x.jpg"));
        assertEquals(RemoteHashes.relativeOf(ROOT.toUpperCase(), ROOT + "/x.jpg"),
                RemoteHashes.relativeOf(ROOT, ROOT + "/x.jpg"));
        assertEquals("DCIM/a.jpg", MetaSidecar.relOf(ROOT, ROOT + "/DCIM/a.jpg"));
        assertNull(MetaSidecar.relOf(ROOT, "/elsewhere/a.jpg"));
        assertTrue(MetaSidecar.isHiddenRel(".mgs-meta/a.json"));
        assertFalse(MetaSidecar.isHiddenRel("DCIM/a.jpg"));
        assertFalse(MetaRestore.isSafeRel("../x"));
        assertFalse(MetaRestore.isSafeRel("/abs"));
        assertTrue(MetaRestore.isSafeRel("DCIM/Camera/a.jpg"));
    }

    @Test public void readRawMissingSmallAndOversize() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                MetaSidecar.ReadResult missing = MetaSidecar.readRaw(client, ROOT, ROOT + "/a.jpg", tmp);
                assertEquals("missing", missing.status);
                assertNull(missing.bytes);

                String sidecarPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/a.jpg");
                byte[] body = meta(3L, SHA).format().getBytes(StandardCharsets.UTF_8);
                dav.files.put(sidecarPath, body);
                MetaSidecar.ReadResult ok = MetaSidecar.readRaw(client, ROOT, ROOT + "/a.jpg", tmp);
                assertEquals("ok:" + ok.reason, "ok", ok.status);
                assertEquals(body.length, ok.bytes.length);
                MetaV2.Envelope env = MetaV2.parse(ok.bytes);
                assertTrue(env.ok());
                assertEquals(SHA, env.meta.sha256);

                dav.files.put(sidecarPath, new byte[MetaV2.MAX_BYTES + 1]);
                MetaSidecar.ReadResult big = MetaSidecar.readRaw(client, ROOT, ROOT + "/a.jpg", tmp);
                assertEquals("invalid_size", big.status);

                dav.getStatus = 500;
                dav.files.put(sidecarPath, body);
                MetaSidecar.ReadResult failed = MetaSidecar.readRaw(client, ROOT, ROOT + "/a.jpg", tmp);
                assertEquals("failed", failed.status);
                assertEquals("http_500", failed.reason);
            } finally {
                client.close();
            }
        }
    }

    @Test public void readRawPropfindZeroMustGetAndClassifyEmptyOversizeAndErrors() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                String sidecarPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/zero.jpg");
                byte[] body = meta(3L, SHA).format().getBytes(StandardCharsets.UTF_8);
                dav.files.put(sidecarPath, body);
                dav.omitLengthPaths.add(sidecarPath);
                // PROPFIND 207 without getcontentlength: object exists but size is unknown (0).
                assertEquals(0L, client.propfindSize(sidecarPath));
                MetaSidecar.ReadResult ok = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("ok:" + ok.reason, "ok", ok.status);
                assertArrayEquals(body, ok.bytes);

                // Same PROPFIND 0 condition, empty remote body: must GET and report invalid_size.
                dav.files.put(sidecarPath, new byte[0]);
                assertEquals(0L, client.propfindSize(sidecarPath));
                MetaSidecar.ReadResult empty = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("invalid_size", empty.status);
                assertEquals("invalid_size", empty.reason);
                assertNull(empty.bytes);

                // Same PROPFIND 0 condition, >32768 remote body: GET detects invalid_size.
                byte[] oversized = new byte[MetaV2.MAX_BYTES + 1];
                Arrays.fill(oversized, (byte) 'a');
                dav.files.put(sidecarPath, oversized);
                assertEquals(0L, client.propfindSize(sidecarPath));
                MetaSidecar.ReadResult big = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("invalid_size", big.status);
                assertNull(big.bytes);

                // GET 404 / 410 with an otherwise existing PROPFIND entry is still missing.
                dav.files.put(sidecarPath, body);
                dav.getStatus = 404;
                MetaSidecar.ReadResult get404 = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("missing", get404.status);
                dav.getStatus = 410;
                MetaSidecar.ReadResult get410 = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("missing", get410.status);

                // Other GET status / timeout-class errors are failed, never missing.
                dav.getStatus = 500;
                MetaSidecar.ReadResult get500 = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("failed", get500.status);
                assertEquals("http_500", get500.reason);
                dav.getStatus = 200;

                // PROPFIND -2 (cannot determine): failed, never missing.
                dav.propfindStatus = 500;
                MetaSidecar.ReadResult propfindFailed = MetaSidecar.readRaw(client, ROOT,
                        ROOT + "/zero.jpg", tmp);
                assertEquals("failed", propfindFailed.status);
                assertEquals("io", propfindFailed.reason);
                dav.propfindStatus = 207;

                // Truly missing: PROPFIND -1 (404).
                dav.files.remove(sidecarPath);
                MetaSidecar.ReadResult missing = MetaSidecar.readRaw(client, ROOT, ROOT + "/zero.jpg", tmp);
                assertEquals("missing", missing.status);
                assertNull(missing.bytes);
            } finally {
                client.close();
            }
        }
    }

    private static byte[] localJpg(File dir, String name, byte[] body) throws Exception {
        File f = new File(dir, name);
        java.nio.file.Files.write(f.toPath(), body);
        return body;
    }

    private static final class EventCollector implements MetaBackfill.Listener {
        final List<String> events = Collections.synchronizedList(new ArrayList<String>());

        @Override public void onEvent(String event, String rel, String reason) {
            events.add(event + "|" + rel + "|" + reason);
        }

        @Override public void onAction(String event, String rel, String action, String reason) {
            events.add(event + "|" + rel + "|" + action + "|" + reason);
        }
    }

    @Test public void backfillPropfindZeroReadsValidSidecarAsIdempotentNoOverwrite() throws Exception {
        byte[] original = "jpeg-original-bytes".getBytes(StandardCharsets.UTF_8);
        File dir = tmpDir();
        localJpg(dir, "a.jpg", original);
        File local = new File(dir, "a.jpg");
        String sha = MetaV2.sha256Of(local);
        MetaV2 built = MetaSidecarBuilder.buildForUpload(local, sha, original.length, 1700000000000L,
                null, "native", "1.3.0", 1700000001000L);
        assertNotNull(built);
        byte[] existing = built.format().getBytes(StandardCharsets.UTF_8);
        String origPath = ROOT + "/a.jpg";
        String sidecarPath = RemoteMeta.metaPathFor(ROOT, origPath);
        try (MiniDav dav = new MiniDav()) {
            dav.files.put(origPath, original);
            dav.files.put(sidecarPath, existing);
            // Only the sidecar's PROPFIND omits content-length: propfindSize(sidecar)=0 while
            // the original's size stays known and the SHA gate can proceed.
            dav.omitLengthPaths.add(sidecarPath);
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                assertEquals(0L, client.propfindSize(sidecarPath));
                assertTrue(client.propfindSize(origPath) > 0L);
                EventCollector events = new EventCollector();
                MetaBackfill bf = new MetaBackfill(client, ROOT, new File(dir, "state-valid.json"), dir,
                        new MetaBackfill.Settings(), rel -> "a.jpg".equals(rel) ? local : null, events);
                bf.planner().addPending("a.jpg", sha, original.length, 1L);
                MetaBackfillPlanner.RunResult run = bf.runPass(null);
                assertEquals(0, run.puts);
                assertTrue("no PUT at all: " + dav.putCounts, dav.putCounts.isEmpty());
                assertArrayEquals("existing sidecar bytes must stay unchanged", existing,
                        dav.files.get(sidecarPath));
                assertEquals(1, run.outcomes.size());
                assertEquals("idempotent", run.outcomes.get(0).action);
                assertTrue(events.events.toString(),
                        events.events.contains("meta_write_skipped|a.jpg|null|existing_complete"));
            } finally {
                client.close();
            }
        }
    }

    @Test public void backfillPropfindZeroEmptyAndOversizeSidecarsAreInvalidNoPut() throws Exception {
        byte[][] cases = {new byte[0], new byte[MetaV2.MAX_BYTES + 1]};
        for (int i = 0; i < cases.length; i++) {
            byte[] existing = cases[i];
            if (existing.length > 0) Arrays.fill(existing, (byte) 'x');
            String name = i == 0 ? "empty.jpg" : "big.jpg";
            String rel = name;
            byte[] original = ("jpeg-" + name).getBytes(StandardCharsets.UTF_8);
            File dir = tmpDir();
            localJpg(dir, name, original);
            File local = new File(dir, name);
            String sha = MetaV2.sha256Of(local);
            String origPath = ROOT + "/" + rel;
            String sidecarPath = RemoteMeta.metaPathFor(ROOT, origPath);
            try (MiniDav dav = new MiniDav()) {
                dav.files.put(origPath, original);
                dav.files.put(sidecarPath, existing);
                dav.omitLengthPaths.add(sidecarPath);
                WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
                try {
                    assertEquals(0L, client.propfindSize(sidecarPath));
                    EventCollector events = new EventCollector();
                    MetaBackfill bf = new MetaBackfill(client, ROOT,
                            new File(dir, "state-" + name + ".json"), dir,
                            new MetaBackfill.Settings(),
                            r -> rel.equals(r) ? local : null, events);
                    bf.planner().addPending(rel, sha, original.length, 1L);
                    MetaBackfillPlanner.RunResult run = bf.runPass(null);
                    assertEquals("case " + name + ": " + dav.putCounts, 0, run.puts);
                    assertTrue("case " + name + " PUTs: " + dav.putCounts, dav.putCounts.isEmpty());
                    assertArrayEquals("case " + name + " existing bytes unchanged", existing,
                            dav.files.get(sidecarPath));
                    assertEquals("case " + name, 1, run.outcomes.size());
                    assertEquals("case " + name, "invalid", run.outcomes.get(0).action);
                    assertEquals("case " + name, "invalid_size", run.outcomes.get(0).reason);
                    assertEquals("case " + name, "invalid_size", bf.state().failed.get(rel));
                    assertEquals("case " + name + " pending kept", 1,
                            bf.state().pendingMetaWrites.size());
                    assertEquals("case " + name, rel, bf.state().pendingMetaWrites.get(0).rel);
                    assertTrue("case " + name + " events=" + events.events,
                            events.events.contains("meta_invalid|" + rel + "|null|invalid_size"));
                } finally {
                    client.close();
                }
            }
        }
    }

    @Test public void ensureForUploadPutsOnceAndRetriesWithBackoff() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                MetaV2 m = meta(3L, SHA);
                final long[] slept = {0};
                MetaSidecar.EnsureResult ok = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/a.jpg",
                        m, tmp, true, ms -> { slept[0] += ms; return true; },
                        new long[]{1000L, 5000L, 15000L}, System::currentTimeMillis);
                assertTrue(String.valueOf(ok.reason) + " methods=" + dav.methods + " files=" + dav.files.keySet()
                        + " puts=" + dav.putCounts, ok.ok);
                assertEquals(0L, slept[0]);
                String sidecarPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/a.jpg");
                assertEquals(1, dav.putCounts.get(sidecarPath).intValue());
                assertTrue(new String(dav.files.get(sidecarPath), StandardCharsets.UTF_8).contains(SHA));

                // Spec 7.1/4.7.7: an existing v2 with the same binding is idempotent (0 PUT) and its
                // absolute taken fields are preserved even when the freshly built meta differs.
                MetaV2 freshWithTaken = meta(3L, SHA);
                freshWithTaken.takenMs = 1714538096000L;
                freshWithTaken.takenSource = "exif";
                freshWithTaken.takenLocal = "2024-05-01 12:34:56";
                freshWithTaken.tzOffsetMinutes = 480;
                MetaSidecar.EnsureResult idem = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/a.jpg",
                        freshWithTaken, tmp, true, ms -> { slept[0] += ms; return true; },
                        new long[]{1000L, 5000L, 15000L}, System::currentTimeMillis);
                assertTrue(idem.ok);
                assertEquals("existing", idem.reason);
                assertEquals(1, dav.putCounts.get(sidecarPath).intValue());
                assertFalse(new String(dav.files.get(sidecarPath), StandardCharsets.UTF_8).contains("takenMs"));

                // one failed PUT then success: retries with the 1s/5s/15s policy
                dav.files.remove(sidecarPath);
                dav.failNextPuts = 1;
                MetaSidecar.EnsureResult retried = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/a.jpg",
                        m, tmp, true, ms -> { slept[0] += ms; return true; },
                        new long[]{1000L, 5000L, 15000L}, System::currentTimeMillis);
                assertTrue(retried.ok);
                assertEquals(1000L, slept[0]);
                assertEquals(2, dav.putCounts.get(sidecarPath).intValue());

                // all attempts fail -> pending, reason http_500
                dav.putStatus = 500;
                MetaSidecar.EnsureResult failed = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/b.jpg",
                        m, tmp, true, ms -> true, new long[]{1L, 1L, 1L}, System::currentTimeMillis);
                assertFalse(failed.ok);
                assertTrue(failed.pending);
                assertEquals("http_500", failed.reason);

                // MKCOL 405 must not block PUT (OpenList fallback)
                dav.putStatus = 201;
                dav.mkcolStatus = 405;
                MetaSidecar.EnsureResult mkcol = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/c.jpg",
                        m, tmp, true, ms -> true, new long[]{1L, 1L, 1L}, System::currentTimeMillis);
                assertTrue(String.valueOf(mkcol.reason), mkcol.ok);

                // unverified bytes: never PUT; an existing bound sidecar is accepted
                MetaSidecar.EnsureResult unverified = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/a.jpg",
                        m, tmp, false, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertTrue(unverified.ok);
                assertEquals("existing", unverified.reason);
                MetaSidecar.EnsureResult unverifiedNew = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/d.jpg",
                        m, tmp, false, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertFalse(unverifiedNew.ok);
                assertTrue(unverifiedNew.pending);
                assertEquals("bytes_not_verified", unverifiedNew.reason);
                assertFalse(dav.files.containsKey(RemoteMeta.metaPathFor(ROOT, ROOT + "/d.jpg")));
            } finally {
                client.close();
            }
        }
    }

    @Test public void ensureForUploadUpgradesExistingV1WithBaseline() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                String sidecarPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/v1.jpg");
                String v1 = "{\"schema\":\"mgs-meta/1\",\"length\":3,\"sha256\":\"" + SHA + "\","
                        + "\"mtimeMs\":1704170096000,\"mtimeSource\":\"fs\","
                        + "\"takenMs\":1699000000000,\"takenSource\":\"exif\",\"tzOffsetMinutes\":480}";
                dav.files.put(sidecarPath, v1.getBytes(StandardCharsets.UTF_8));
                MetaV2 fresh = meta(3L, SHA);
                fresh.takenMs = 1714538096000L;
                fresh.takenSource = "filename";
                fresh.takenLocal = "2024-05-01 12:34:56";
                fresh.tzOffsetMinutes = 480;
                MetaSidecar.EnsureResult r = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/v1.jpg",
                        fresh, tmp, true, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertTrue(String.valueOf(r.reason), r.ok);
                assertEquals(1, dav.putCounts.get(sidecarPath).intValue());
                MetaV2.Envelope env = MetaV2.parse(dav.files.get(sidecarPath));
                assertTrue(env.ok());
                assertEquals("mgs-meta/2", env.meta.schema);
                assertEquals("mgs-meta/1", env.meta.previousSchema);
                assertEquals(1699000000000L, env.meta.takenMs);
                assertEquals("exif", env.meta.takenSource);
                assertEquals("2023-11-03 16:26:40", env.meta.takenLocal);
                assertEquals(Integer.valueOf(480), env.meta.tzOffsetMinutes);
                assertEquals(1704170096000L, env.meta.mtimeMs);
            } finally {
                client.close();
            }
        }
    }

    @Test public void trustedHashAndStateSupportUploadPendingWrites() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            dav.files.put(ROOT + "/DCIM/Camera/a.jpg", new byte[]{1, 2, 3});
            String hashPath = RemoteHashes.hashPathFor(ROOT, ROOT + "/DCIM/Camera/a.jpg");
            // trust-state sidecar (mgs-hash/2 with chunk evidence): hashes.readOrNull returns entries only for this form
            dav.files.put(hashPath, RemoteHashes.formatChunked(SHA, 3L, SHA, 1L, SHA, 1L)
                    .getBytes(StandardCharsets.UTF_8));
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File stateFile = new File(tmpDir(), "metadata_v2_state.json");
                MetaV2Support support = new MetaV2Support(client, ROOT, stateFile, tmpDir(), "targetA");
                MetaV2Support.ReadResult r = support.read(ROOT + "/DCIM/Camera/a.jpg");
                assertEquals("missing", r.status);
                support.recordPending("DCIM/Camera/a.jpg", SHA, 3L);
                assertTrue(stateFile.isFile());
                support.recordPending("DCIM/Camera/a.jpg", SHA, 3L);
                String stateText = new String(java.nio.file.Files.readAllBytes(stateFile.toPath()),
                        StandardCharsets.UTF_8);
                assertTrue("state=" + stateText, stateText.contains("pendingMetaWrites"));
                assertTrue(stateText.contains(SHA));
                assertEquals(1, support.state().pendingMetaWrites.size());
                support.clearPending("DCIM/Camera/a.jpg");
                assertEquals(0, support.state().pendingMetaWrites.size());
                // trusted hash sidecar is readable and length-checked. The WebDAV Io's get() target
                // must not pre-exist on Windows (get renames into dest), so callers pass a fresh path.
                final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
                RemoteHashes hashes = new RemoteHashes(ROOT, new RemoteHashes.Io() {
                    @Override public byte[] read(String remotePath) {
                        reads.incrementAndGet();
                        assertEquals(hashPath, remotePath);
                        return RemoteHashes.formatChunked(SHA, 3L, SHA, 1L, SHA, 1L)
                                .getBytes(StandardCharsets.UTF_8);
                    }
                    @Override public void write(String remotePath, byte[] body) { }
                    @Override public boolean delete(String remotePath) { return false; }
                });
                RemoteHashes.Entry e = hashes.readOrNull(ROOT + "/DCIM/Camera/a.jpg");
                assertEquals(1, reads.get());
                assertNotNull(e);
                assertEquals(SHA, e.sha256);
                assertEquals(3L, e.length);
                assertTrue(e.hasChunks());
                // the WebDAV file primitives the adapter uses fetch the exact sidecar bytes
                File fetched = new File(tmpDir(), "fetched-" + System.nanoTime() + ".sha256");
                client.get(hashPath, fetched);
                assertArrayEquals(dav.files.get(hashPath),
                        java.nio.file.Files.readAllBytes(fetched.toPath()));
                // the backfill-style local digest store round-trips
                File digestTmp = tmpDir();
                MetaV2Support.recordLocalDigest(digestTmp, "targetA", ROOT + "/DCIM/Camera/a.jpg",
                        SHA, SHA, 3L);
                String[] d = MetaV2Support.readLocalDigest(digestTmp, "targetA", ROOT + "/DCIM/Camera/a.jpg");
                assertNotNull(d);
                assertEquals(SHA, d[0]);
                assertEquals("3", d[1]);
                assertNull(MetaV2Support.readLocalDigest(digestTmp, "targetB", ROOT + "/DCIM/Camera/a.jpg"));
            } finally {
                client.close();
            }
        }
    }

    @Test public void uploadConflictDoesNotOverwriteExistingSidecar() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                String otherSha = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
                // Existing valid v2 bound to a different sha at the same length: conflict, 0 PUT.
                String v2Path = RemoteMeta.metaPathFor(ROOT, ROOT + "/c1.jpg");
                byte[] v2Bytes = meta(3L, otherSha).format().getBytes(StandardCharsets.UTF_8);
                dav.files.put(v2Path, v2Bytes);
                MetaSidecar.EnsureResult c1 = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/c1.jpg",
                        meta(3L, SHA), tmp, true, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertFalse(c1.ok);
                assertTrue("conflict flag", c1.conflict);
                assertFalse("conflict must not be queued as pending", c1.pending);
                assertEquals("mismatch_sha256", c1.reason);
                assertEquals("v2", c1.sidecarSchema);
                assertArrayEquals(v2Bytes, dav.files.get(v2Path));
                assertNull(dav.putCounts.get(v2Path));

                // Existing v1 with a different length: conflict, 0 PUT, v1 bytes untouched.
                String v1Path = RemoteMeta.metaPathFor(ROOT, ROOT + "/c2.jpg");
                byte[] v1Bytes = ("{\"schema\":\"mgs-meta/1\",\"length\":7,\"sha256\":\"" + otherSha
                        + "\"}").getBytes(StandardCharsets.UTF_8);
                dav.files.put(v1Path, v1Bytes);
                MetaSidecar.EnsureResult c2 = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/c2.jpg",
                        meta(3L, SHA), tmp, true, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertFalse(c2.ok);
                assertTrue(c2.conflict);
                assertEquals("mismatch_length", c2.reason);
                assertEquals("v1", c2.sidecarSchema);
                assertArrayEquals(v1Bytes, dav.files.get(v1Path));
                assertNull(dav.putCounts.get(v1Path));

                // Existing unreadable sidecar: never overwritten; fail soft and keep pending so the
                // metadata is retried by backfill rather than lost.
                String badPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/c3.jpg");
                byte[] badBytes = "{not json".getBytes(StandardCharsets.UTF_8);
                dav.files.put(badPath, badBytes);
                MetaSidecar.EnsureResult c3 = MetaSidecar.ensureForUpload(client, ROOT, ROOT + "/c3.jpg",
                        meta(3L, SHA), tmp, true, ms -> true, new long[]{1L}, System::currentTimeMillis);
                assertFalse(c3.ok);
                assertFalse(c3.conflict);
                assertTrue(c3.pending);
                assertEquals("invalid", c3.reason);
                assertArrayEquals(badBytes, dav.files.get(badPath));
                assertNull(dav.putCounts.get(badPath));
            } finally {
                client.close();
            }
        }
    }

    @Test public void ensureForUploadNeverOverwritesEmptyOversizeOrUnreadableExisting() throws Exception {
        try (MiniDav dav = new MiniDav()) {
            WebDavClient client = new WebDavClient(dav.mount(), "user", "pass");
            try {
                File tmp = tmpDir();
                String emptyPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/e.jpg");
                dav.files.put(emptyPath, new byte[0]);
                dav.omitLengthPaths.add(emptyPath);
                // PROPFIND 0 (length omitted) + GET empty -> invalid_size, 0 PUT, pending kept.
                MetaSidecar.EnsureResult empty = MetaSidecar.ensureForUpload(client, ROOT,
                        ROOT + "/e.jpg", meta(3L, SHA), tmp, true, ms -> true,
                        new long[]{1L, 1L, 1L}, System::currentTimeMillis);
                assertFalse(empty.ok);
                assertTrue(empty.pending);
                assertEquals("invalid", empty.reason);
                assertNull(dav.putCounts.get(emptyPath));
                assertEquals(0, dav.files.get(emptyPath).length);

                String bigPath = RemoteMeta.metaPathFor(ROOT, ROOT + "/big.jpg");
                byte[] big = new byte[MetaV2.MAX_BYTES + 1];
                Arrays.fill(big, (byte) 'z');
                dav.files.put(bigPath, big);
                MetaSidecar.EnsureResult oversized = MetaSidecar.ensureForUpload(client, ROOT,
                        ROOT + "/big.jpg", meta(3L, SHA), tmp, true, ms -> true,
                        new long[]{1L, 1L, 1L}, System::currentTimeMillis);
                assertFalse(oversized.ok);
                assertTrue(oversized.pending);
                assertEquals("invalid", oversized.reason);
                assertNull(dav.putCounts.get(bigPath));
                assertArrayEquals(big, dav.files.get(bigPath));

                String unreadablePath = RemoteMeta.metaPathFor(ROOT, ROOT + "/u.jpg");
                byte[] valid = meta(3L, SHA).format().getBytes(StandardCharsets.UTF_8);
                dav.files.put(unreadablePath, valid);
                dav.omitLengthPaths.add(unreadablePath);
                dav.getStatus = 500;
                MetaSidecar.EnsureResult unreadable = MetaSidecar.ensureForUpload(client, ROOT,
                        ROOT + "/u.jpg", meta(3L, SHA), tmp, true, ms -> true,
                        new long[]{1L, 1L, 1L}, System::currentTimeMillis);
                assertFalse(unreadable.ok);
                assertTrue(unreadable.pending);
                assertEquals("http_500", unreadable.reason);
                assertNull(dav.putCounts.get(unreadablePath));
                assertArrayEquals(valid, dav.files.get(unreadablePath));
            } finally {
                client.close();
            }
        }
    }

    @Test public void downloadHonorsSidecarBindingAndSwitchBeforeUsingTime() throws Exception {
        for (String mode : new String[]{"valid", "wrongHash", "wrongLength", "disabled", "missing"}) {
            try (MiniDav dav = new MiniDav()) {
                boolean enabled = !"disabled".equals(mode);
                Config config = Config.from(new com.tongluosao.gallerysync.testing.FakeSharedPreferences()
                        .put("replace_mode", "replace").put("base_url", dav.mount())
                        .put("username", "user").put("password", "pass").put("remote_root", ROOT)
                        .put("meta_enabled", true).put("meta_restore_enabled", enabled));
                File dir = tmpDir();
                File raw = new File(dir, "download.part");
                File dest = new File(dir, "sample.jpg"); // no date in file name or EXIF
                java.nio.file.Files.write(raw.toPath(), new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 217});
                long before = 1640000000000L;
                assertTrue(raw.setLastModified(before));
                String digest = MetaV2.sha256Of(raw);
                String remote = ROOT + "/sample.jpg";
                MetaV2 sidecar = meta(raw.length(), "wrongHash".equals(mode) ? SHA : digest);
                if ("wrongLength".equals(mode)) sidecar.length++;
                boolean missing = "missing".equals(mode);
                if (!missing) {
                    dav.files.put(RemoteMeta.metaPathFor(ROOT, remote),
                            sidecar.format().getBytes(StandardCharsets.UTF_8));
                }
                DownloadQueue queue = new DownloadQueue(config, null, dir);
                DownloadQueue.Pending pending = new DownloadQueue.Pending(remote, "sample.jpg",
                        raw.length(), OriginalStore.targetKey(config), dest.getAbsolutePath());
                DownloadQueue.MetaOutput result = queue.planMetaRestore(pending, config, dest, raw, digest);
                boolean valid = "valid".equals(mode);
                assertEquals(mode, valid ? "ok" : !enabled || missing ? "missing" : "stale", result.status);
                assertEquals(mode, valid ? sidecar.mtimeMs : before, raw.lastModified());
                assertEquals(mode, valid ? sidecar.mtimeMs : 0L, result.time.mtimeMs);
                assertEquals(mode, !enabled ? 0 : missing ? 1 : 2, dav.methods.size());
            }
        }
    }
}
