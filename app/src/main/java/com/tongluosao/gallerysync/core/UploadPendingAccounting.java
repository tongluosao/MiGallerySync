package com.tongluosao.gallerysync.core;

import java.util.HashSet;
import java.util.Set;

/**
 * 进度页"还剩多少"的记账规则：**哪些键该从排队里减掉**。
 *
 * <p>为什么单独抽出来（真机 2026-12，平板 824d7c6a 的"数字抽搐"）：进度帧里
 * {@code sTotal = 已完成 + 在传 + 排队}，客户端拿它画"总共多少 / 还剩多少"。
 * 三项里只有"在传"是由 {@code progress_task_start} 报出去的，而修复前
 * {@code taskStart} 打在探测**之前** —— 一项被领走之后先在界面上付出去了，
 * 然后探测 8 秒超时 → 零字节 fail-closed → 又 {@code taskEnd(ok=false)}。
 * 于是同一条项在"在传 +1 / 排队 -1"和"在传 -1 / 排队 +1"之间每 8 秒来回一次，
 * 上千条项逐个撞一遍就是界面上看到的剧烈跳动。
 *
 * <p>修复分成两半，这里是"账"的那一半：只有**已经报给界面的在传项**才算不排队。
 * 探测阶段的项（还在等"远端到底有没有"的答案）**仍然算排队** —— 它在界面上本来就
 * 还没轮到，界面上它在排队列表里，与 {@code pendingItems} 的语义一致。
 *
 * <p>顺带修掉一处旧的重复扣减：修复前 {@code pendingCount} 减 {@code mInflight.size()}
 * 再减 {@code mVerifying.size()}，而"已经 PUT 完、正在后台复核"的项在两个集合里都有
 * （复核不占上传通道，worker 释放 {@code mInflight} 与复核线程登记 {@code mVerifying}
 * 之间必然重叠），于是它的体积/条数被减了两次 —— 排队数偏小、总数跟着偏小，同样是抽搐。
 * 这里对三者求并集，只减一次。
 */
public final class UploadPendingAccounting {

    private UploadPendingAccounting() {
    }

    /**
     * 哪些键不该再算进"排队"。
     *
     * @param inflight  已被某一路 worker 领走、还没释放的键（含探测阶段、也含已经 PUT 完的）
     * @param published 已经通过 {@code progress_task_start} 报给界面的键（真正在传）
     * @param verifying 正在后台复核的键
     * @return {@code (inflight ∩ published) ∪ verifying} —— 一个可以安全遍历的新集合
     */
    public static Set<String> hiddenFromPending(Set<String> inflight, Set<String> published,
                                                Set<String> verifying) {
        Set<String> hidden = new HashSet<>();
        if (inflight != null && published != null) {
            for (String key : inflight) {
                if (published.contains(key)) {
                    hidden.add(key);
                }
            }
        }
        if (verifying != null) {
            hidden.addAll(verifying);
        }
        return hidden;
    }

    /**
     * "已完成 + 在传 + 排队"这个总数。
     *
     * <p>抽出来只为一件事：让单测能把不变量钉住 —— 一项从"排队"到"在传"到"已完成"
     * 的整个过程里，这个总数**不许变**。修复前它会变（重复扣减、探测阶段的项两边都不算），
     * 而界面上的数字抽搐就是它的可见形态。
     */
    public static int totalItems(int doneItems, int activeItems, int pendingItems) {
        return Math.max(doneItems, 0) + Math.max(activeItems, 0) + Math.max(pendingItems, 0);
    }
}
