package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * /status 里 P0 新增的 {@code restore} 对象：只在这个对象里读 restored[]，
 * 旧引擎没有这一节时按"未启用"，坏字段按空处理。
 */
class NativeStatusRestoreTest {

    private fun status(json: String): NativeEngineStatus {
        val parsed = NativeStatusParser.parseStatus(json)
        assertTrue("应解析成功，实际 $parsed", parsed is NativeStatusParse.Ok)
        @Suppress("UNCHECKED_CAST")
        return (parsed as NativeStatusParse.Ok<NativeEngineStatus>).value
    }

    @Test
    fun parsesRestoreObject() {
        val status = status(
            """
            {
              "engine": "mgs-native",
              "api": 1,
              "mode": "restore_dcim",
              "restore": {
                "dry_run": false,
                "count": 3,
                "skipped": 1,
                "conflicts": 2,
                "failed": 0,
                "updated_at": 1765500000,
                "restored": [
                  {"path": "/storage/emulated/0/DCIM/Camera/IMG_1.jpg", "path_hash": "1a2b3c4d",
                   "size": 607616, "at": 1765500001},
                  {"path": "/storage/emulated/0/Pictures/WeiXin/IMG_2.jpg", "path_hash": "5e6f7a8b",
                   "size": 1024, "at": 1765500002}
                ]
              }
            }
            """.trimIndent()
        )
        val restore = status.restore!!
        assertEquals(false, restore.dryRun)
        assertEquals(3L, restore.count)
        assertEquals(1L, restore.skipped)
        assertEquals(2L, restore.conflicts)
        assertEquals(0L, restore.failed)
        assertEquals(1765500000L, restore.updatedAt)
        assertEquals(2, restore.restored.size)
        assertEquals("/storage/emulated/0/DCIM/Camera/IMG_1.jpg", restore.restored[0].path)
        assertEquals("1a2b3c4d", restore.restored[0].pathHash)
        assertEquals(607616L, restore.restored[0].size)
        assertEquals(1765500001L, restore.restored[0].at)
    }

    @Test
    fun missingRestoreObjectMeansNotEnabled() {
        val status = status("""{"engine":"mgs-native","api":1,"mode":"read_only"}""")
        assertNull(status.restore)
    }

    @Test
    fun emptyRestoredListIsNormalInDryRun() {
        val restore = status(
            """{"engine":"mgs-native","api":1,"restore":{"dry_run":true,"count":0,"restored":[]}}"""
        ).restore!!
        assertEquals(true, restore.dryRun)
        assertEquals(0, restore.restored.size)
    }

    @Test
    fun topLevelRestoredIsIgnored() {
        // 合同写死了 path 只在 restore 对象里：顶层即使出现同名字段也不能当数据源
        val restore = status(
            """
            {"engine":"mgs-native","api":1,
             "restored":[{"path":"/storage/emulated/0/DCIM/a.jpg"}],
             "restore":{"count":0,"restored":[]}}
            """.trimIndent()
        ).restore!!
        assertEquals(0, restore.restored.size)
    }

    @Test
    fun toleratesBrokenEntries() {
        val restore = status(
            """
            {"engine":"mgs-native","api":1,
             "restore":{"restored":[1,"x",null,{"path":"/storage/emulated/0/DCIM/a.jpg"},"/storage/emulated/0/b.jpg"]}}
            """.trimIndent()
        ).restore!!
        // 非对象条目直接丢掉；对象条目里 path 缺失也算一条（值为 null），由展示层过滤
        assertEquals(1, restore.restored.size)
        assertEquals("/storage/emulated/0/DCIM/a.jpg", restore.restored[0].path)
    }

    @Test
    fun restoreFieldWithWrongTypeIsTreatedAsAbsent() {
        val restore = status("""{"engine":"mgs-native","api":1,"restore":"oops"}""").restore
        assertNull(restore)
    }
}
