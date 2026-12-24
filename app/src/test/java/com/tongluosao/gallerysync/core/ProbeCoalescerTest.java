package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.util.concurrent.FutureTask;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

/**
 * {@link ProbeCoalescer}：同目录的并发探测合并。
 *
 * <p>现场背景（平板 824d7c6a）：一次备份上千项基本都在同一两个目录里，而每一项都各自
 * 排队等一次 PROPFIND —— 探测池那一路线程一直有活干，答的却是同一个答案。合并之后
 * 排队里排的是目录，不再是项。
 *
 * <p>这里刻意用真的 {@link FutureTask}（不 mock）：被取消/已完成的任务**不能再复用**
 * 是这张表最容易写错的地方，而它的后果是"拿到 CancellationException → 判成问不出来 →
 * 这一项零字节 fail-closed 白等一档"。
 */
public class ProbeCoalescerTest {
    @Test public void followersUseTheirOwnFilenameAndNeverInheritADirectProbe() throws Exception {
        ProbeCoalescer probes = new ProbeCoalescer();
        FutureTask<RemoteStat> job = new FutureTask<>(RemoteStat::absent);
        probes.register("dcim", job);
        FutureTask<RemoteStat> follower = probes.existing("dcim");
        assertSame(job, follower);
        job.run();
        java.util.Map<String, Long> sizes = new java.util.HashMap<>();
        sizes.put("full.jpg", 4200L);
        sizes.put("empty.jpg", 0L);
        assertEquals(4200L, ProbeCoalescer.resolve(false, follower.get(), sizes, "full.jpg").size);
        assertEquals(0L, ProbeCoalescer.resolve(false, follower.get(), sizes, "empty.jpg").size);
        assertNull(ProbeCoalescer.resolve(false, follower.get(), null, "full.jpg"));
        assertEquals(false, ProbeCoalescer.resolve(false, RemoteStat.present(7), sizes, "new.jpg").present);
    }


    private static FutureTask<RemoteStat> probe(long size) {
        return new FutureTask<>(() -> RemoteStat.present(size));
    }

    @Test
    public void sameDirReusesTheRunningProbe() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        FutureTask<RemoteStat> first = probe(1L);
        coalescer.register("/photos/2026-12", first);
        assertSame(first, coalescer.existing("/photos/2026-12"));
        assertEquals(1, coalescer.size());
    }

    @Test
    public void differentDirsGetTheirOwnProbe() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        FutureTask<RemoteStat> a = probe(1L);
        FutureTask<RemoteStat> b = probe(2L);
        coalescer.register("/photos/2026-11", a);
        coalescer.register("/photos/2026-12", b);
        assertSame(a, coalescer.existing("/photos/2026-11"));
        assertSame(b, coalescer.existing("/photos/2026-12"));
        assertEquals(2, coalescer.size());
    }

    @Test
    public void unknownDirAndNullAreSafe() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        assertNull(coalescer.existing(null));
        assertNull(coalescer.existing("/nope"));
        coalescer.register(null, probe(1L));
        assertEquals(0, coalescer.size());
    }

    @Test
    public void finishOnlyRemovesTheSameTask() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        FutureTask<RemoteStat> first = probe(1L);
        coalescer.register("/dir", first);
        // 别人（新一代或下一个调用者）已经换了一次新的探测：旧任务收工时不许把它删掉
        FutureTask<RemoteStat> second = probe(2L);
        coalescer.register("/dir", second);
        coalescer.finish("/dir", first);
        assertNotNull(coalescer.existing("/dir"));
        assertSame(second, coalescer.existing("/dir"));
        coalescer.finish("/dir", second);
        assertNull(coalescer.existing("/dir"));
        assertEquals(0, coalescer.size());
    }

    /** 已经跑完的任务不能再复用：它的结果只属于当时那几个等待者 */
    @Test
    public void completedProbeIsNotReused() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        FutureTask<RemoteStat> task = probe(1L);
        coalescer.register("/dir", task);
        task.run();
        assertNull(coalescer.existing("/dir"));
        assertEquals(0, coalescer.size());
    }

    /** 被取消的任务更不能复用（复用 = 后来者立刻拿到 CancellationException） */
    @Test
    public void cancelledProbeIsNotReused() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        FutureTask<RemoteStat> task = probe(1L);
        coalescer.register("/dir", task);
        task.cancel(true);
        assertNull(coalescer.existing("/dir"));
    }

    /** 同一目录换了一次新探测之后，登记的确实是新的那条（不是旧的那条） */
    @Test
    public void registerReplacesPreviousEntryForSameDir() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        coalescer.register("/dir", probe(1L));
        FutureTask<RemoteStat> newer = probe(2L);
        coalescer.register("/dir", newer);
        assertSame(newer, coalescer.existing("/dir"));
        assertEquals(1, coalescer.size());
    }

    @Test
    public void clearDropsEveryRegistration() {
        ProbeCoalescer coalescer = new ProbeCoalescer();
        coalescer.register("/a", probe(1L));
        coalescer.register("/b", probe(2L));
        coalescer.clear();
        assertEquals(0, coalescer.size());
        assertNull(coalescer.existing("/a"));
        assertNull(coalescer.existing("/b"));
        // 清空之后同一个目录还能重新登记（换代后新一代自己会再起探测）
        FutureTask<RemoteStat> fresh = probe(3L);
        coalescer.register("/a", fresh);
        assertSame(fresh, coalescer.existing("/a"));
        assertNotEquals(0, coalescer.size());
    }
}
