package com.tongluosao.gallerysync.core

import java.util.Locale

/**
 * 状态页的数值格式化。纯 Kotlin、无 Android 依赖，所以 JVM 单测直接比对字符串。
 *
 * <p>-1 在 STATUS-API 里表示"未知/未读取"，null 表示"未启用"，两者都显示成破折号，
 * 不显示成 0 —— "0 字节"与"不知道"在观感上不是一回事。
 */
object NativeStatusFormat {

    const val UNKNOWN = "—"

    private val UNITS = arrayOf("KiB", "MiB", "GiB", "TiB")

    /** 字节 → 人类可读。小于 1 KiB 保持字节数，其余保留一位小数（KiB 起算） */
    fun bytes(value: Long?): String {
        if (value == null || value < 0) return UNKNOWN
        if (value < 1024) return value.toString() + " B"
        var scaled = value.toDouble() / 1024
        var unit = 0
        while (scaled >= 1024 && unit < UNITS.lastIndex) {
            scaled /= 1024
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", scaled, UNITS[unit])
    }

    /** 计数：-1/null → 破折号，其余原样 */
    fun count(value: Long?): String = if (value == null || value < 0) UNKNOWN else value.toString()

    /**
     * 布尔型状态（safe_lock / config_present）的三态。
     *
     * <p>文案留在 strings.xml（[ENABLED]/[DISABLED] 各自对应一句中文），这里只做归类，
     * 和 [bytes]/[count] 一样是纯函数，JVM 单测直接断言枚举。
     */
    enum class Flag {
        ENABLED,
        DISABLED,

        /** 字段缺失或显式 null：旧引擎没有这一项，显示占位符 */
        UNKNOWN,

        /** 值在但不是布尔（config_present 声明了却读不出）：区别于"未加载" */
        FAILED
    }

    fun flag(value: Boolean?, unreadable: Boolean = false): Flag = when {
        unreadable -> Flag.FAILED
        value == true -> Flag.ENABLED
        value == false -> Flag.DISABLED
        else -> Flag.UNKNOWN
    }

    /**
     * 本地 journal 索引的展示形态。
     *
     * <p>0/0 是引擎明确表达的"还没有 journal"（不是错误），要和"字段缺失/未知"分开：
     * 前者显示"暂无"，后者显示破折号。
     */
    sealed interface JournalState {
        data object Unknown : JournalState

        data object Empty : JournalState

        data class Present(val records: Long, val bytes: Long) : JournalState
    }

    /**
     * records/bytes 任一为 null 或负数（-1 = 未知）就整体按未知处理：只显示一半的索引统计
     * 比显示破折号更容易让人误解成"另一个 0"。
     */
    fun journal(records: Long?, bytes: Long?): JournalState {
        if (records == null || records < 0 || bytes == null || bytes < 0) {
            return JournalState.Unknown
        }
        if (records == 0L && bytes == 0L) return JournalState.Empty
        return JournalState.Present(records, bytes)
    }
}
