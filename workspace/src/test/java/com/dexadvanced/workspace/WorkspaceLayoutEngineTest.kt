package com.dexadvanced.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceLayoutEngineTest {

    private fun sampleApps(count: Int): List<WorkspaceAppEntry> =
        (1..count).map { i ->
            WorkspaceAppEntry(
                packageName = "com.example.app$i",
                className = "com.example.app$i.MainActivity",
                label = "App $i",
            )
        }

    @Test
    fun allSixLayoutsProduceValidNonOverlappingSlots() {
        val workArea = PixelRect(left = 0, top = 0, right = 1920, bottom = 1024) // 56px DeX taskbar excluded

        // 1. Fullscreen
        val fullPlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.FULLSCREEN, sampleApps(1))
        assertEquals(1, fullPlan.slots.size)
        assertFalse(fullPlan.hasOverflow)
        assertEquals(PixelRect(0, 0, 1920, 1024), WorkspaceLayoutEngine.toPixelRect(fullPlan.slots[0].normalizedRect, workArea))

        // 2. Two columns
        val twoPlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.TWO_COLUMNS, sampleApps(2))
        assertEquals(2, twoPlan.slots.size)
        assertEquals(PixelRect(0, 0, 960, 1024), WorkspaceLayoutEngine.toPixelRect(twoPlan.slots[0].normalizedRect, workArea))
        assertEquals(PixelRect(960, 0, 1920, 1024), WorkspaceLayoutEngine.toPixelRect(twoPlan.slots[1].normalizedRect, workArea))

        // 3. Three columns
        val threePlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.THREE_COLUMNS, sampleApps(3))
        assertEquals(3, threePlan.slots.size)
        assertEquals(PixelRect(0, 0, 640, 1024), WorkspaceLayoutEngine.toPixelRect(threePlan.slots[0].normalizedRect, workArea))
        assertEquals(PixelRect(640, 0, 1280, 1024), WorkspaceLayoutEngine.toPixelRect(threePlan.slots[1].normalizedRect, workArea))
        assertEquals(PixelRect(1280, 0, 1920, 1024), WorkspaceLayoutEngine.toPixelRect(threePlan.slots[2].normalizedRect, workArea))

        // 4. One main (60%), two secondary (40% stacked vertically)
        val mainSubPlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.ONE_MAIN_TWO_SECONDARY, sampleApps(3))
        assertEquals(3, mainSubPlan.slots.size)
        assertEquals(PixelRect(0, 0, 1152, 1024), WorkspaceLayoutEngine.toPixelRect(mainSubPlan.slots[0].normalizedRect, workArea))
        assertEquals(PixelRect(1152, 0, 1920, 512), WorkspaceLayoutEngine.toPixelRect(mainSubPlan.slots[1].normalizedRect, workArea))
        assertEquals(PixelRect(1152, 512, 1920, 1024), WorkspaceLayoutEngine.toPixelRect(mainSubPlan.slots[2].normalizedRect, workArea))

        // 5. Four windows (2x2)
        val fourPlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.FOUR_WINDOWS, sampleApps(4))
        assertEquals(4, fourPlan.slots.size)
        assertEquals(PixelRect(0, 0, 960, 512), WorkspaceLayoutEngine.toPixelRect(fourPlan.slots[0].normalizedRect, workArea))
        assertEquals(PixelRect(960, 0, 1920, 512), WorkspaceLayoutEngine.toPixelRect(fourPlan.slots[1].normalizedRect, workArea))
        assertEquals(PixelRect(0, 512, 960, 1024), WorkspaceLayoutEngine.toPixelRect(fourPlan.slots[2].normalizedRect, workArea))
        assertEquals(PixelRect(960, 512, 1920, 1024), WorkspaceLayoutEngine.toPixelRect(fourPlan.slots[3].normalizedRect, workArea))

        // 6. Custom handles arbitrary count without overflow
        val customPlan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.CUSTOM, sampleApps(5))
        assertEquals(5, customPlan.slots.size)
        assertFalse(customPlan.hasOverflow)
    }

    @Test
    fun overflowIsExplicitlyDetectedAndNeverSilentlyDropped() {
        val plan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.TWO_COLUMNS, sampleApps(4))
        assertTrue(plan.hasOverflow)
        assertEquals(2, plan.assignedApps.size)
        assertEquals(2, plan.overflowApps.size)
        assertEquals("com.example.app3", plan.overflowApps[0].packageName)
        assertEquals("com.example.app4", plan.overflowApps[1].packageName)
    }

    @Test
    fun customMoveAndResizeStayStrictlyInsideWorkArea() {
        val start = NormalizedRect(0.2f, 0.2f, 0.6f, 0.6f)
        val movedFarRight = WorkspaceLayoutEngine.moveCustomRect(start, dxFrac = 0.9f, dyFrac = -0.5f)
        assertEquals(0.6f, movedFarRight.left, 0.001f)
        assertEquals(1.0f, movedFarRight.right, 0.001f)
        assertEquals(0.0f, movedFarRight.top, 0.001f)
        assertEquals(0.4f, movedFarRight.bottom, 0.001f)

        val shrunkTooSmall = WorkspaceLayoutEngine.resizeCustomRect(start, dRightFrac = -0.8f, dBottomFrac = -0.8f)
        assertTrue(shrunkTooSmall.width >= WorkspaceLayoutEngine.MIN_CUSTOM_FRACTION - 0.001f)
        assertTrue(shrunkTooSmall.height >= WorkspaceLayoutEngine.MIN_CUSTOM_FRACTION - 0.001f)

        val workArea = PixelRect(40, 24, 2560, 1380)
        val pixel = WorkspaceLayoutEngine.toPixelRect(movedFarRight, workArea)
        assertTrue(pixel.left >= workArea.left)
        assertTrue(pixel.top >= workArea.top)
        assertTrue(pixel.right <= workArea.right)
        assertTrue(pixel.bottom <= workArea.bottom)
    }

    @Test
    fun slotAssignmentSwapsCleanly() {
        val apps = sampleApps(2)
        val swapped = WorkspaceLayoutEngine.assignAppToSlot(
            WindowLayoutType.TWO_COLUMNS,
            apps,
            targetSlotIndex = 0,
            appComponentKey = apps[1].componentKey,
        )
        val plan = WorkspaceLayoutEngine.buildPlan(WindowLayoutType.TWO_COLUMNS, swapped)
        assertEquals(apps[1].componentKey, plan.slots[0].app?.componentKey)
        assertEquals(apps[0].componentKey, plan.slots[1].app?.componentKey)
    }

    @Test
    fun normalizeFromPixelRectAdaptsAcrossResolutions() {
        val work1080 = PixelRect(0, 0, 1920, 1024)
        val norm = WorkspaceLayoutEngine.normalizeFromPixelRect(PixelRect(0, 0, 960, 1024), work1080)
        assertNotNull(norm)
        assertEquals(0f, norm!!.left, 0.001f)
        assertEquals(0.5f, norm.right, 0.001f)

        // Apply saved normalized bounds onto a 2560x1440 monitor with 60px taskbar
        val work1440 = PixelRect(0, 0, 2560, 1380)
        val adapted = WorkspaceLayoutEngine.toPixelRect(norm, work1440)
        assertEquals(PixelRect(0, 0, 1280, 1380), adapted)
    }
}
