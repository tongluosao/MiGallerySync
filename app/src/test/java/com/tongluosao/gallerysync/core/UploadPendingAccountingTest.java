package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link UploadPendingAccounting}：进度页"还剩多少"的记账规则。
 *
 * <p>钉的是平板 824d7c6a 现场的**数字抽搐**：修复前 {@code progress_task_start} 打在探测
 * 之前，一项被领走后先在界面上付出去了，探测 8 秒超时 → 零字节 fail-closed → 又撤回。
 * 同一条项每 8 秒"在传 +1 / 排队 -1"再来回一次，上千条项逐个撞一遍，界面数字就剧烈跳动。
 *
 * <p>修复后的规则只有一条：**只有已经报给界面的在传项才不算排队**（探测阶段的项仍算排队）。
 * 下面用一个只做记账的小模拟器把"已完成 + 在传 + 排队"这个总数钉成不变量 ——
 * 这正是客户端画进度条用的那个数（见 {@code UploadProgressPublisher.buildPayload}）。
 */
public class UploadPendingAccountingTest {

    private static final String A = "a.jpg|100|1";
    private static final String B = "b.jpg|200|1";
    private static final String C = "c.jpg|300|1";

    private static Set<String> setOf(String... keys) {
        return new HashSet<>(Arrays.asList(keys));
    }

