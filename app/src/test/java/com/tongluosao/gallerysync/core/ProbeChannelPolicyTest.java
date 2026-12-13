package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link ProbeChannelPolicy}：探测池的并发、排队、冷却与读超时。
 *
 * <p>钉的是平板 824d7c6a 现场那两条症状的物理原因：
 * <ul>
 *   <li>"单线程被一条慢 PROPFIND 长期占死"—— {@link #probeReadTimeoutIsBoundedWellBelowTheOldBudget()}；
 *   <li>"0ms 拒单刷队列（1,124 次 upload_probe_rejected）"——
 *       {@link #busyDelayIsNeverZero()} 与 {@link #busyDelayIsJitteredAcrossDirs()}。</li>
 * </ul>
 */
public class ProbeChannelPolicyTest {

    /** 修复前是 1 线程 + 队列 1 格：一条慢 PROPFIND 就把每一次探测都变成"被拒" */
    @Test
    public void poolHasRoomForMoreThanOneSlowProbe() {
        assertTrue(ProbeChannelPolicy.PROBE_THREADS >= 2);
        assertTrue(ProbeChannelPolicy.PROBE_QUEUE_CAPACITY >= ProbeChannelPolicy.PROBE_THREADS);
    }

    /** 冷却是"短"的：三五秒；太长会让通道恢复之后整队白白静默 */
    @Test
    public void cooldownStaysInTheFewSecondsWindow() {
        assertTrue(ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS >= 3_000L);
        assertTrue(ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS <= 5_000L);
        assertTrue(ProbeChannelPolicy.CHANNEL_COOLDOWN_MAX_MS <= 5_000L);
        assertTrue(ProbeChannelPolicy.CHANNEL_COOLDOWN_MAX_MS
                >= ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS);
    }

    @Test
    public void cooldownLadderStartsAtBaseAndIsCapped() {
        // 0 档 = 不冷却（通道没出过问题）
        assertEquals(0L, ProbeChannelPolicy.channelCooldownMs(0));
        assertEquals(0L, ProbeChannelPolicy.channelCooldownMs(-3));
        assertEquals(ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS,
                ProbeChannelPolicy.channelCooldownMs(1));
        // 第二档起就封顶：再怎么连挂也不需要等更久，冷却不是退避
        assertEquals(ProbeChannelPolicy.CHANNEL_COOLDOWN_MAX_MS,
                ProbeChannelPolicy.channelCooldownMs(2));
        assertEquals(ProbeChannelPolicy.CHANNEL_COOLDOWN_MAX_MS,
                ProbeChannelPolicy.channelCooldownMs(64));
    }

    @Test
    public void cooldownIsSlightlyAboveZeroEvenAtTheLargestStreak() {
        // 冷却绝不能退化成 0：那等于没有闸门
        for (int streak = 1; streak <= 64; streak++) {
            assertTrue("streak=" + streak,
                    ProbeChannelPolicy.channelCooldownMs(streak) > 0L);
        }
    }

    @Test
    public void coolingFollowsBusyUntil() {
        assertTrue(ProbeChannelPolicy.cooling(1_000L, 1_001L));
        assertFalse(ProbeChannelPolicy.cooling(1_000L, 1_000L));
        assertFalse(ProbeChannelPolicy.cooling(1_000L, 999L));
        // 没冷却过（0）时永远不冷却
        assertFalse(ProbeChannelPolicy.cooling(Long.MAX_VALUE - 10L, 0L));
    }

    @Test
    public void cooldownUntilAddsTheLadderStep() {
        long now = 5_000L;
        assertEquals(now + ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS,
                ProbeChannelPolicy.cooldownUntil(now, 1));
        assertEquals(now, ProbeChannelPolicy.cooldownUntil(now, 0));
    }

    /** 连续 3 次没答上来才算通道饱和；一两项慢只是它自己慢 */
    @Test
    public void cooldownNeedsThreeConsecutiveFailures() {
        assertEquals(3, ProbeChannelPolicy.FAIL_CLOSED_STREAK_FOR_COOLDOWN);
        assertFalse(ProbeChannelPolicy.shouldCoolDown(0));
        assertFalse(ProbeChannelPolicy.shouldCoolDown(1));
        assertFalse(ProbeChannelPolicy.shouldCoolDown(2));
        assertTrue(ProbeChannelPolicy.shouldCoolDown(3));
        assertTrue(ProbeChannelPolicy.shouldCoolDown(4));
    }

    /**
     * **核心断言**：通道忙时给这一项的延时**一定大于 0**。
     *
     * <p>修复前被 {@code AbortPolicy} 拒掉的项是"立刻返回"（0ms）：worker 用微秒级的速度
     * 把上千条项轮流撞一遍，现场日志里 1,124 次 {@code upload_probe_rejected} 就是这么来的。
     */
    @Test
    public void busyDelayIsNeverZero() {
        String[] paths = {null, "", "/sdcard/DCIM/Camera/a.jpg", "/sdcard/DCIM/Camera/b.mp4"};
        for (int streak = 0; streak <= 12; streak++) {
            for (String path : paths) {
                long delay = ProbeChannelPolicy.channelBusyDelayMs(streak, path);
                long floor = Math.max(ProbeChannelPolicy.channelCooldownMs(streak),
                        ProbeChannelPolicy.CHANNEL_COOLDOWN_BASE_MS);
                assertTrue("streak=" + streak + " path=" + path + " delay=" + delay,
                        delay > 0L);
                assertTrue("streak=" + streak + " path=" + path + " delay=" + delay,
                        delay >= floor);
                assertTrue("streak=" + streak + " path=" + path + " delay=" + delay,
                        delay <= floor + ProbeChannelPolicy.CHANNEL_JITTER_MAX_MS);
            }
        }
    }

    /** 抖动是确定性的：同一个路径永远同一个延时（否则重试节奏会随机漂移，没法在日志里追） */
    @Test
    public void busyDelayJitterIsDeterministic() {
        String path = "/sdcard/DCIM/Camera/IMG_0001.jpg";
        assertEquals(ProbeChannelPolicy.channelBusyDelayMs(1, path),
                ProbeChannelPolicy.channelBusyDelayMs(1, path));
        assertEquals(ProbeChannelPolicy.jitterMs(path), ProbeChannelPolicy.jitterMs(path));
    }

    /** 不同目录（不同路径）至少要被抖到不同的毫秒上，否则整队会同时醒来再撞一次 */
    @Test
    public void busyDelayIsJitteredAcrossDirs() {
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < 8; i++) {
            seen.add(ProbeChannelPolicy.jitterMs("/sdcard/DCIM/Camera/dir" + i + "/a.jpg"));
        }
        assertTrue("抖动全都落在同一个毫秒上：" + seen, seen.size() > 1);
    }

    @Test
    public void jitterIsBoundedAndSafeForNullOrEmpty() {
        assertEquals(0L, ProbeChannelPolicy.jitterMs(null));
        assertEquals(0L, ProbeChannelPolicy.jitterMs(""));
        for (int i = 0; i < 32; i++) {
            long jitter = ProbeChannelPolicy.jitterMs("/x/" + i);
            assertTrue("jitter=" + jitter,
                    jitter >= 0L && jitter <= ProbeChannelPolicy.CHANNEL_JITTER_MAX_MS);
        }
    }

    /**
     * 探测连接的读超时必须**远远短于**元数据请求的 90 秒预算。
     *
     * <p>{@code Future.cancel(true)} 打断不了阻塞中的 socket 读：读超时是 90 秒时，
     * 一条慢 PROPFIND 会把池线程攥住 90~180 秒，池子里所有探测因此全被拒
     * —— 这就是"探测池卡死"的物理原因。
     */
    @Test
    public void probeReadTimeoutIsBoundedWellBelowTheOldBudget() {
        int timeout = ProbeChannelPolicy.probeReadTimeoutMs(8_000L);
        // 比硬截止多留一点余量（慢 PROPFIND 补答上来还能把目录名单写进缓存）
        assertTrue("timeout=" + timeout, timeout > 8_000L);
        assertTrue("timeout=" + timeout, timeout <= 8_000L + 5_000L);
        assertTrue("timeout=" + timeout, timeout < WebDavTimeoutPolicy.META_READ_TIMEOUT_MS);
    }

    @Test
    public void probeReadTimeoutIsClampedOnBothEnds() {
        // 下限：再小会误杀正常的冷对象 PROPFIND（真机 PC 冷启动就 6.8 秒）。
        // 用负数截止来探底 —— 正常的 8 秒截止 + 余量远在 2 秒之上
        assertEquals((int) ProbeChannelPolicy.PROBE_READ_TIMEOUT_MIN_MS,
                ProbeChannelPolicy.probeReadTimeoutMs(-5_000L));
        // 0 秒截止也算出一个正数（池线程绝不能"没有读超时"）
        assertTrue(ProbeChannelPolicy.probeReadTimeoutMs(0L)
                >= ProbeChannelPolicy.PROBE_READ_TIMEOUT_MIN_MS);
        // 上限：不允许超过元数据请求的既有预算
        assertEquals(WebDavTimeoutPolicy.META_READ_TIMEOUT_MS,
                ProbeChannelPolicy.probeReadTimeoutMs(600_000L));
    }

    /** 通道忙的观测仍然是 fail-closed：零字节，而且**不许**退化成"照传" */
    @Test
    public void channelBusyObservationStaysFailClosed() {
        // UploadQueue.ProbeOutcome.channelBusy() 的映射：ERROR + waitedMs=0 + 没观测到
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.ERROR, false, 0L));
        assertNotEquals(ProbeDecision.Action.PROCEED,
                ProbeDecision.decide(ProbeDecision.Outcome.ERROR, false, 0L));
    }
}
