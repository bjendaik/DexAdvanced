package com.dexadvanced.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceLauncherPreflightTest {

    private val dexDisplay = LiveDisplayInfo(
        displayId = 4,
        uniqueId = "local:12345",
        name = "DELL U2723QE",
        kind = DisplayKind.WIRED_DEX,
        widthPx = 1920,
        heightPx = 1080,
        dpi = 160,
        rotation = 0,
        workArea = PixelRect(0, 0, 1920, 1024),
        workAreaSource = "insets_source",
        stateOn = true,
        dexPriority = 3,
    )

    private val phoneDisplay = LiveDisplayInfo(
        displayId = 0,
        uniqueId = "local:0",
        name = "Built-in",
        kind = DisplayKind.PHONE,
        widthPx = 1440,
        heightPx = 3120,
        dpi = 560,
        rotation = 0,
        workArea = PixelRect(0, 96, 1440, 3000),
        workAreaSource = "insets_source",
        stateOn = true,
        dexPriority = 0,
    )

    private fun app(n: Int) = WorkspaceAppEntry("com.example.a$n", "com.example.a$n.Main", "App $n")

    @Test
    fun blocksEmptyProfile() {
        val profile = WorkspaceProfile(name = "Empty", apps = emptyList())
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.NoApps)
    }

    @Test
    fun blocksLayoutOverflowBeforeLaunch() {
        val profile = WorkspaceProfile(
            name = "Overflow",
            apps = listOf(app(1), app(2), app(3)),
            layoutType = WindowLayoutType.TWO_COLUMNS,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.LayoutOverflow)
        val overflow = result as WorkspaceLauncher.LaunchPreflightResult.LayoutOverflow
        assertEquals(3, overflow.appCount)
        assertEquals(2, overflow.slotCount)
    }

    @Test
    fun blocksWhenShizukuNotReady() {
        val profile = WorkspaceProfile(
            name = "Work",
            apps = listOf(app(1), app(2)),
            layoutType = WindowLayoutType.TWO_COLUMNS,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = false, activeDisplays = listOf(dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.ShizukuRequired)
    }

    @Test
    fun blocksWhenDexDisconnectedInsteadOfFallingBackToPhone() {
        val profile = WorkspaceProfile(
            name = "Work",
            apps = listOf(app(1), app(2)),
            targetDisplay = TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            layoutType = WindowLayoutType.TWO_COLUMNS,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(phoneDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.DisplayUnavailable)
        val unavailable = result as WorkspaceLauncher.LaunchPreflightResult.DisplayUnavailable
        assertEquals(WorkspaceDisplayResolver.ResolveStatus.NO_ACTIVE_DEX, unavailable.status)
    }

    @Test
    fun readyWhenProfileShizukuAndDisplayAreValid() {
        val profile = WorkspaceProfile(
            name = "Work",
            apps = listOf(app(1), app(2)),
            targetDisplay = WorkspaceDisplayResolver.toConfig(dexDisplay),
            layoutType = WindowLayoutType.TWO_COLUMNS,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(phoneDisplay, dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.Ready)
        val ready = result as WorkspaceLauncher.LaunchPreflightResult.Ready
        assertEquals(4, ready.targetDisplay.displayId)
        assertEquals(2, ready.plan.assignedApps.size)
    }

    @Test
    fun blocksLegacyProfileExceedingMaxAppsBeforeLaunch() {
        val profile = WorkspaceProfile(
            name = "Legacy 6",
            apps = (1..6).map { app(it) },
            targetDisplay = WorkspaceDisplayResolver.toConfig(dexDisplay),
            layoutType = WindowLayoutType.CUSTOM,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.AppLimitExceeded)
        val exceeded = result as WorkspaceLauncher.LaunchPreflightResult.AppLimitExceeded
        assertEquals(6, exceeded.appCount)
        assertEquals(MAX_APPS_PER_PROFILE, exceeded.maxAllowed)
    }

    @Test
    fun allowsFiveAppsInCustomLayoutAndRecommendsCustomForFiveApps() {
        assertEquals(WindowLayoutType.CUSTOM, WorkspaceLayoutEngine.recommendedLayoutForCount(MAX_APPS_PER_PROFILE))

        val profile = WorkspaceProfile(
            name = "Five Custom",
            apps = (1..MAX_APPS_PER_PROFILE).map { app(it) },
            targetDisplay = WorkspaceDisplayResolver.toConfig(dexDisplay),
            layoutType = WindowLayoutType.CUSTOM,
        )
        val result = WorkspaceLauncher.evaluatePreflight(profile, shizukuReady = true, activeDisplays = listOf(dexDisplay))
        assertTrue(result is WorkspaceLauncher.LaunchPreflightResult.Ready)
        val ready = result as WorkspaceLauncher.LaunchPreflightResult.Ready
        assertEquals(MAX_APPS_PER_PROFILE, ready.plan.assignedApps.size)
    }
}
