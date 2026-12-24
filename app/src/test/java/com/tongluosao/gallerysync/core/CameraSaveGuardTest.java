package com.tongluosao.gallerysync.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class CameraSaveGuardTest {
    @Test public void cameraFoldersAndDcimCapturesOnly() {
        assertTrue(CameraSaveGuard.capture("/storage/emulated/0/DCIM/Camera/test.heic"));
        assertTrue(CameraSaveGuard.capture("DCIM/100MEDIA/IMG_123.jpg"));
        assertTrue(CameraSaveGuard.capture("DCIM/100MEDIA/VID_123.mp4"));
        assertTrue(CameraSaveGuard.capture("dcim/mvimg_123.jpg"));
        assertFalse(CameraSaveGuard.capture("Pictures/IMG_123.jpg"));
        assertFalse(CameraSaveGuard.capture("DCIM/CameraCache/photo.jpg"));
    }

    @Test public void everyWriteRestartsQuietPeriodEvenWithRestoredMtime() {
        assertEquals(15_000, CameraSaveGuard.delay(100_000,100_000,0,false));
        assertEquals(1, CameraSaveGuard.delay(114_999,100_000,0,false));
        assertEquals(0, CameraSaveGuard.delay(115_000,100_000,0,false));
        assertEquals(12_000, CameraSaveGuard.delay(115_000,100_000,112_000,false));
        assertEquals(12_000, CameraSaveGuard.delay(115_000,999_999,112_000,false));
    }

    @Test public void pendingStaysDeferredPastQuietPeriod() {
        assertEquals(5_000, CameraSaveGuard.delay(120_000,100_000,0,true));
        assertEquals(0, CameraSaveGuard.delay(120_000,100_000,0,false));
    }
}
