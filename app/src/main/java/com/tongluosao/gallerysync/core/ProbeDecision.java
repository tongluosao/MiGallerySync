package com.tongluosao.gallerysync.core;

/**
 * "上传前那次远端探测"该怎么收场：跳过、照传，还是**什么都别发、退避重来** —— 纯函数，便于单测。
 *
 * <p>为什么需要一条硬截止（2026-11-17 真机，平板 + OpenList/S3）：探测本身只是"省一次上传"
 * 的优化，但它要回答的是"这个陌生文件在不在这目录里"。大目录下这个问题的代价远超预期 ——
 * 服务器对一个**不存在的对象**做 Depth 0 PROPFIND，PC 冷启动就要 6.8 秒，平板上更慢。
 * 真机日志停在 {@code upload_phase name=probe_start}：90 秒里没有 probe_done、没有 put_start，
 * 远端一个字节都没多。**优化把主链路拖死了**。
 *
 * <p>所以探测有了硬截止（{@link Outcome#TIMEOUT}）。但截止到了之后**该做什么**在
 * 2026-12 被彻底改掉（平板 824d7c6a 现场）：
 * <ul>
 *   <li>旧行为是 {@code deadline_proceed} —— 截止一到就当"问不出来"，直接照传。它防住了
 *       "干等"，代价却是**拿一次未经确认的 PUT 去赌远端没有同名原图**：</li>
 *   <li>{@code skip_existing_remote=true} 的全部意义就是"远端已有就不覆盖"。探测答不上来时
 *       照传，等于在**唯一一次该做判断的机会**上放弃判断 —— 本地那张被系统/云相册换成的
 *       低清高质量图，就会把远端完整原图盖掉，且没有第二份副本可还原。</li>
 * </ul>
 *
 * <p>所以现在的判定是 **fail-closed**：只有"远端确认有、且字节经比对一致"才允许 {@link Action#SKIP}；
 * "远端确认没有"才允许 {@link Action#PROCEED}；**探测没答上来（超时 / 异常 / 提交被拒 /
 * 时长都量不出来）一律 {@link Action#RETRY_FAIL_CLOSED}** —— 一个字节都不发，按退避重试
 * （{@code reason=deadline_retry_fail_closed}）。
 *
 * <p>代价与取舍：代价是这类项会晚一点传上去（退避间隔见
 * {@link UploadRetryPolicy#probeFailClosedDelay(int)}），极端情况下（服务器每次探测都超时）
 * 它们会一直不传。这是**有意的**：少传一份是"还没备份完"，传错一份是"把备份毁了"。
 * 后者不可逆，前者可恢复，所以方向只能选前者。
 */
public final class ProbeDecision {

    /** 探测的一次观测结果 */
    public enum Outcome {
        /** 探测正常返回"远端有同名同大小对象" —— 还差字节比对 */
        PRESENT,
        /** 探测正常返回"远端没有这个对象" */
        ABSENT,
        /** 超过硬截止（{@code Future.get} 超时）：不知道有没有 */
        TIMEOUT,
        /** 探测抛异常 / 没提交成功 / 量不出等待时长：不知道有没有 */
        ERROR
    }

    /** 这一项该跳过、照传，还是退避重来 */
    public enum Action {
        /** 远端确认有且字节一致：跳过，一个字节都不发 */
        SKIP,
        /** 远端确认没有：正常上传 */
        PROCEED,
        /**
         * 探测失败或同名候选未通过内容校验：<b>不发送 PUT，退避重试</b>。
         *
         * <p>这条存在的唯一理由就是防覆盖：不知道远端有没有同名原图时，PUT 出去的东西
         * 可能正把那份原图盖掉，而覆盖不可逆。
         */
        RETRY_FAIL_CLOSED
    }

    private ProbeDecision() {
    }

    /**
     * 判定：只有 {@link Outcome#PRESENT} 且字节比对通过才 {@link Action#SKIP}；
     * 只有 {@link Outcome#ABSENT} 才 {@link Action#PROCEED}；其余一律
     * {@link Action#RETRY_FAIL_CLOSED}。
     *
     * @param outcome   探测的观测结果；null 按"问不出来"处理
     * @param sameBytes 远端那份已回读比对、与本地逐字节一致（只有 PRESENT 时才会去比）
     * @param waitedMs  这一项在探测上等了多久。负数说明调用方连时长都没量出来
     *                  （提交就失败之类），按"问不出来"处理。
     *                  正常的时间不影响跳过与否 —— 那是**字节层面**的事实，与等了多久无关。
     */
    public static Action decide(Outcome outcome, boolean sameBytes, long waitedMs) {
        if (isUnknown(outcome, waitedMs)) {
            return Action.RETRY_FAIL_CLOSED;
        }
        if (outcome != Outcome.PRESENT) {
            return Action.PROCEED;
        }
        return sameBytes ? Action.SKIP : Action.RETRY_FAIL_CLOSED;
    }

    /** 这一支要不要"零字节 PUT、退避重试"（fail-closed） */
    public static boolean retriesFailClosed(Action action) {
        return action == Action.RETRY_FAIL_CLOSED;
    }

    /** 是不是"探测没答上来"（这一支现在是 fail-closed，不再照传） */
    public static boolean isUnknown(Outcome outcome, long waitedMs) {
        return outcome == null || outcome == Outcome.TIMEOUT || outcome == Outcome.ERROR
                || waitedMs < 0L;
    }

    /** 日志用的名字：小写下划线，直接当键值对的值 */
    public static String describe(Outcome outcome) {
        if (outcome == null) {
            return "error";
        }
        switch (outcome) {
            case PRESENT:
                return "present";
            case ABSENT:
                return "absent";
            case TIMEOUT:
                return "timeout";
            default:
                return "error";
        }
    }
}
