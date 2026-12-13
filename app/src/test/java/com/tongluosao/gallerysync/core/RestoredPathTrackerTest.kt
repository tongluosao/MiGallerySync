package com.tongluosao.gallerysync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 恢复路径去重：/status 每 2 秒把同一批 restored[] 再报一遍，这里只放新路径过去。
 */
class RestoredPathTrackerTest {

    @Test
    fun returnsOnlyNewPathsAcrossPolls() {
        val tracker = RestoredPathTracker()
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera/a.jpg", "/storage/emulated/0/DCIM/Camera/b.jpg"),
            tracker.newPaths(
                listOf("/storage/emulated/0/DCIM/Camera/a.jpg", "/storage/emulated/0/DCIM/Camera/b.jpg")
            )
        )
        // 同一批再来一次：不该重复扫
        assertEquals(
            emptyList<String>(),
            tracker.newPaths(
                listOf("/storage/emulated/0/DCIM/Camera/b.jpg", "/storage/emulated/0/DCIM/Camera/a.jpg")
            )
        )
        // 只多了一条新的：只交新的那一条
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera/c.jpg"),
            tracker.newPaths(
                listOf(
                    "/storage/emulated/0/DCIM/Camera/a.jpg",
                    "/storage/emulated/0/DCIM/Camera/c.jpg"
                )
            )
        )
        assertEquals(3, tracker.size())
    }

    @Test
    fun filtersValuesThatAreNotMediaPaths() {
        val tracker = RestoredPathTracker()
        val fresh = tracker.newPaths(
            listOf(
                null,
                "",
                "   ",
                "DCIM/Camera/relative.jpg",
                "/data/data/com.miui.gallery/files/mgs/restore_ledger.jsonl",
                "/storage/emulated/0/DCIM/Camera/ok.jpg",
                "/storage/emulated/0/DCIM/Camera/" + "x".repeat(5000)
            )
        )
        assertEquals(listOf("/storage/emulated/0/DCIM/Camera/ok.jpg"), fresh)
    }

    @Test
    fun rejectsTraversalAndControlCharacters() {
        assertFalse(RestoredPathTracker.isScannable("/storage/emulated/0/../data/x.jpg"))
        assertFalse(RestoredPathTracker.isScannable("/storage/emulated/0/DCIM/a\nb.jpg"))
        assertFalse(RestoredPathTracker.isScannable("/storage/emulated/0/DCIM/a\u0000b.jpg"))
        assertTrue(RestoredPathTracker.isScannable("/storage/emulated/0/DCIM/Camera/a.jpg"))
        // 前后空白按 trim 后再判断，不因为一个空格丢掉一张真图
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera/a.jpg"),
            RestoredPathTracker().newPaths(listOf("  /storage/emulated/0/DCIM/Camera/a.jpg  "))
        )
    }

    @Test
    fun evictsOldestWhenOverCapacity() {
        val tracker = RestoredPathTracker(capacity = 2)
        tracker.newPaths(listOf("/storage/a", "/storage/b"))
        assertEquals(emptyList<String>(), tracker.newPaths(listOf("/storage/a")))
        // 超出容量后最早的那条被忘掉，允许它重新出现（用户删了再恢复时能补扫一次）
        tracker.newPaths(listOf("/storage/c"))
        assertEquals(listOf("/storage/a"), tracker.newPaths(listOf("/storage/a")))
        assertEquals(2, tracker.size())
        tracker.clear()
        assertEquals(0, tracker.size())
    }
}
