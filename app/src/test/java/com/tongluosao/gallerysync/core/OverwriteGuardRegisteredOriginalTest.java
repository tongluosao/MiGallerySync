package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link OverwriteGuard#isRegisteredOriginal} 的长度 / 摘要比对口径。 */
public class OverwriteGuardRegisteredOriginalTest {

    private static final String SHA_A = "0f343b0931126a20f133d67c2b018a3b"
            + "0f343b0931126a20f133d67c2b018a3b";

    @Test
    public void differentLengthIsNeverTheRegisteredOriginal() {
        assertFalse(OverwriteGuard.isRegisteredOriginal(100L, 200L, null, null));
        assertFalse(OverwriteGuard.isRegisteredOriginal(100L, 200L, SHA_A, SHA_A));
    }

    @Test
    public void sameLengthWithoutRecordedHashIsAccepted() {
        assertTrue(OverwriteGuard.isRegisteredOriginal(100L, 100L, null, null));
        assertTrue(OverwriteGuard.isRegisteredOriginal(100L, 100L, "", null));
    }

    @Test
    public void recordedHashRequiresALocalHash() {
        assertFalse(OverwriteGuard.isRegisteredOriginal(100L, 100L, SHA_A, null));
    }

    @Test
    public void recordedHashMustMatchIgnoringCase() {
        assertTrue(OverwriteGuard.isRegisteredOriginal(100L, 100L, SHA_A, SHA_A.toUpperCase()));
        assertTrue(OverwriteGuard.isRegisteredOriginal(100L, 100L, SHA_A.toUpperCase(), SHA_A));
    }

    @Test
    public void differentHashIsRejected() {
        String other = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        assertFalse(OverwriteGuard.isRegisteredOriginal(100L, 100L, SHA_A, other));
    }

    @Test
    public void emptyLocalHashIsNotTreatedAsMatching() {
        assertFalse(OverwriteGuard.isRegisteredOriginal(100L, 100L, SHA_A, ""));
    }
}
