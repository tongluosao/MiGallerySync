package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 复核时限与"旁车只在字节被回读之后才写"的门槛。 */
public class UploadVerifyPolicyTest {

    @Test
    public void deadlineIsInclusiveOfExactlyThirtySeconds() {
        assertFalse(UploadVerifyPolicy.deadlineExceeded(0L));
        assertFalse(UploadVerifyPolicy.deadlineExceeded(29_999L));
        assertFalse(UploadVerifyPolicy.deadlineExceeded(30_000L));
    }

    @Test
    public void oneMillisecondPastTheDeadlineIsExceeded() {
        assertTrue(UploadVerifyPolicy.deadlineExceeded(30_001L));
        assertTrue(UploadVerifyPolicy.deadlineExceeded(Long.MAX_VALUE));
    }

    @Test
    public void negativeElapsedIsTreatedAsZero() {
        assertFalse(UploadVerifyPolicy.deadlineExceeded(-1L));
        assertFalse(UploadVerifyPolicy.deadlineExceeded(Long.MIN_VALUE));
    }

    @Test
    public void remoteHashMayOnlyBeWrittenForVerifiedBytes() {
        assertTrue(UploadVerifyPolicy.mayWriteRemoteHash(true));
        assertFalse(UploadVerifyPolicy.mayWriteRemoteHash(false));
    }
}
