package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameDisplayResolverTest {

    private fun display(id: Int, unique: String, name: String, kind: DisplayKind, priority: Int) = LiveDisplayInfo(
        displayId = id,
        uniqueId = unique,
        name = name,
        kind = kind,
        widthPx = 2560,
        heightPx = 1440,
        dpi = 240,
        rotation = 0,
        workArea = PixelRect(0, 0, 2560, 1380),
        stateOn = true,
        dexPriority = priority,
    )

    @Test
    fun activeDex_prefersWiredOverWirelessAndNeverFallsBackToPhone() {
        val phone = display(0, "local:0", "Phone", DisplayKind.PHONE, 0)
        val wireless = display(4, "wifi:1", "Samsung TV", DisplayKind.WIRELESS_DEX, 2)
        val wired = display(2, "hdmi:1", "Dell Monitor", DisplayKind.WIRED_DEX, 3)

        val res = GameDisplayResolver.resolveTargetDisplay(
            TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            listOf(phone, wireless, wired),
        )
        assertEquals(GameDisplayResolver.ResolveStatus.RESOLVED, res.status)
        assertEquals(2, res.display?.displayId)

        // When only phone is online, ACTIVE_DEX reports NO_ACTIVE_DEX instead of silently routing to phone!
        val phoneOnly = GameDisplayResolver.resolveTargetDisplay(
            TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            listOf(phone),
        )
        assertEquals(GameDisplayResolver.ResolveStatus.NO_ACTIVE_DEX, phoneOnly.status)
        assertNull(phoneOnly.display)
    }

    @Test
    fun specificDisplay_matchesByUniqueIdAcrossDisplayIdChanges() {
        val phone = display(0, "local:0", "Phone", DisplayKind.PHONE, 0)
        val reconnected = display(7, "hdmi:dell-4k", "Dell Monitor", DisplayKind.WIRED_DEX, 3)
        val saved = TargetDisplayConfig(
            policy = TargetDisplayPolicy.SPECIFIC_DISPLAY,
            uniqueId = "hdmi:dell-4k",
            displayName = "Dell Monitor",
            kind = DisplayKind.WIRED_DEX,
            lastKnownDisplayId = 2,
        )
        val res = GameDisplayResolver.resolveTargetDisplay(saved, listOf(phone, reconnected))
        assertEquals(GameDisplayResolver.ResolveStatus.RESOLVED, res.status)
        assertEquals(7, res.display?.displayId)
    }
}
