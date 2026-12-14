package com.dexadvanced.phonemirror

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Test

class DexDisplayClassifierTest {
    @Test
    fun ignoresGenericSystemVirtualDisplaysWhenNoDexRunning() {
        assertEquals(
            0,
            DexDisplayClassifier.priorityFor(
                displayId = 7,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_VIRTUAL,
                state = Display.STATE_ON,
                name = "CocktailBarVirtualDisplay",
                ownerPackageName = "com.samsung.android.app.cocktailbarservice",
            ),
        )
        assertEquals(
            0,
            DexDisplayClassifier.priorityFor(
                displayId = 9,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_VIRTUAL,
                state = Display.STATE_ON,
                name = "OverlayScreenCapture",
                ownerPackageName = "com.android.systemui",
            ),
        )
    }

    @Test
    fun detectsWiredWirelessAndDexWebDisplays() {
        assertEquals(
            3,
            DexDisplayClassifier.priorityFor(
                displayId = 2,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_EXTERNAL,
                state = Display.STATE_ON,
                name = "HDMI",
                ownerPackageName = "",
            ),
        )
        assertEquals(
            2,
            DexDisplayClassifier.priorityFor(
                displayId = 3,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_WIFI,
                state = Display.STATE_ON,
                name = "DeX Web 12ab",
                ownerPackageName = "android",
            ),
        )
        assertEquals(
            1,
            DexDisplayClassifier.priorityFor(
                displayId = 4,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_VIRTUAL,
                state = Display.STATE_ON,
                name = "DeX Web desktop",
                ownerPackageName = "com.dexadvanced.app",
            ),
        )
    }

    @Test
    fun ignoresOffDisplaysAndOwnPhoneMirrorDisplay() {
        assertEquals(
            0,
            DexDisplayClassifier.priorityFor(
                displayId = 2,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_EXTERNAL,
                state = Display.STATE_OFF,
                name = "HDMI",
                ownerPackageName = "",
            ),
        )
        assertEquals(
            0,
            DexDisplayClassifier.priorityFor(
                displayId = 10,
                ownMirrorDisplayId = 10,
                type = DexDisplayClassifier.TYPE_VIRTUAL,
                state = Display.STATE_ON,
                name = "DeX Web desktop",
                ownerPackageName = "",
            ),
        )
        assertEquals(
            0,
            DexDisplayClassifier.priorityFor(
                displayId = 2,
                ownMirrorDisplayId = -1,
                type = DexDisplayClassifier.TYPE_EXTERNAL,
                state = Display.STATE_ON,
                name = "HDMI Mirror",
                ownerPackageName = "",
                layerStack = 0,
                defaultLayerStack = 0,
            ),
        )
    }
}
