package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import org.junit.Test;

/**
 * 上传退避与失败分类的单元测试（{@link UploadRetryPolicy}）。
 *
 * <p>这些数值直接决定"一次抖动会不会让整队停半小时"、"被锁住的 605MB 视频会不会在
 * 十一分钟里白烧 3GB 上行"，所以逐档钉住；量纲缺陷（按大小估锁时用的是秒却当毫秒）
 * 是抽取前就存在的，这里按现状钉住，不趁机改行为。
 */
public class UploadRetryPolicyTest {

    @Test
    public void giveUpDelayStartsAtThirtyMinutes() {
        assertEquals(1_800_000L, UploadRetryPolicy.giveUpDelay(0));
    }

    @Test
    public void giveUpDelayDoublesEachRound() {
        assertEquals(3_600_000L, UploadRetryPolicy.giveUpDelay(1));
        assertEquals(7_200_000L, UploadRetryPolicy.giveUpDelay(2));
        assertEquals(14_400_000L, UploadRetryPolicy.giveUpDelay(3));
    }

    @Test
    public void giveUpDelayCapsAtSixHours() {
        assertEquals(21_600_000L, UploadRetryPolicy.giveUpDelay(4));
        assertEquals(21_600_000L, UploadRetryPolicy.giveUpDelay(5));
        assertEquals(21_600_000L, UploadRetryPolicy.giveUpDelay(64));
    }

    @Test
    public void giveUpDelayTreatsNegativeRoundsAsFirstGiveUp() {
        assertEquals(1_800_000L, UploadRetryPolicy.giveUpDelay(-1));
        assertEquals(1_800_000L, UploadRetryPolicy.giveUpDelay(-99));
    }

    @Test
    public void firstPathLockDelayFallsBackToFiveMinutesForTinyFiles() {
        assertEquals(300_000L, UploadRetryPolicy.firstPathLockDelay(0L));
        assertEquals(300_000L, UploadRetryPolicy.firstPathLockDelay(1L));
        assertEquals(300_000L, UploadRetryPolicy.firstPathLockDelay(40_960_000L));
    }

    @Test
    public void firstPathLockDelayUsesByteRateForLargeFiles() {
        // 300_000 * 0.4MB/s 的字节数，正好落在下限上
        assertEquals(300_000L, UploadRetryPolicy.firstPathLockDelay(122_880_000_000L));
        assertEquals(300_001L, UploadRetryPolicy.firstPathLockDelay(122_880_409_600L));
        assertEquals(524_288L, UploadRetryPolicy.firstPathLockDelay(214_748_364_800L));
    }

    @Test
    public void firstPathLockDelayCapsAtOneHour() {
        assertEquals(3_600_000L, UploadRetryPolicy.firstPathLockDelay(1_474_560_000_000L));
        assertEquals(3_600_000L, UploadRetryPolicy.firstPathLockDelay(2_199_023_255_552L));
    }

    @Test
    public void pathLockDelayFirstStrikeUsesSizeEstimate() {
        assertEquals(300_000L, UploadRetryPolicy.pathLockDelay(0, false, 0L));
        assertEquals(300_000L, UploadRetryPolicy.pathLockDelay(1, false, 0L));
    }

    @Test
    public void pathLockDelayDoublesPerStrike() {
        assertEquals(600_000L, UploadRetryPolicy.pathLockDelay(2, false, 0L));
        assertEquals(1_200_000L, UploadRetryPolicy.pathLockDelay(3, false, 0L));
        assertEquals(2_400_000L, UploadRetryPolicy.pathLockDelay(4, false, 0L));
    }

    @Test
    public void pathLockDelayStopsDoublingAfterFiveShifts() {
        assertEquals(9_600_000L, UploadRetryPolicy.pathLockDelay(6, false, 0L));
        assertEquals(9_600_000L, UploadRetryPolicy.pathLockDelay(12, false, 0L));
    }

    @Test
    public void pathLockDelayCapsAtSixHoursForBigFiles() {
        long big = 1_474_560_000_000L; // firstPathLockDelay == 3_600_000
        assertEquals(7_200_000L, UploadRetryPolicy.pathLockDelay(2, false, big));
        assertEquals(14_400_000L, UploadRetryPolicy.pathLockDelay(3, false, big));
        assertEquals(21_600_000L, UploadRetryPolicy.pathLockDelay(4, false, big));
    }

    @Test
    public void pathLockDelayForAlreadyGivenUpItemsUsesGiveUpLadder() {
        assertEquals(1_800_000L, UploadRetryPolicy.pathLockDelay(0, true, 0L));
        assertEquals(1_800_000L, UploadRetryPolicy.pathLockDelay(1, true, 0L));
        assertEquals(14_400_000L, UploadRetryPolicy.pathLockDelay(4, true, 0L));
        assertEquals(21_600_000L, UploadRetryPolicy.pathLockDelay(9, true, 0L));
    }

    @Test
    public void pathLockDelayForGivenUpItemsIgnoresFastFirstStrike() {
        // 已放弃的项撞锁不该反倒挣回一次"5 分钟后重试"
        assertTrue(UploadRetryPolicy.pathLockDelay(1, true, 0L)
                >= UploadRetryPolicy.giveUpDelay(0));
    }

