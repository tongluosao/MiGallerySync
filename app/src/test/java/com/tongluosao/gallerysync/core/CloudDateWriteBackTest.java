package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * cloud 行日期回写判据：只填空，绝不覆盖。
 *
 * <p>真机审计里 2872 行的 DATE_TAKEN 全是下载时刻；修复时要补，但<b>绝不能</b>把用户手工改过的
 * 日期或云端备份的权威值覆盖掉 —— 这一条是数据破坏的唯一闸门。
 */
public class CloudDateWriteBackTest {

    private static final long CANDIDATE = 1704170096000L;
    private static final long USER_DATE = 1600000000000L;

    @Test public void emptyRowGetsTheCandidate() {
        assertEquals(CANDIDATE, CloudRowDates.decideWrite(0L, 0L, CANDIDATE));
        assertEquals(CANDIDATE, CloudRowDates.decideWrite(-1L, 0L, CANDIDATE));
    }

    @Test public void anyExistingDateBlocksTheWrite() {
        assertEquals(0L, CloudRowDates.decideWrite(USER_DATE, 0L, CANDIDATE));
        assertEquals(0L, CloudRowDates.decideWrite(0L, USER_DATE, CANDIDATE));
        assertEquals(0L, CloudRowDates.decideWrite(USER_DATE, USER_DATE, CANDIDATE));
    }

    @Test public void implausibleCandidateIsNeverWritten() {
        assertEquals(0L, CloudRowDates.decideWrite(0L, 0L, 0L));
        assertEquals(0L, CloudRowDates.decideWrite(0L, 0L, 1L));
        assertEquals(0L, CloudRowDates.decideWrite(0L, 0L,
                CaptureTimePriority.MAX_MS));
    }
}
