package com.tongluosao.gallerysync.core;

/**
 * 相册 cloud 行日期字段的写入判据（纯函数）。
 *
 * <p>红线只有一条：<b>只填空，绝不覆盖用户/宿主已经写过的日期</b>。相册行上的
 * dateTaken/mixedDateTime 可能是用户手工改过的，也可能来自云端备份时的权威值；
 * 我们只是"补一个本地推导出来的时间"，一旦覆盖就变成了数据破坏。
 *
 * <p>为什么要单独一个类：判定必须能在 JVM 单测里逐条钉住（{@code CloudDateWriteBackTest}），
 * 而真正写库的地方（{@code ScannerIngest.applyCaptureTime}）在 JVM 里跑不起来。
 */
public final class CloudRowDates {

    private CloudRowDates() {
    }

    /**
     * 决定是否把候选时间写进这一行的日期字段。
     *
     * @param existingDateTaken     行里现有的 dateTaken（0 或负数表示空）
     * @param existingMixedDateTime 行里现有的 mixedDateTime（0 或负数表示空）
     * @param candidateMs           本次推导出来的拍摄时间
     * @return 要写入的值；不该写时返回 0
     */
    public static long decideWrite(long existingDateTaken, long existingMixedDateTime,
            long candidateMs) {
        if (!CaptureTimePriority.plausible(candidateMs)) {
            return 0L;
        }
        if (existingDateTaken > 0L || existingMixedDateTime > 0L) {
            return 0L;
        }
        return candidateMs;
    }
}