    @Test
    public void cooldownDelayStartsAtFifteenSeconds() {
        assertEquals(15_000L, UploadRetryPolicy.cooldownDelay(0));
        assertEquals(15_000L, UploadRetryPolicy.cooldownDelay(1));
        assertEquals(15_000L, UploadRetryPolicy.cooldownDelay(-4));
    }

    @Test
    public void cooldownDelayFollowsTheLadder() {
        assertEquals(30_000L, UploadRetryPolicy.cooldownDelay(2));
        assertEquals(60_000L, UploadRetryPolicy.cooldownDelay(3));
        assertEquals(120_000L, UploadRetryPolicy.cooldownDelay(4));
    }

    @Test
    public void cooldownDelayCapsAtThreeMinutes() {
        assertEquals(180_000L, UploadRetryPolicy.cooldownDelay(5));
        assertEquals(180_000L, UploadRetryPolicy.cooldownDelay(8));
        assertEquals(180_000L, UploadRetryPolicy.cooldownDelay(99));
    }

    @Test
    public void envCooldownDelayStartsAtOneMinute() {
        assertEquals(60_000L, UploadRetryPolicy.envCooldownDelay(0));
        assertEquals(60_000L, UploadRetryPolicy.envCooldownDelay(1));
        assertEquals(60_000L, UploadRetryPolicy.envCooldownDelay(-2));
    }

    @Test
    public void envCooldownDelayFollowsItsOwnLadder() {
        assertEquals(120_000L, UploadRetryPolicy.envCooldownDelay(2));
        assertEquals(300_000L, UploadRetryPolicy.envCooldownDelay(3));
        assertEquals(900_000L, UploadRetryPolicy.envCooldownDelay(4));
    }

    @Test
    public void envCooldownDelayCapsAtThirtyMinutes() {
        assertEquals(1_800_000L, UploadRetryPolicy.envCooldownDelay(5));
        assertEquals(1_800_000L, UploadRetryPolicy.envCooldownDelay(9));
    }

    @Test
    public void worthZeroByteProbeNeedsFourMegabytesOrAPriorStrike() {
        assertFalse(UploadRetryPolicy.worthZeroByteProbe(4_194_303L, false));
        assertFalse(UploadRetryPolicy.worthZeroByteProbe(0L, false));
        assertTrue(UploadRetryPolicy.worthZeroByteProbe(4_194_304L, false));
        assertTrue(UploadRetryPolicy.worthZeroByteProbe(1L, true));
    }

    @Test
    public void pathLockedExceptionIsRecognised() {
        assertTrue(UploadRetryPolicy.isPathLocked(
                new UploadRetryPolicy.PathLockedException("probe")));
    }

    @Test
    public void pathLockedDetectsCode423InMessage() {
        assertTrue(UploadRetryPolicy.isPathLocked(new IOException("PUT failed code=423")));
    }

    @Test
    public void pathLockedDetectsServerLockedPhrase() {
        assertTrue(UploadRetryPolicy.isPathLocked(new IOException("server=Locked")));
    }

    @Test
    public void pathLockedScansNestedCauses() {
        IOException error = new IOException("outer",
                new IllegalStateException("inner", new IOException("PUT code=423 Locked")));
        assertTrue(UploadRetryPolicy.isPathLocked(error));
    }

    @Test
    public void pathLockedScansAtMostEightLevels() {
        Throwable found = new IOException("code=423");
        for (int i = 0; i < 7; i++) {
            found = new IOException("wrap", found);
        }
        assertTrue("423 at depth 7 must be found", UploadRetryPolicy.isPathLocked(found));
        for (int i = 0; i < 1; i++) {
            found = new IOException("wrap", found);
        }
        assertFalse("423 at depth 8 is deliberately not scanned", UploadRetryPolicy.isPathLocked(found));
    }

    @Test
    public void pathLockedRejectsUnrelatedErrors() {
        assertFalse(UploadRetryPolicy.isPathLocked(new IOException("boom")));
        assertFalse(UploadRetryPolicy.isPathLocked(null));
        assertFalse(UploadRetryPolicy.isPathLocked(new IllegalArgumentException("423 elsewhere")));
    }

    @Test
    public void pathLockedTerminatesOnSelfCausedException() {
        IOException loop = new IOException("loop") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertFalse(UploadRetryPolicy.isPathLocked(loop));
    }

    @Test
    public void environmentFailureIsUnknownHost() {
        assertTrue(UploadRetryPolicy.isEnvironmentFailure(new UnknownHostException("dav.example")));
    }

    @Test
    public void environmentFailureScansNestedCauses() {
        assertTrue(UploadRetryPolicy.isEnvironmentFailure(
                new IOException("connect failed", new UnknownHostException("dav.example"))));
    }

    @Test
    public void environmentFailureRejectsTimeoutAndReset() {
        assertFalse(UploadRetryPolicy.isEnvironmentFailure(new SocketTimeoutException("read timed out")));
        assertFalse(UploadRetryPolicy.isEnvironmentFailure(new IOException("connection reset")));
        assertFalse(UploadRetryPolicy.isEnvironmentFailure(null));
    }

    @Test
    public void environmentFailureTerminatesOnSelfCausedException() {
        IOException loop = new IOException("loop") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertFalse(UploadRetryPolicy.isEnvironmentFailure(loop));
    }
}
