package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.WebDavQuota
import com.tongluosao.gallerysync.ui.SettingsModel.TestState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 服务器页概览卡的两条纯计算规则。
 *
 * <p>为什么值得单测：状态徽标是用户对这一页的第一印象（"已连接"却连不上比不显示更糟），
 * 配额进度条画错更是直接误导 —— 服务器只给一半字段、总量为 0、已用反超总量这几种
 * 边角都在 [ServerOverview] 里，用纯 JVM 单测钉住，不必跑仪器测试。
 */
class ServerOverviewTest {

    private fun quota(available: Long, used: Long) = WebDavQuota.Quota(available, used)

    @Test
    fun statusFollowsTheTestOutcomeAndFallsBackToConfigured() {
        // 没填地址、也没测过：不是错误，只是还没开始
        assertEquals(ServerOverview.Status.UNSET, ServerOverview.status(false, TestState.Idle))
        assertEquals(
            ServerOverview.Status.CONFIGURED,
            ServerOverview.status(true, TestState.Idle)
        )
        assertEquals(ServerOverview.Status.TESTING, ServerOverview.status(true, TestState.Running))
        assertEquals(
            ServerOverview.Status.CONNECTED,
            ServerOverview.status(true, TestState.Success)
        )
    }

    @Test
    fun clearedUrlInvalidatesAnOldSuccess() {
        // 地址被清空之后，上一次"测通了"就不再代表当前配置
        assertEquals(ServerOverview.Status.UNSET, ServerOverview.status(false, TestState.Success))
        assertEquals(ServerOverview.Status.UNSET, ServerOverview.status(false, TestState.NeedUrl))
    }

    @Test
    fun everyFailureShapeIsReportedAsFailed() {
        // 账号错、目录不可写、网络/协议失败都算"连接异常"，徽标不细分原因
        assertEquals(ServerOverview.Status.FAILED, ServerOverview.status(true, TestState.AuthFailed))
        assertEquals(
            ServerOverview.Status.FAILED,
            ServerOverview.status(true, TestState.NotWritable("403 Forbidden"))
        )
        assertEquals(
            ServerOverview.Status.FAILED,
            ServerOverview.status(true, TestState.Failure("timeout"))
        )
    }

    @Test
    fun unknownQuotaHasNoFraction() {
        // 服务器不实现 RFC 4331（WebDAVClient.quota() 返回空）、或者只给了一半字段
        assertNull(ServerOverview.usedFraction(null))
        assertNull("只有可用、没有已用", ServerOverview.usedFraction(quota(100L, -1L)))
        assertNull("只有已用、没有可用", ServerOverview.usedFraction(quota(-1L, 100L)))
        assertNull("两项都没给", ServerOverview.usedFraction(quota(-1L, -1L)))
    }

    @Test
    fun zeroTotalHasNoFraction() {
        // 总量 0 会除出 NaN/Infinity，进度条画出来是一条看不出错的满格 —— 宁可不画
        assertNull(ServerOverview.usedFraction(quota(0L, 0L)))
    }

    @Test
    fun fractionIsUsedOverTotal() {
        // 已用 100、可用 300 → 总量 400 → 25%
        assertEquals(0.25f, ServerOverview.usedFraction(quota(300L, 100L))!!, 0.0001f)
        // 空盘：0% 仍然是一条合法的进度（不能与"未知"混为一谈）
        assertEquals(0f, ServerOverview.usedFraction(quota(400L, 0L))!!, 0.0001f)
    }

    @Test
    fun fractionNeverExceedsOne() {
        // 统计口径不一致时（已用把配额吃满）最多画成满格，绝不越界
        assertEquals(1f, ServerOverview.usedFraction(quota(0L, 100L))!!, 0.0001f)
        // 大容量算下来不能溢出：1 TB 里用了 512 GB
        val terabyte = 1024L * 1024 * 1024 * 1024
        assertEquals(
            0.5f,
            ServerOverview.usedFraction(quota(terabyte / 2, terabyte / 2))!!,
            0.0001f
        )
    }
}
