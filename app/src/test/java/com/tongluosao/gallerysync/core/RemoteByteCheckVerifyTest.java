package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link RemoteByteCheck#verify} 的端到端测试：用一个手写 HTTP 假服务器回 206 分段，
 * 覆盖"整份回读 / 头尾抽样 / 截短 / 假成功 / 长度先决"五类判定。
 */
public class RemoteByteCheckVerifyTest {

    private File local;

    @Before
    public void setUp() throws Exception {
        local = File.createTempFile("remote-byte-check-", ".bin");
    }

    @After
    public void tearDown() {
        if (local != null) {
            local.delete();
        }
    }

    private void writeLocal(byte[] bytes) throws IOException {
        Files.write(local.toPath(), bytes);
    }

    @Test(timeout = 15_000L)
    public void smallFileWithIdenticalBytesVerifies() throws Exception {
        byte[] source = "hello dav!".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        try (RangeServer server = new RangeServer(1, range -> Response.slice(source, range))) {
            WebDavClient client = server.client();
            try {
                assertTrue(RemoteByteCheck.verify(client, "a.bin", local, source.length, null));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void smallFileWithOneCorruptedByteFails() throws Exception {
        byte[] source = "hello dav!".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        byte[] corrupted = source.clone();
        corrupted[4] ^= 0x01;
        try (RangeServer server = new RangeServer(1, range -> Response.slice(corrupted, range))) {
            WebDavClient client = server.client();
            try {
                assertFalse(RemoteByteCheck.verify(client, "a.bin", local, source.length, null));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void wrongExpectedSha256FailsWithoutAskingTwice() throws Exception {
        byte[] source = "hello dav!".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        String bogus = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        try (RangeServer server = new RangeServer(1, range -> Response.slice(source, range))) {
            WebDavClient client = server.client();
            try {
                assertFalse(RemoteByteCheck.verify(client, "a.bin", local, source.length, bogus));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void truncatedRemoteBodyFails() throws Exception {
        byte[] source = "0123456789".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        try (RangeServer server = new RangeServer(1, range -> {
            Response response = new Response();
            response.body = Arrays.copyOf(source, 9);
            response.contentRange = "bytes 0-8/10";
            response.contentLength = 9L;
            return response;
        })) {
            WebDavClient client = server.client();
            try {
                // 206 + Content-Range 自洽，但少了一个字节：读到 9 字节即判失败
                assertFalse(RemoteByteCheck.verify(client, "a.bin", local, 10L, null));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void contentLengthThatDisagreesWithContentRangeThrows() throws Exception {
        byte[] source = "0123456789".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        try (RangeServer server = new RangeServer(1, range -> {
            Response response = new Response();
            response.body = source;
            response.contentRange = "bytes 0-9/10";
            response.contentLength = 9L; // 与 Content-Range 的 10 字节不一致
            return response;
        })) {
            WebDavClient client = server.client();
            try {
                RemoteByteCheck.verify(client, "a.bin", local, 10L, null);
                fail("a lying Content-Length must not be accepted");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("invalid range response"));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void nonPartialResponseThrows() throws Exception {
        byte[] source = "0123456789".getBytes(StandardCharsets.US_ASCII);
        writeLocal(source);
        try (RangeServer server = new RangeServer(1, range -> {
            Response response = new Response();
            response.code = 200;
            response.body = source;
            response.contentLength = source.length;
            return response;
        })) {
            WebDavClient client = server.client();
            try {
                RemoteByteCheck.verify(client, "a.bin", local, 10L, null);
                fail("200 instead of 206 must be rejected");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("code=200"));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 20_000L)
    public void largeFileSamplesHeadAndTailOnly() throws Exception {
        byte[] source = new byte[(int) (400L * 1024L)];
        for (int i = 0; i < source.length; i++) {
            source[i] = (byte) (i * 31);
        }
        writeLocal(source);
        try (RangeServer server = new RangeServer(2, range -> Response.slice(source, range))) {
            WebDavClient client = server.client();
            try {
                assertTrue(RemoteByteCheck.verify(client, "big.bin", local, source.length, null));
            } finally {
                client.close();
            }
            server.assertServed();
            assertEquals(Arrays.asList("bytes=0-102399", "bytes=307200-409599"), server.ranges);
        }
    }

    @Test(timeout = 20_000L)
    public void corruptedTailSampleIsCaught() throws Exception {
        byte[] source = new byte[(int) (400L * 1024L)];
        writeLocal(source);
        try (RangeServer server = new RangeServer(2, range -> {
            Response response = Response.slice(source, range);
            if (range.startsWith("bytes=307200-")) {
                response.body[response.body.length - 1] ^= 0x01;
            }
            return response;
        })) {
            WebDavClient client = server.client();
            try {
                assertFalse(RemoteByteCheck.verify(client, "big.bin", local, source.length, null));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 20_000L)
    public void corruptedHeadSampleIsCaughtBeforeTheTailRequest() throws Exception {
        byte[] source = new byte[(int) (400L * 1024L)];
        writeLocal(source);
        try (RangeServer server = new RangeServer(1, range -> {
            Response response = Response.slice(source, range);
            response.body[0] ^= 0x01;
            return response;
        })) {
            WebDavClient client = server.client();
            try {
                assertFalse(RemoteByteCheck.verify(client, "big.bin", local, source.length, null));
            } finally {
                client.close();
            }
            server.assertServed();
        }
    }

    @Test(timeout = 15_000L)
    public void localLengthMismatchReturnsFalseWithoutTouchingTheNetwork() throws Exception {
        writeLocal(new byte[5]);
        // 端口 9 上没有服务：一旦真的去连就会抛 IOException 而不是返回 false
        WebDavClient client = new WebDavClient("http://127.0.0.1:9", null, null);
        try {
            assertFalse(RemoteByteCheck.verify(client, "a.bin", local, 10L, null));
        } finally {
            client.close();
        }
    }

    @Test(timeout = 15000L)
    public void completeReadRejectsEmptyShortOrChangedMiddleAndBypassesOldLinks() throws Exception {
        byte[] original = new byte[600000];
        new java.util.Random(7).nextBytes(original);
        String sha = OriginalStore.sha256(original);
        for (int mode = 0; mode < 5; mode++) {
            Response response = new Response();
            response.code = 200;
            response.body = Arrays.copyOf(original, mode == 1 ? 0 : mode == 2 ? 599999 : original.length);
            response.contentLength = response.body.length;
            if (mode == 3) response.body[300000] ^= 1;
            if (mode == 4) {
                response.code = 206;
                response.contentRange = "bytes 0-599999/600001";
            }
            // The client rejects invalid headers before reading the body. Avoid racing
            // that deliberate close with a large write from the test server.
            if (mode == 2 || mode == 4) response.body = new byte[0];
            try (RangeServer server = new RangeServer(1, range -> response)) {
                WebDavClient client = server.client();
                String url = "http://127.0.0.1:" + server.server.getLocalPort() + "/dav/a.bin";
                WebDavClient.cacheDirectUrl(url, "http://127.0.0.1:9/previous");
                try {
                    assertEquals(mode == 0, RemoteByteCheck.verifyComplete(client, "a.bin", original.length, sha));
                    server.assertServed();
                    assertEquals(Collections.singletonList(null), server.ranges);
                } finally {
                    WebDavClient.invalidateDirectUrl(url);
                    client.close();
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private interface Handler {
        Response handle(String range) throws Exception;
    }

    private static final class Response {
        int code = 206;
        String contentRange;
        byte[] body = new byte[0];
        long contentLength = -1L;

        static Response slice(byte[] source, String range) {
            long[] bounds = parse(range);
            int start = (int) bounds[0];
            int end = (int) bounds[1];
            Response response = new Response();
            response.contentRange = "bytes " + start + "-" + end + "/" + source.length;
            response.body = Arrays.copyOfRange(source, start, end + 1);
            response.contentLength = response.body.length;
            return response;
        }

        private static long[] parse(String range) {
            String[] parts = range.substring("bytes=".length()).split("-");
            return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
        }
    }

    private static final class RangeServer implements AutoCloseable {
        private final ServerSocket server;
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread worker;
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());

        RangeServer(int connections, Handler handler) throws IOException {
            server = new ServerSocket(0);
            worker = new Thread(() -> {
                try {
                    for (int i = 0; i < connections; i++) {
                        try (Socket socket = server.accept()) {
                            String range = readHeader(socket, "Range");
                            ranges.add(range);
                            write(socket.getOutputStream(), handler.handle(range));
                        }
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            worker.setDaemon(true);
            worker.start();
        }

        WebDavClient client() {
            return new WebDavClient("http://127.0.0.1:" + server.getLocalPort() + "/dav",
                    null, null);
        }

        void assertServed() throws Exception {
            worker.join(5_000L);
            assertFalse("fake HTTP server was left waiting", worker.isAlive());
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }

        private static String readHeader(Socket socket, String wanted) throws Exception {
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String line;
            String value = null;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).equalsIgnoreCase(wanted)) {
                    value = line.substring(colon + 1).trim();
                }
            }
            return value;
        }

        private static void write(OutputStream output, Response response) throws Exception {
            String reason = response.code == 206 ? "Partial Content" : "OK";
            StringBuilder head = new StringBuilder("HTTP/1.1 " + response.code + " " + reason + "\r\n");
            if (response.contentRange != null) {
                head.append("Content-Range: ").append(response.contentRange).append("\r\n");
            }
            long length = response.contentLength >= 0 ? response.contentLength : response.body.length;
            head.append("Content-Length: ").append(length).append("\r\n");
            head.append("Connection: close\r\n\r\n");
            output.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            output.write(response.body);
            output.flush();
        }
    }
}