    /** 探测阶段的项（被领走了、但还没报给界面）仍然算排队 */
    @Test
    public void probeStageItemStaysInPending() {
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                setOf(A), setOf(), setOf());
        assertTrue(hidden.isEmpty());
    }

    /** 报给界面之后就不再算排队（它已经进了 active） */
    @Test
    public void publishedItemLeavesPending() {
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                setOf(A), setOf(A), setOf());
        assertEquals(1, hidden.size());
        assertTrue(hidden.contains(A));
    }

    /**
     * "PUT 完、正在后台复核"这个瞬间，一项同时在 inflight 与 verifying 里。
     *
     * <p>旧实现分别减 {@code mInflight.size()} 与 {@code mVerifying.size()}，这一项被减两遍
     * —— 排队数偏小、总数跟着偏小。这里断言并集只算一次。
     */
    @Test
    public void itemInBothInflightAndVerifyingIsCountedOnce() {
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                setOf(A), setOf(A), setOf(A));
        assertEquals(1, hidden.size());

        // 旧公式（两个集合各减一次）会算出 -1，也就是"排队比实际少两条"
        int oldFormula = 1 /* pending */ - setOf(A).size() - setOf(A).size();
        assertEquals(-1, oldFormula);
        // 新公式：这一项被减掉一次，排队剩 0
        int queued = 1;
        for (String key : hidden) {
            if (setOf(A).contains(key)) {
                queued--;
            }
        }
        assertEquals(0, queued);
    }

    /** 复核中的项（worker 已经放掉 inflight）同样不算排队 */
    @Test
    public void verifyingItemLeavesPending() {
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                setOf(), setOf(), setOf(A));
        assertTrue(hidden.contains(A));
    }

    /** 残留的 published 不能让一条已经没人管的项永远从排队里消失 */
    @Test
    public void publishedWithoutInflightIsIgnored() {
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                setOf(), setOf(A), setOf());
        assertFalse(hidden.contains(A));
        assertTrue(hidden.isEmpty());
    }

    @Test
    public void nullSetsAreTreatableAsEmpty() {
        assertTrue(UploadPendingAccounting.hiddenFromPending(null, null, null).isEmpty());
        assertTrue(UploadPendingAccounting.hiddenFromPending(setOf(A), null, null).isEmpty());
        // verifying 单独给也要生效
        assertTrue(UploadPendingAccounting.hiddenFromPending(null, null, setOf(A)).contains(A));
    }

    /** 返回的是新集合：调用方在锁外遍历它也不会和别人互相干扰 */
    @Test
    public void returnedSetIsIndependent() {
        Set<String> inflight = new HashSet<>();
        inflight.add(A);
        Set<String> published = new HashSet<>();
        published.add(A);
        Set<String> hidden = UploadPendingAccounting.hiddenFromPending(inflight, published, setOf());
        inflight.clear();
        published.clear();
        assertTrue(hidden.contains(A));
    }

    @Test
    public void totalItemsClampsNegatives() {
        assertEquals(0, UploadPendingAccounting.totalItems(-5, -1, -1));
        assertEquals(6, UploadPendingAccounting.totalItems(1, 2, 3));
    }

    /**
     * 一项的**整条生命周期**里，"已完成 + 在传 + 排队"必须一直等于同一个数。
     *
     * <p>模拟器逐字对应 {@code UploadQueue} 与 {@code UploadProgressPublisher} 的动作：
     * 领取（inflight）→ 报给界面（published + active）→ 传完（done）/失败退回（回 pending）→
     * 交接复核（verifying）→ 复核结束。
     */
    @Test
    public void totalStaysConstantAcrossTheWholeItemLifecycle() {
        Lifecycle sim = new Lifecycle();
        sim.pending.addAll(Arrays.asList(A, B, C));
        int expected = 3;

        // 1) 领走 A：进 inflight，但**还没报给界面** → 仍然算排队
        sim.claim(A);
        assertEquals(expected, sim.total());

        // 2) 确认要发字节了：报给界面 → active +1、排队 -1
        sim.announce(A);
        assertEquals(expected, sim.total());

        // 3) A 传完（PUT + 同步复核都在 worker 里）：done +1、active -1、离开 pending
        sim.endOk(A);
        assertEquals(expected, sim.total());

        // 4) B 走"异步复核"：worker 把账交给复核线程，复核结束前 active 一直挂着
        sim.claim(B);
        assertEquals(expected, sim.total());
        sim.announce(B);
        assertEquals(expected, sim.total());
        sim.handOff(B);
        assertEquals(expected, sim.total());
        sim.endOkFromVerifier(B);
        assertEquals(expected, sim.total());

        // 5) C 失败（远端回了错误码）：回到 pending、done 不加 —— 总数仍不变
        sim.claim(C);
        assertEquals(expected, sim.total());
        sim.announce(C);
        assertEquals(expected, sim.total());
        sim.endFailed(C);
        assertEquals(expected, sim.total());
        assertEquals(1, sim.pendingCount()); // C 确实退回了排队
        assertEquals(expected, sim.total());
    }

    /**
     * 探测阶段的零字节收场（超时 fail-closed）**根本不该报给界面**。
     *
     * <p>修复后 worker 在探测阶段不 announce：这一项一直在排队里，界面上的数字一次都不动。
     * 修复前它会被报成"在传"再撤回 —— 这就是抽搐。
     */
    @Test
    public void failClosedDuringProbeDoesNotTouchTheUi() {
        Lifecycle sim = new Lifecycle();
        sim.pending.addAll(Arrays.asList(A, B, C));
        int expected = 3;

        sim.claim(A);
        assertEquals(expected, sim.total());
        // 探测超时 → 零字节 fail-closed：不 announce、不 taskEnd，直接释放
        sim.releaseWithoutAnnounce(A);
        assertEquals(expected, sim.total());
        assertEquals(3, sim.pendingCount());
        assertEquals(0, sim.done);
        assertEquals(0, sim.active);
    }

    /** 与 {@code UploadQueue}/{@code UploadProgressPublisher} 逐动作对应的小模拟器 */
    private static final class Lifecycle {
        final Set<String> pending = new LinkedHashSet<>();
        final Set<String> inflight = new HashSet<>();
        final Set<String> published = new HashSet<>();
        final Set<String> verifying = new HashSet<>();
        int done;
        int active;

        void claim(String key) {
            inflight.add(key);
        }

        void announce(String key) {
            published.add(key);
            active++;
        }

        void handOff(String key) {
            // 复核线程接手：worker 的 inflight 释放掉，但 active 还挂着（谁记账谁撤）
            inflight.remove(key);
            verifying.add(key);
        }

        void endOk(String key) {
            end(key, true);
        }

        void endOkFromVerifier(String key) {
            end(key, true);
            verifying.remove(key);
        }

        void endFailed(String key) {
            end(key, false);
            // 失败：这一项留在 pending 里等退避重试
        }

        void releaseWithoutAnnounce(String key) {
            inflight.remove(key);
        }

        private void end(String key, boolean ok) {
            active--;
            published.remove(key);
            inflight.remove(key);
            if (ok) {
                done++;
                pending.remove(key);
            }
        }

        int pendingCount() {
            Set<String> hidden = UploadPendingAccounting.hiddenFromPending(
                    inflight, published, verifying);
            int queued = 0;
            for (String key : pending) {
                if (!hidden.contains(key)) {
                    queued++;
                }
            }
            return queued;
        }

        int total() {
            return UploadPendingAccounting.totalItems(done, active, pendingCount());
        }
    }
}
