package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class MediaSaveObserverTest {
    @Test public void settlesAfterLastSave() {
        assertEquals(12_000L, MediaSaveObserver.nextSync(10_000, 10_500, 0));
    }
    @Test public void burstCannotPostponeSyncForever() {
        assertEquals(15_000L, MediaSaveObserver.nextSync(10_000, 14_950, 0));
    }
    @Test public void callbacksFromPriorSyncAreRateLimited() {
        assertEquals(15_000L, MediaSaveObserver.nextSync(10_100, 10_200, 10_000));
    }
}
