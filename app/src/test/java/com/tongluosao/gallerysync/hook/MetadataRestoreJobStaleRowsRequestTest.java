package com.tongluosao.gallerysync.hook;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Self-contained request fixtures. These tests never read a device export. */
public class MetadataRestoreJobStaleRowsRequestTest {
    private static final String SHA1 = "1".repeat(40);
    private static final String TARGET = "2".repeat(64);

    private static File request(String evidence) throws Exception {
        File request = File.createTempFile("gallerysync-stale-rows-", ".json");
        request.deleteOnExit();
        String item = "{\"mode\":\"stale_rows\",\"row\":\"2\",\"sha1\":\"" + SHA1
                + "\",\"length\":1024," + evidence + "}";
        String body = "{\"jobId\":\"fixture\",\"target\":\"" + TARGET + "\",\"items\":[" + item + "]}";
        Files.write(request.toPath(), body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test
    public void classOneUsesAnExistingBaseRow() throws Exception {
        invokeParseRequest(request("\"baseRow\":\"1\",\"baseSha1\":\"" + SHA1 + "\""));
    }

    @Test
    public void classTwoHasAnOutdatedRecordedSize() throws Exception {
        invokeParseRequest(request("\"diskLength\":2048"));
    }

    @Test
    public void classThreeDuplicateItemPassesParseValidation() throws Exception {
        invokeParseRequest(request("\"diskLength\":1024"));
    }

    @Test
    public void rejectsTwoKindsOfEvidenceForOneRow() throws Exception {
        File ambiguous = request("\"baseRow\":\"1\",\"diskLength\":2048");
        java.io.IOException failure = org.junit.Assert.assertThrows(java.io.IOException.class,
                () -> invokeParseRequest(ambiguous));
        assertEquals("invalid_item_mode", failure.getMessage());
    }

    /** 调用生产代码的 private static parseRequest(File)，任何异常都算校验失败。 */
    private static void invokeParseRequest(File request) throws Exception {
        Method parse = MetadataRestoreJob.class.getDeclaredMethod("parseRequest", File.class);
        parse.setAccessible(true);
        try {
            parse.invoke(null, request);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        }
    }
}
