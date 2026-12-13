package com.tongluosao.gallerysync.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页两级结构的 smoke 单测。
 *
 * <p>页面划分是纯数据映射（[SettingsSections] 不依赖 Compose / Android），所以可以直接
 * 在 JVM 单测里核对几件容易在重构中悄悄坏掉的事：每个已有设置项**恰好**归到一页、
 * 页的数量与先后顺序、动作项只出现在维护页、测试连接不占任何一行。
 */
class SettingsSectionsTest {

    @Test
    fun fourPagesInFixedOrder() {
        assertEquals("二级页数量", 4, PAGES.size)
        // 顺序变了用户的心智模型就变了：云端存储 → 备份与恢复 → 空间优化 → 外观与记录
        assertEquals(
            listOf(
                SettingsPage.SERVER,
                SettingsPage.SYNC,
                SettingsPage.SPACE,
                SettingsPage.MAINTENANCE
            ),
            PAGES
        )
        PAGES.forEach { page ->
            assertTrue("二级页不能为空：$page", page.items.isNotEmpty())
        }
    }

    @Test
    fun everySettingItemAppearsExactlyOnce() {
        // ALL_SETTING_KEYS 是独立维护的"已有落盘键"清单，动作项没有配置可写。
        // 首页直接呈现的开关（自动备份 / 自动补齐）不进二级页，但同样要纳入覆盖统计。
        val expected = SettingsModel.ALL_SETTING_KEYS + UI_ONLY_IDS
        val actual = PAGES.flatMap { it.items } + HOME_SWITCHES

        assertEquals("设置项总数", expected.size, actual.size)
        expected.forEach { id ->
            assertEquals("项 $id 应恰好出现一次", 1, actual.count { it == id })
        }
        assertEquals("不应有清单之外的项", expected.toSet(), actual.toSet())
    }

    @Test
    fun homeCarriesOnlyTheYesNoSwitches() {
        // 首页只回答"要不要备份 / 要不要自动补齐 / 要不要空间优化 / 要不要回收站"，
        // 其余细节收进二级页。t2 解绑后后两个开关是模块自己的判据，必须落盘。
        assertEquals(
            listOf(
                SettingId.REPLACE_MODE,
                SettingId.BACKUP_ENABLED,
                SettingId.AUTO_DOWNLOAD,
                SettingId.TRASH_SYNC_ENABLED,
                SettingId.SLIM_ENABLED,
                SettingId.SLIM_UPLOAD_PREVIEW
            ),
            HOME_SWITCHES
        )
        assertTrue(
            "首页开关不能同时出现在二级页里（否则一个设置两处入口）",
            HOME_SWITCHES.none { id -> PAGES.any { id in it.items } }
        )
        assertTrue(
            "首页开关都必须是已有落盘键",
            HOME_SWITCHES.all { it in SettingsModel.ALL_SETTING_KEYS }
        )
        assertTrue(
            "首页开关都是开关/下拉，不能是输入框或动作",
            HOME_SWITCHES.all { itemKind(it) == ItemKind.PREFERENCE }
        )
    }

    @Test
    fun actionItemsAreTheUiOnlyIds() {
        // 只有"重新扫描接管"和"重置已上传标记"是纯界面动作，其它项都必须落在某条配置上
        val actions = PAGES.flatMap { it.items }.filter { itemKind(it) == ItemKind.ACTION }
        assertEquals(UI_ONLY_IDS, actions)
        assertEquals("动作项都在维护页", SettingsPage.MAINTENANCE.items.takeLast(2), actions)
        assertTrue(
            "动作项不应出现在落盘键清单里",
            actions.none { it in SettingsModel.ALL_SETTING_KEYS }
        )
    }

