package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameWindowFocusResolverTest {

    private val dexFullscreen = PixelRect(0, 0, 1920, 1080)
    private val dexFreeform = PixelRect(120, 80, 1400, 900)

    @Test
    fun resolve_filtersToTargetDisplayBeforeFallback_fixesUnfilteredIndexZeroBug() {
        // Unfiltered multi-display list where Phone (display 0) is index 0, and Game is topmost on DeX (display 2),
        // with isFocused missing (null) on all tasks.
        val allTasks = listOf(
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 10,
                packageName = "com.dexadvanced.app",
                displayId = 0,
                visible = true,
                explicitFocused = null,
                bounds = PixelRect(0, 0, 1440, 3120),
            ),
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 21,
                packageName = "com.example.game",
                displayId = 2,
                visible = true,
                explicitFocused = null,
                bounds = dexFullscreen,
            ),
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 22,
                packageName = "com.android.chrome",
                displayId = 2,
                visible = true,
                explicitFocused = null,
                bounds = dexFreeform,
            ),
        )

        val res = GameWindowFocusResolver.resolve(
            allTasks = allTasks,
            targetPackageName = "com.example.game",
            targetDisplayId = 2,
        )
        assertNotNull(res.matchedTask)
        assertTrue(res.focused)
        assertEquals("top_visible_on_display", res.reason)
    }

    @Test
    fun resolve_returnsNotFocusedWhenAnotherAppIsOnTopOrExplicitlyFocusedOnSameDisplay() {
        // Case 1: Chrome is in front of Game on DeX display 2 (no explicit isFocused).
        val occludedTasks = listOf(
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 30,
                packageName = "com.android.chrome",
                displayId = 2,
                visible = true,
                explicitFocused = null,
                bounds = dexFreeform,
            ),
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 31,
                packageName = "com.example.game",
                displayId = 2,
                visible = true,
                explicitFocused = null,
                bounds = dexFullscreen,
            ),
        )
        val occluded = GameWindowFocusResolver.resolve(occludedTasks, "com.example.game", 2)
        assertFalse(occluded.focused)
        assertEquals("occluded_by_top_visible_on_display", occluded.reason)

        // Case 2: Side-by-side freeform windows on DeX display 2 where explicit isFocused marks Chrome.
        val sideBySide = listOf(
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 31,
                packageName = "com.example.game",
                displayId = 2,
                visible = true,
                explicitFocused = false,
                windowingMode = GameWindowFocusResolver.WINDOWING_MODE_FREEFORM,
                bounds = PixelRect(0, 0, 960, 1000),
            ),
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 32,
                packageName = "com.android.chrome",
                displayId = 2,
                visible = true,
                explicitFocused = true,
                windowingMode = GameWindowFocusResolver.WINDOWING_MODE_FREEFORM,
                bounds = PixelRect(960, 0, 1920, 1000),
            ),
        )
        val unfocused = GameWindowFocusResolver.resolve(sideBySide, "com.example.game", 2)
        assertFalse(unfocused.focused)
        assertEquals("other_explicit_isFocused_on_display", unfocused.reason)

        // Case 3: Global focused root task on DeX display 2 points to Chrome vs Game.
        val globalOther = GameWindowFocusResolver.resolve(
            allTasks = occludedTasks,
            targetPackageName = "com.example.game",
            targetDisplayId = 2,
            globalFocusedTaskId = 30,
            globalFocusedDisplayId = 2,
            globalFocusedPackage = "com.android.chrome",
        )
        assertFalse(globalOther.focused)
        assertEquals("other_task_focused_on_display", globalOther.reason)

        val globalGame = GameWindowFocusResolver.resolve(
            allTasks = occludedTasks,
            targetPackageName = "com.example.game",
            targetDisplayId = 2,
            globalFocusedTaskId = 31,
            globalFocusedDisplayId = 2,
            globalFocusedPackage = "com.example.game",
        )
        assertTrue(globalGame.focused)
        assertEquals("global_focused_on_display", globalGame.reason)
    }

    @Test
    fun resolve_pausesWhenGameHiddenOrClosed_andDetectsFreeformVsFullscreen() {
        val hidden = listOf(
            GameWindowFocusResolver.TaskSnapshot(
                taskId = 41,
                packageName = "com.example.game",
                displayId = 2,
                visible = false,
                explicitFocused = true,
                bounds = dexFullscreen,
            ),
        )
        val hiddenRes = GameWindowFocusResolver.resolve(hidden, "com.example.game", 2)
        assertFalse(hiddenRes.focused)
        assertEquals("game_not_visible", hiddenRes.reason)

        val closedRes = GameWindowFocusResolver.resolve(emptyList(), "com.example.game", 2)
        assertNull(closedRes.matchedTask)
        assertFalse(closedRes.focused)

        assertFalse(GameWindowFocusResolver.isFreeformWindow(1, dexFullscreen, 1920, 1080))
        assertTrue(GameWindowFocusResolver.isFreeformWindow(GameWindowFocusResolver.WINDOWING_MODE_FREEFORM, dexFullscreen, 1920, 1080))
        assertTrue(GameWindowFocusResolver.isFreeformWindow(1, dexFreeform, 1920, 1080))
    }
}
