package com.tongluosao.gallerysync.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PageMotionTest {
    @Test fun everyChildHasForwardAndReturnMotion() {
        for (child in Screen.entries) {
            val parent = child.parent ?: continue
            assertEquals(PageMotion.FORWARD, pageMotion(parent, child))
            assertEquals(PageMotion.BACK, pageMotion(child, parent))
        }
    }

    @Test fun tabsUseCrossfadeAndSecondarySlimCanReturnToAdvanced() {
        val tabs = Screen.entries.filter { it.parent == null }
        for (from in tabs) for (to in tabs) assertEquals(PageMotion.TAB, pageMotion(from, to))
        assertEquals(PageMotion.FORWARD, pageMotion(Screen.ADVANCED, Screen.NATIVE_SLIM))
        assertEquals(PageMotion.BACK, pageMotion(Screen.NATIVE_SLIM, Screen.ADVANCED))
    }
}