    @Test
    fun testConnectionOwnsNoRow() {
        // "测试连接"是服务器页底部那颗主按钮，不是设置项：不该占任何一页的一行，
        // 也没有配置可写（它不发一个字节回家，只打一次 PROPFIND）
        assertNull("测试连接不该属于任何一页", SettingsPage.pageOf(SettingId.TEST_CONNECTION))
        assertTrue(
            "测试连接没有落盘键",
            SettingId.TEST_CONNECTION !in SettingsModel.ALL_SETTING_KEYS
        )
        assertTrue(
            "测试连接也不能混进首页开关",
            SettingId.TEST_CONNECTION !in HOME_SWITCHES
        )
    }

    @Test
    fun serverPageHoldsConnectionAndLayout() {
        // 连接参数与目录布局都在服务器页：避免有人把它们又拆回同步页
        assertEquals(
            listOf(
                SettingId.BASE_URL,
                SettingId.USERNAME,
                SettingId.PASSWORD,
                SettingId.REMOTE_ROOT,
                SettingId.REMOTE_LAYOUT
            ),
            SettingsPage.SERVER.items
        )
    }

    @Test
    fun serverPageSplitsIntoAccountAndLayoutCards() {
        // 页面上是两张卡：上半"服务器与账号"、下半"目录与布局"，顺序由这两份清单决定
        assertEquals(
            listOf(SettingId.BASE_URL, SettingId.USERNAME, SettingId.PASSWORD),
            SERVER_ACCOUNT_FIELDS
        )
        assertEquals(
            listOf(SettingId.REMOTE_ROOT, SettingId.REMOTE_LAYOUT),
            SERVER_LAYOUT_FIELDS
        )
        assertEquals(
            "整页仍是两份清单的拼接",
            SERVER_ACCOUNT_FIELDS + SERVER_LAYOUT_FIELDS,
            SettingsPage.SERVER.items
        )
        assertTrue(
            "上半张卡全是输入框",
            SERVER_ACCOUNT_FIELDS.all { itemKind(it) == ItemKind.FIELD }
        )
        assertEquals("远端根目录是输入框", ItemKind.FIELD, itemKind(SettingId.REMOTE_ROOT))
        assertEquals("目录结构是下拉框", ItemKind.PREFERENCE, itemKind(SettingId.REMOTE_LAYOUT))
        assertTrue(
            "目录结构已不在备份与恢复页",
            SettingId.REMOTE_LAYOUT !in SettingsPage.SYNC.items
        )
    }

    @Test
    fun slimUploadPreviewSitsNextToTheSlimSwitch() {
        // 新开关与"允许空间优化"贴在一起：只开一半就会出现"本机换了图、云端没留备份"
        assertEquals(
            SettingsModel.KEY_SLIM_UPLOAD_PREVIEW,
            SettingId.SLIM_UPLOAD_PREVIEW
        )
        assertTrue(
            "镜像开关必须是有落盘键的项",
            SettingId.SLIM_UPLOAD_PREVIEW in SettingsModel.ALL_SETTING_KEYS
        )
        assertEquals(ItemKind.PREFERENCE, itemKind(SettingId.SLIM_UPLOAD_PREVIEW))
    }

    @Test
    fun runsKeepEveryItemExactlyOnce() {
        // 界面的块顺序由 runsOf 切分得出，切分丢了项就等于屏幕上少了一行
        PAGES.forEach { page ->
            val runs = runsOf(page.items)
            assertTrue("二级页的段数不能为 0：$page", runs.isNotEmpty())
            assertEquals(
                "切分后项数应与声明一致：$page",
                page.items.size,
                runs.sumOf { it.ids.size }
            )
            assertEquals("切分后的顺序应与声明一致：$page", page.items, runs.flatMap { it.ids })
            runs.forEach { run ->
                assertTrue("段内不能为空：$run", run.ids.isNotEmpty())
                // 段是极大段：相邻两项形态一定不同
                assertEquals(
                    "同一段内形态必须一致：$run",
                    setOf(run.kind),
                    run.ids.map { itemKind(it) }.toSet()
                )
            }
        }
    }
}
