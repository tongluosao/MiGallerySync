package com.tongluosao.gallerysync.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 覆盖闸门的判定：什么时候允许覆盖远端同名对象，什么时候必须拒绝。
 *
 * <p>事故（2026-11）：本地照片被系统/云相册换成低清高质量图（长度远小于原图），
 * 相册把它标脏重新入队 → 老判据只有"同路径" → 一次 PUT 就把远端完整原图盖掉。
 *
 * <p>2026-12（平板 824d7c6a）补上的一档：**本地比远端小，无条件拒绝**。
 * 老判据给"登记过的原图"开了口子，本意是"远端被截断时允许用本地原图修复它"——
 * 但"本地比远端小"这件事本身就不可能是一次修复，只可能是拿瘦身图去盖原图。
 * 于是这一档不再看 {@code registered}。
 */
public class OverwriteGuardTest {

    /** 远端没有同名对象：PUT 只是新建，谈不上覆盖 */
    @Test
    public void absentRemoteProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(false, -1L, 5_000L, false));
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(false, 4_096L, 5_000L, false));
    }

    /** 长度相同：交给既有的字节校验，覆盖闸门不管 */
    @Test
    public void sameLengthProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 5_000L, 5_000L, false));
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 5_000L, 5_000L, true));
    }

    /** 本地比远端小：**无条件**拒绝 —— 这正是事故那一支（120 KB 原图 vs 18 KB 低清图） */
    @Test
    public void localSmallerThanRemoteRefusesUnconditionally() {
        assertEquals(OverwriteGuard.Decision.REFUSE_LOCAL_SHRUNK,
                OverwriteGuard.decide(true, 120_000L, 18_000L, false));
        // 关键：**登记过的原图也救不了它**。本地只剩 18 KB 时，
        // 任何"这是原图替换原图"的解释都不成立 —— 原图不可能比被替换的那份还小
        assertEquals(OverwriteGuard.Decision.REFUSE_LOCAL_SHRUNK,
                OverwriteGuard.decide(true, 120_000L, 18_000L, true));
    }

    /** 本地比远端大、又不是登记过的原图：同样不是"原图替换原图" */
    @Test
    public void localLargerNotRegisteredRefuses() {
        assertEquals(OverwriteGuard.Decision.REFUSE_NOT_REGISTERED_ORIGINAL,
                OverwriteGuard.decide(true, 18_000L, 120_000L, false));
    }

    /** 本地比远端大、且本地就是登记的那条原图：允许（原图替换原图 / 修复被截断的远端） */
    @Test
    public void localLargerRegisteredOriginalProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 18_000L, 120_000L, true));
    }

    /** 远端大小未知（0 / 负数）：证明不了"长度不同"，不许拦 —— 拦错等于这一项永远传不上去 */
    @Test
    public void unknownRemoteLengthProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 0L, 18_000L, false));
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, -1L, 18_000L, false));
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, -120_000L, 18_000L, false));
    }

    /** 本地长度不可用（0 / 负数）：空文件与坏载荷在别处已经拦下，这里不再二次判定 */
    @Test
    public void unusableLocalLengthProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 120_000L, 0L, false));
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 120_000L, -1L, false));
    }

    /** 远端 0 字节对象（上次残留的空文件）：大小未知按放行处理，不能因此把真图拦死 */
    @Test
    public void zeroRemoteObjectProceeds() {
        assertEquals(OverwriteGuard.Decision.PROCEED,
                OverwriteGuard.decide(true, 0L, 0L, false));
    }

    /** 两条拒绝路径都要能被"要不要按跳过收尾"的调用方一眼认出 */
    @Test
    public void refusalPredicateCoversBothRefusals() {
        assertTrue(OverwriteGuard.isRefusal(OverwriteGuard.Decision.REFUSE_LOCAL_SHRUNK));
        assertTrue(OverwriteGuard.isRefusal(
                OverwriteGuard.Decision.REFUSE_NOT_REGISTERED_ORIGINAL));
        assertFalse(OverwriteGuard.isRefusal(OverwriteGuard.Decision.PROCEED));
        assertEquals("local_shrunk",
                OverwriteGuard.describe(OverwriteGuard.Decision.REFUSE_LOCAL_SHRUNK));
        assertEquals("not_registered_original",
                OverwriteGuard.describe(OverwriteGuard.Decision.REFUSE_NOT_REGISTERED_ORIGINAL));
        assertEquals("proceed", OverwriteGuard.describe(OverwriteGuard.Decision.PROCEED));
    }

    /**
     * 注册表那一路证据：**不需要远端观测**就能判定"本地这份是瘦身版"。
     *
     * <p>它兜的正是"探测没答上来 / 没做探测"的那些链路：远端原图有多大，注册表里就有。
     */
    @Test
    public void shrunkOfRegisteredOriginalNeedsNoRemoteObservation() {
        // 登记的原图 120 KB，本地这份 18 KB：瘦身版
        assertTrue(OverwriteGuard.isShrunkOfRegisteredOriginal(120_000L, 18_000L));
        // 本地与原图一样大：不是瘦身版（可能是同一份，也可能是另一份等长的文件）
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(120_000L, 120_000L));
        // 本地比登记的原图还大：不是瘦身版
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(18_000L, 120_000L));
    }

    /** 长度不可用（旧数据 / 接管登记）时不许判成瘦身：宁可放行，也不能凭"0 比任何数都小"拦上传 */
    @Test
    public void unusableRecordedLengthIsNeverShrunk() {
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(0L, 18_000L));
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(-1L, 18_000L));
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(120_000L, 0L));
        assertFalse(OverwriteGuard.isShrunkOfRegisteredOriginal(120_000L, -5L));
    }
}
