package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 字节与计数的展示：-1（未知）与 null（未启用）都显示破折号，不冒充 0 */
class NativeStatusFormatTest {

    @Test
    fun negativeAndNullAreDashes() {
        assertEquals("—", NativeStatusFormat.bytes(-1L))
        assertEquals("—", NativeStatusFormat.bytes(null))
        assertEquals("—", NativeStatusFormat.count(-1L))
        assertEquals("—", NativeStatusFormat.count(null))
    }

    @Test
    fun smallValuesStayInBytes() {
        assertEquals("0 B", NativeStatusFormat.bytes(0L))
        assertEquals("1023 B", NativeStatusFormat.bytes(1023L))
    }

    @Test
    fun unitsScaleWith1024() {
        assertEquals("1.0 KiB", NativeStatusFormat.bytes(1024L))
        assertEquals("1.5 KiB", NativeStatusFormat.bytes(1536L))
        assertEquals("1.0 MiB", NativeStatusFormat.bytes(1024L * 1024))
        assertEquals("11.8 MiB", NativeStatusFormat.bytes(12345678L))
        assertEquals("1.0 GiB", NativeStatusFormat.bytes(1024L * 1024 * 1024))
        assertEquals("1.5 GiB", NativeStatusFormat.bytes(1610612736L))
        assertEquals("1.0 TiB", NativeStatusFormat.bytes(1024L * 1024 * 1024 * 1024))
    }

    @Test
    fun countsArePlainNumbers() {
        assertEquals("0", NativeStatusFormat.count(0L))
        assertEquals("12", NativeStatusFormat.count(12L))
        assertEquals("1234567", NativeStatusFormat.count(1234567L))
    }

    @Test
    fun flagClassifiesThreeStates() {
        assertEquals(NativeStatusFormat.Flag.ENABLED, NativeStatusFormat.flag(true))
        assertEquals(NativeStatusFormat.Flag.DISABLED, NativeStatusFormat.flag(false))
        assertEquals(NativeStatusFormat.Flag.UNKNOWN, NativeStatusFormat.flag(null))
    }

    @Test
    fun unreadableFlagBeatsTheValue() {
        // config_present 在但不是布尔：引擎读坏了，不能显示成"未加载"
        assertEquals(
            NativeStatusFormat.Flag.FAILED,
            NativeStatusFormat.flag(null, unreadable = true)
        )
        assertEquals(
            NativeStatusFormat.Flag.FAILED,
            NativeStatusFormat.flag(true, unreadable = true)
        )
    }

    @Test
    fun journalIsUnknownWhenMissingOrNegative() {
        assertEquals(
            NativeStatusFormat.JournalState.Unknown,
            NativeStatusFormat.journal(null, null)
        )
        assertEquals(
            NativeStatusFormat.JournalState.Unknown,
            NativeStatusFormat.journal(-1L, -1L)
        )
        // 只读到一半也算未知：显示破折号，别让人把缺失的一侧读成 0
        assertEquals(
            NativeStatusFormat.JournalState.Unknown,
            NativeStatusFormat.journal(0L, -1L)
        )
    }

    @Test
    fun journalIsEmptyWhenEngineReportsZeroes() {
        // 引擎明确给 0/0 = 还没有 journal，不是"字段缺失"
        assertEquals(
            NativeStatusFormat.JournalState.Empty,
            NativeStatusFormat.journal(0L, 0L)
        )
    }

    @Test
    fun journalPresentCarriesBothNumbers() {
        assertEquals(
            NativeStatusFormat.JournalState.Present(5000L, 535458L),
            NativeStatusFormat.journal(5000L, 535458L)
        )
    }
}
