package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 上传前探测的收场判定：什么时候能跳过，什么时候能照传，什么时候**必须零字节退避**。
 *
 * <p>真机事故（2026-11-17，平板 + OpenList/S3）：探测卡在 {@code probe_start} 90 秒没下文，
 * PUT 一个字节都没发 —— 那一版因此把"超时"改成照传（{@code deadline_proceed}）。
 *
 * <p>真机事故（2026-12，平板 824d7c6a）：{@code deadline_proceed} 自己变成了新的漏洞 ——
 * 探测答不上来时照传，等于在**唯一一次该做判断的机会**上放弃判断：本地那张被系统/云相册
 * 换成低清图的文件，就会把远端完整原图盖掉，且不可逆。
 *
 * <p>所以这个测试现在钉的是**相反**的契约：只有"远端确认没有"才允许发字节；
 * "远端确认有 + 字节一致"跳过；**其余一律 {@code RETRY_FAIL_CLOSED}（零字节、退避重试）**。
 */
public class ProbeDecisionTest {

    /** 正常返回"远端有"，且回读比过字节：唯一可以跳过的一支 */
    @Test
    public void presentAndSameBytesSkips() {
        assertEquals(ProbeDecision.Action.SKIP,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, true, 120L));
    }

    /** 同名同大小但未能验证内容时禁止覆盖 */
    @Test
    public void presentWithDifferentBytesIsProtected() {
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, false, 120L));
    }

    /** 远端确认没有：正常上传（这是**唯一**允许直接发字节的一支） */
    @Test
    public void absentProceeds() {
        assertEquals(ProbeDecision.Action.PROCEED,
                ProbeDecision.decide(ProbeDecision.Outcome.ABSENT, false, 200L));
        // 就算调用方手里攥着一个"字节一致"的旧结论，ABSENT 也不该跳过：
        // 那是矛盾的观测，照传至少不会把远端弄丢
        assertEquals(ProbeDecision.Action.PROCEED,
                ProbeDecision.decide(ProbeDecision.Outcome.ABSENT, true, 200L));
    }

    /** 超过硬截止：不知道远端有没有 → **零字节退避**（老行为 deadline_proceed 的反面） */
    @Test
    public void timeoutRetriesFailClosed() {
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.TIMEOUT, false, 8_001L));
        // 手里那个"字节一致"的旧结论救不了这一支：探测根本没答上来，结论无从谈起
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.TIMEOUT, true, 8_001L));
    }

    /** 探测抛异常 / 提交就失败（线程池拒绝）：同上，零字节退避 */
    @Test
    public void errorRetriesFailClosed() {
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.ERROR, false, 30L));
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(null, false, 30L));
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(null, true, 30L));
    }

    /** 负的等待时长说明连时长都没量出来（提交被拒之类），按"问不出来"处理 */
    @Test
    public void negativeWaitedRetriesFailClosed() {
        assertEquals(ProbeDecision.Action.RETRY_FAIL_CLOSED,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, true, -1L));
    }

    /** 等得久不影响跳过：跳过与否是字节层面的事实，与等了多久无关 */
    @Test
    public void slowButVerifiedPresentStillSkips() {
        assertEquals(ProbeDecision.Action.SKIP,
                ProbeDecision.decide(ProbeDecision.Outcome.PRESENT, true, 7_999L));
    }

    /** "没答上来"只包括超时/异常/坏输入，正常的在/不在都不算 */
    @Test
    public void unknownOnlyCoversDeadlineAndErrors() {
        assertTrue(ProbeDecision.isUnknown(ProbeDecision.Outcome.TIMEOUT, 8_000L));
        assertTrue(ProbeDecision.isUnknown(ProbeDecision.Outcome.ERROR, 1L));
        assertTrue(ProbeDecision.isUnknown(null, 0L));
        assertTrue(ProbeDecision.isUnknown(ProbeDecision.Outcome.PRESENT, -5L));
        assertFalse(ProbeDecision.isUnknown(ProbeDecision.Outcome.PRESENT, 100L));
        assertFalse(ProbeDecision.isUnknown(ProbeDecision.Outcome.ABSENT, 100L));
    }

    /** 只有 RETRY_FAIL_CLOSED 这一支是"零字节"，用它就能把"发不发字节"分开写 */
    @Test
    public void onlyFailClosedBranchSendsNothing() {
        assertTrue(ProbeDecision.retriesFailClosed(ProbeDecision.Action.RETRY_FAIL_CLOSED));
        assertFalse(ProbeDecision.retriesFailClosed(ProbeDecision.Action.PROCEED));
        assertFalse(ProbeDecision.retriesFailClosed(ProbeDecision.Action.SKIP));
    }

    /** 日志值是小写下划线，可以直接当键值对写出去 */
    @Test
    public void describeIsSnakeCase() {
        assertEquals("present", ProbeDecision.describe(ProbeDecision.Outcome.PRESENT));
        assertEquals("absent", ProbeDecision.describe(ProbeDecision.Outcome.ABSENT));
        assertEquals("timeout", ProbeDecision.describe(ProbeDecision.Outcome.TIMEOUT));
        assertEquals("error", ProbeDecision.describe(ProbeDecision.Outcome.ERROR));
        assertEquals("error", ProbeDecision.describe(null));
    }
}
