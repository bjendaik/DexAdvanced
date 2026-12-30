package com.dexadvanced.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceDisplayResolverTest {

    private val phone = LiveDisplayInfo(
        displayId = 0,
        uniqueId = "local:0",
        name = "Built-in Screen",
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

    private val wiredDex = LiveDisplayInfo(
        displayId = 7,
        uniqueId = "local:4619827677550801152",
        name = "DELL U2723QE",
        kind = DisplayKind.WIRED_DEX,
        widthPx = 2560,
        heightPx = 1440,
        dpi = 240,
        rotation = 0,
        workArea = PixelRect(0, 0, 2560, 1384),
        workAreaSource = "insets_source",
        stateOn = true,
        dexPriority = 3,
    )

    private val wirelessDex = LiveDisplayInfo(
        displayId = 12,
        uniqueId = "wifi:aa:bb:cc:dd:ee:ff",
        name = "Samsung QLED TV",
        kind = DisplayKind.WIRELESS_DEX,
        widthPx = 1920,
        heightPx = 1080,
        dpi = 160,
        rotation = 0,
        workArea = PixelRect(0, 0, 1920, 1024),
        workAreaSource = "insets_source",
        stateOn = true,
        dexPriority = 2,
    )

    @Test
    fun activeDexPrefersWiredOverWirelessAndNeverFallsBackToPhone() {
        val both = WorkspaceDisplayResolver.resolveTargetDisplay(
            TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            listOf(phone, wirelessDex, wiredDex),
        )
        assertEquals(WorkspaceDisplayResolver.ResolveStatus.RESOLVED, both.status)
        assertEquals(wiredDex.displayId, both.display?.displayId)

        val phoneOnly = WorkspaceDisplayResolver.resolveTargetDisplay(
            TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            listOf(phone),
        )
        assertEquals(WorkspaceDisplayResolver.ResolveStatus.NO_ACTIVE_DEX, phoneOnly.status)
        assertNull(phoneOnly.display)
    }

    @Test
    fun specificDisplayMatchesByStableUniqueIdEvenAfterDisplayIdChanges() {
        val saved = TargetDisplayConfig(
            policy = TargetDisplayPolicy.SPECIFIC_DISPLAY,
            uniqueId = wiredDex.uniqueId,
            displayName = wiredDex.name,
            kind = DisplayKind.WIRED_DEX,
            lastKnownDisplayId = 2, // Old volatile displayId before reconnect
            lastWidthPx = 2560,
            lastHeightPx = 1440,
        )
        val reconnected = wiredDex.copy(displayId = 19)
        val outcome = WorkspaceDisplayResolver.resolveTargetDisplay(saved, listOf(phone, reconnected))
        assertEquals(WorkspaceDisplayResolver.ResolveStatus.RESOLVED, outcome.status)
        assertEquals(19, outcome.display?.displayId)
        assertEquals("unique_id", outcome.matchedBy)
    }

    @Test
    fun disconnectedSpecificDisplayNeverAutoFallsBackToPhone() {
        val saved = WorkspaceDisplayResolver.toConfig(wiredDex)
        val outcome = WorkspaceDisplayResolver.resolveTargetDisplay(saved, listOf(phone, wirelessDex))
        assertEquals(WorkspaceDisplayResolver.ResolveStatus.TARGET_DISCONNECTED, outcome.status)
        assertNull(outcome.display)
    }

    @Test
    fun classifierFiltersMirrorOnlyAndPhoneMirrorVirtualDisplays() {
        // Mirror display sharing Display 0 layerStack is rejected
        assertNull(
            WorkspaceDisplayResolver.classifyDisplay(
                displayId = 3,
                type = WorkspaceDisplayResolver.TYPE_EXTERNAL,
                stateOn = true,
                name = "HDMI",
                ownerPackageName = "",
                layerStack = 0,
                defaultLayerStack = 0,
            ),
        )
        // PhoneMirror virtual display is rejected
        assertNull(
            WorkspaceDisplayResolver.classifyDisplay(
                displayId = 5,
                type = WorkspaceDisplayResolver.TYPE_VIRTUAL,
                stateOn = true,
                name = "PhoneMirrorVirtual",
                ownerPackageName = "com.dexadvanced.app",
                layerStack = 5,
                defaultLayerStack = 0,
            ),
        )
        // DeX Web virtual display is accepted
        val virtual = WorkspaceDisplayResolver.classifyDisplay(
            displayId = 6,
            type = WorkspaceDisplayResolver.TYPE_VIRTUAL,
            stateOn = true,
            name = "DeX Web Desktop",
            ownerPackageName = "com.dexadvanced.app",
            layerStack = 6,
            defaultLayerStack = 0,
        )
        assertEquals(DisplayKind.VIRTUAL, virtual?.first)
    }
}
