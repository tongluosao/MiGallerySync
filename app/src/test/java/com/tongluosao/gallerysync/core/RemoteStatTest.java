package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

/** {@link RemoteStat} 的三种来源与两条判定（跳过 / 探测命中）。 */
public class RemoteStatTest {

    @Test
    public void listingHitCarriesTheReportedSize() {
        Map<String, Long> sizes = new HashMap<>();
        sizes.put("a.jpg", 5L);
        RemoteStat stat = RemoteStat.of(sizes, "a.jpg");
        assertTrue(stat.present);
        assertEquals(5L, stat.size);
    }

    @Test
    public void listingMissMeansAbsent() {
        Map<String, Long> sizes = new HashMap<>();
        sizes.put("a.jpg", 5L);
        RemoteStat stat = RemoteStat.of(sizes, "b.jpg");
        assertFalse(stat.present);
        assertEquals(-1L, stat.size);
    }

    @Test
    public void nullListingMeansAbsent() {
        RemoteStat stat = RemoteStat.of(null, "a.jpg");
        assertFalse(stat.present);
        assertEquals(-1L, stat.size);
    }

    @Test
    public void objectProbeRejectsUnknownAndMissing() {
        assertEquals(false, RemoteStat.ofObjectProbe(-1L).present);
        assertEquals(false, RemoteStat.ofObjectProbe(-2L).present);
    }

    @Test
    public void objectProbeAcceptsZeroAndPositiveSizes() {
        assertEquals(true, RemoteStat.ofObjectProbe(0L).present);
        assertEquals(0L, RemoteStat.ofObjectProbe(0L).size);
        assertEquals(123L, RemoteStat.ofObjectProbe(123L).size);
    }

    @Test
    public void directProbeOnlyTreatsMinusOneAsAbsent() {
        assertFalse(RemoteStat.ofDirectProbe(-1L).present);
        assertTrue(RemoteStat.ofDirectProbe(-2L).present);
        assertTrue(RemoteStat.ofDirectProbe(0L).present);
        assertEquals(7L, RemoteStat.ofDirectProbe(7L).size);
    }

    @Test
    public void unknownSizeMatchesAnyLocalSize() {
        assertTrue(RemoteStat.present(-1L).matchesLocalSize(10L));
        assertTrue(RemoteStat.absent().matchesLocalSize(10L));
    }

    @Test
    public void knownSizeMustMatchExactly() {
        assertTrue(RemoteStat.present(10L).matchesLocalSize(10L));
        assertFalse(RemoteStat.present(10L).matchesLocalSize(11L));
        assertFalse(RemoteStat.present(0L).matchesLocalSize(11L));
    }

    @Test
    public void probeMatchRequiresPresenceAndSize() {
        assertTrue(RemoteStat.present(10L).existsForProbe(10L));
        assertFalse(RemoteStat.present(10L).existsForProbe(11L));
        assertFalse(RemoteStat.absent().existsForProbe(10L));
    }

    @Test
    public void probeMatchTreatsUnknownSizeAsOldBehaviour() {
        assertTrue(RemoteStat.present(-1L).existsForProbe(10L));
    }

    @Test
    public void probeMatchDoesNotSkipWhenSizeIsUnknownZero() {
        // 0 = "存在但长度问不出来"，跳过它等于把没验证过的东西记成备份完成
        assertFalse(RemoteStat.present(0L).existsForProbe(10L));
        assertTrue(RemoteStat.present(0L).existsForProbe(0L));
    }
}
