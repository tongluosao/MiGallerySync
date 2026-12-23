package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * **探测超时必须一个字节都不发** —— 把 {@link UploadQueue#upload} 里"发不发字节"那一段
 * 抽成最小可测的形式钉死。
 *
 * <p>为什么这个测试不能只是再背一遍 {@link ProbeDecision} 的真值表：漏洞的代价在**副作用**上
 * （一次 PUT 覆盖掉远端完整原图，且不可逆）。真机上出事的是"探测卡在 probe_start、
 * 截止一到就照传"这条路径，所以这里用一个小模拟器把 {@code decide()} 的结论翻成
 * "发了几次 PUT、发了多少字节"，断言的是**零字节**，而不是枚举值。
 *
 * <p>模拟器刻意只做一件事：{@code PROCEED} → 发一次 PUT；{@code SKIP} / {@code RETRY_FAIL_CLOSED}
 * → 什么都不发。这正是 upload() 里的分流（见 UploadQueue 的 probe 段）。
 */
public class ProbeDeadlineFailClosedTest {

    private static final long LOCAL_LENGTH = 18_000L;

    /** 一次上传里"到底发出去了什么" */
    private static final class Sender {
        int puts;
        long bytesSent;

        void put(long length) {
            puts++;
            bytesSent += length;
        }
    }

    /**
     * 按 upload() 的分流跑一次"上传"。
     *
     * <p>注意 RETRY_FAIL_CLOSED 与 SKIP 在这里都是"零字节"，但两者语义相反：
     * SKIP 是"远端确认已经有这一份了"，RETRY 是"远端有没有还不知道，不敢发"。
     * 断言零字节之后再分别断言"走的是哪一支"，避免把两个完全不同的结论混成一个。
     */
    private static Sender upload(ProbeDecision.Outcome outcome, boolean sameBytes, long waitedMs) {
        Sender sender = new Sender();
        if (ProbeDecision.decide(outcome, sameBytes, waitedMs) == ProbeDecision.Action.PROCEED) {
            sender.put(LOCAL_LENGTH);
        }
        return sender;
    }

    /** 平板 824d7c6a 现场那一支：探测超时。**0 次 PUT、0 字节** */
    @Test
    public void deadlineTimeoutSendsZeroBytes() {
        Sender sender = upload(ProbeDecision.Outcome.TIMEOUT, false, 8_001L);
        assertEquals(0, sender.puts);
        assertEquals(0L, sender.bytesSent);
        // 而且结论必须是 fail-closed，不是"跳过"——跳过会把它记成"远端已经有了"
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.TIMEOUT, false, 8_001L));
    }

    /** 探测抛异常 / 线程池拒绝提交：同样 0 次 PUT */
    @Test
    public void probeErrorSendsZeroBytes() {
        assertEquals(0, upload(ProbeDecision.Outcome.ERROR, false, 12L).puts);
        assertEquals(0, upload(null, false, 0L).puts);
        // 提交就失败（waitedMs = -1）也是"问不出来"
        assertEquals(0, upload(ProbeDecision.Outcome.PRESENT, true, -1L).puts);
    }

    /** 远端确认没有：这一次必须真的发出去，否则整条链路退化成"永远不传" */
    @Test
    public void confirmedAbsentSendsExactlyOnePut() {
        Sender sender = upload(ProbeDecision.Outcome.ABSENT, false, 240L);
        assertEquals(1, sender.puts);
        assertEquals(LOCAL_LENGTH, sender.bytesSent);
    }

    /** 远端确认有、字节也一致：跳过，同样 0 字节（但这是"已经有了"，不是 fail-closed） */
    @Test
    public void verifiedPresentSendsNothing() {
        Sender sender = upload(ProbeDecision.Outcome.PRESENT, true, 900L);
        assertEquals(0, sender.puts);
        assertEquals(ProbeDecision.Action.SKIP,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, true, 900L));
    }

    /** 默认启用跳过已验证备份时，内容不一致和回读失败都不能授权覆盖。 */
    @Test
    public void presentWithDifferentBytesProtectsRemoteAndDoesNotMarkSuccess() {
        Sender sender = upload(ProbeDecision.Outcome.PRESENT, false, 900L);
        assertEquals(0, sender.puts);
        assertEquals(0L, sender.bytesSent);
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, false, 900L));
    }

    /**
     * fail-closed 的退避：30 秒起、逐级翻倍、30 分钟封顶。
     *
     * <p>两个边界都不能松：起点太长（比如 5 分钟）会让一次探测抖动把正常备份拖慢半小时；
     * 上限太长（比如 6 小时）会让"探测通道刚恢复"的项白等半天。两者又都不能太短 ——
     * 探测超时通常意味着探测通道正被慢 PROPFIND 占满（单线程），贴着立刻重试只会继续抢它。
     */
    @Test
    public void failClosedBackoffStartsAtThirtySecondsAndCapsAtThirtyMinutes() {
        assertEquals(30_000L, UploadRetryPolicy.probeFailClosedDelay(1));
        assertEquals(60_000L, UploadRetryPolicy.probeFailClosedDelay(2));
        assertEquals(120_000L, UploadRetryPolicy.probeFailClosedDelay(3));
        assertEquals(240_000L, UploadRetryPolicy.probeFailClosedDelay(4));
        assertEquals(480_000L, UploadRetryPolicy.probeFailClosedDelay(5));
        assertEquals(960_000L, UploadRetryPolicy.probeFailClosedDelay(6));
        assertEquals(1_800_000L, UploadRetryPolicy.probeFailClosedDelay(7));
        // 封顶
        assertEquals(1_800_000L, UploadRetryPolicy.probeFailClosedDelay(8));
        assertEquals(1_800_000L, UploadRetryPolicy.probeFailClosedDelay(100));
        // 坏输入不许算出 0（那就成了原地热循环）
        assertEquals(30_000L, UploadRetryPolicy.probeFailClosedDelay(0));
        assertEquals(30_000L, UploadRetryPolicy.probeFailClosedDelay(-3));
    }

    /** 连续超时的退避必须单调不减，且永远严格为正 —— 否则就是"探测一超时就原地重试" */
    @Test
    public void failClosedBackoffIsPositiveAndNeverShrinks() {
        long previous = 0L;
        for (int strikes = 1; strikes <= 40; strikes++) {
            long delay = UploadRetryPolicy.probeFailClosedDelay(strikes);
            assertTrue("strikes=" + strikes + " delay=" + delay, delay > 0L);
            assertTrue("strikes=" + strikes, delay >= previous);
            previous = delay;
        }
        assertTrue(previous <= UploadRetryPolicy.PROBE_FAIL_CLOSED_MAX);
    }
}
