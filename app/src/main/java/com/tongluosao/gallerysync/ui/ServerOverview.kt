package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.WebDavQuota

/**
 * 服务器页顶部那张概览卡要显示的两件事：连接状态、云端配额占了多少。
 *
 * <p>为什么是纯 Kotlin：状态徽标的文案与进度条的百分比都是"看着一样、算错就没人信"的东西。
 * 把它们从 Composable 里挪出来，就能在纯 JVM 单测里把 Idle/TESTING/失败各分支与配额的边界
 * （服务器只给了一半字段、总量为 0、已用反超总量）一次钉死，不用跑仪器测试。
 */
object ServerOverview {

    /** 概览卡右上角那个徽标 */
    enum class Status {
        /** 还没填服务器地址 —— 不是错误，只是一个还没开始的状态 */
        UNSET,

        /** 地址填了、这次进页面还没测过 */
        CONFIGURED,

        /** 正在测（按钮也在加载态） */
        TESTING,

        /** 刚刚测通 */
        CONNECTED,

        /** 测过但没通：账号错、目录不可写、网络/协议错误都算 */
        FAILED
    }

    /**
     * 状态徽标：测试结果优先于"填没填"。
     *
     * <p>为什么 [SettingsModel.TestState.Success] 还要看 [configured]：地址被清空之后那次结果
     * 就过期了，此时显示"已连接"会与下面空着的输入框自相矛盾。
     */
    fun status(configured: Boolean, state: SettingsModel.TestState): Status = when (state) {
        SettingsModel.TestState.Running -> Status.TESTING
        SettingsModel.TestState.Success -> if (configured) Status.CONNECTED else Status.UNSET
        SettingsModel.TestState.AuthFailed,
        is SettingsModel.TestState.NotWritable,
        is SettingsModel.TestState.Failure -> Status.FAILED
        SettingsModel.TestState.NeedUrl -> Status.UNSET
        SettingsModel.TestState.Idle -> if (configured) Status.CONFIGURED else Status.UNSET
    }

    /**
     * 已用占比，给 [top.yukonga.miuix.kmp.basic.LinearProgressIndicator] 用；{@code null} 表示"画不出进度条"。
     *
     * <p>三种情况都返回 null，且都不能拿 0 冒充：
     * <ul>
     *   <li>没问到配额（服务器不实现 RFC 4331）；</li>
     *   <li>只给了"可用"没给"已用"（[{@link WebDavQuota.Quota#totalBytes()}] 于是也算不出来）；</li>
     *   <li>总量为 0 —— 除零会得到 NaN/Infinity，进度条会画成一条诡异的满格。</li>
     * </ul>
     * 已用反超总量（服务器统计口径不一致）时夹到 1，条子满格但不越界。
     */
    fun usedFraction(quota: WebDavQuota.Quota?): Float? {
        if (quota == null || !quota.hasUsed()) return null
        val total = quota.totalBytes()
        if (total <= 0L) return null
        // 用 Double 除：几 TB 的字节数转 Float 会丢精度，先除再降精度才能保住小数
        val fraction = quota.usedBytes.toDouble() / total.toDouble()
        return fraction.toFloat().coerceIn(0f, 1f)
    }
}
