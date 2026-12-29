package com.dexadvanced.cursorfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxPolicyTest {

    @Suppress("unused")
    private object FakeFramework {
        @JvmStatic
        fun semSetDefaultPointerIcon(toolType: Int, icon: String?) {}

        fun setDefaultPointerIcon(toolType: Int, icon: String?, forced: Boolean) {}

        fun setDefaultPointerIcon(toolType: Int, icon: String?) {}

        fun getDefaultPointerIcon(): String? = null
    }

    @Test
    fun arrowGeometryAndHotspotFitInside64x64WithBorderMargin() {
        val vertices = CursorBitmapFactory.arrowVertices()
        assertTrue("Arrow polygon needs at least 5 vertices", vertices.size >= 5)
        val tip = vertices.first()
        assertEquals(CursorBitmapFactory.HOTSPOT_X, tip.first, 0.001f)
        assertEquals(CursorBitmapFactory.HOTSPOT_Y, tip.second, 0.001f)

        val margin = CursorBitmapFactory.BORDER_STROKE_WIDTH_PX / 2f
        for ((x, y) in vertices) {
            assertTrue("x=$x clipped on left", x >= margin)
            assertTrue("y=$y clipped on top", y >= margin)
            assertTrue("x=$x clipped on right", x <= CursorBitmapFactory.CURSOR_SIZE_PX - margin)
            assertTrue("y=$y clipped on bottom", y <= CursorBitmapFactory.CURSOR_SIZE_PX - margin)
        }
    }

    @Test
    fun overwriteGuardAllowsStockSamsungDefaults() {
        val none = CursorFxPolicy.PointerIconSnapshot(present = false)
        val arrow = CursorFxPolicy.PointerIconSnapshot(present = true, type = CursorFxPolicy.TYPE_ARROW)
        val samsungDefault = CursorFxPolicy.PointerIconSnapshot(present = true, type = 10121)

        assertEquals(
            CursorFxPolicy.GuardDecision.Allow,
            CursorFxPolicy.evaluateOverwriteGuard(none, none, alreadyOwnedByUs = false),
        )
        assertEquals(
            CursorFxPolicy.GuardDecision.Allow,
            CursorFxPolicy.evaluateOverwriteGuard(arrow, none, alreadyOwnedByUs = false),
        )
        assertEquals(
            CursorFxPolicy.GuardDecision.Allow,
            CursorFxPolicy.evaluateOverwriteGuard(samsungDefault, none, alreadyOwnedByUs = false),
        )
    }

    @Test
    fun overwriteGuardBlocksExternalCustomOrForcedCursor() {
        val none = CursorFxPolicy.PointerIconSnapshot(present = false)
        val externalCustom = CursorFxPolicy.PointerIconSnapshot(
            present = true,
            type = CursorFxPolicy.TYPE_CUSTOM,
            hasBitmap = true,
            bitmapWidth = 48,
            bitmapHeight = 48,
        )
        val externalCrosshair = CursorFxPolicy.PointerIconSnapshot(present = true, type = 1007)

        val blockedCustom = CursorFxPolicy.evaluateOverwriteGuard(externalCustom, none, alreadyOwnedByUs = false)
        assertTrue(blockedCustom is CursorFxPolicy.GuardDecision.Block)
        assertEquals("EXTERNAL_DEFAULT_CURSOR", (blockedCustom as CursorFxPolicy.GuardDecision.Block).reasonCode)

        val blockedForced = CursorFxPolicy.evaluateOverwriteGuard(none, externalCrosshair, alreadyOwnedByUs = false)
        assertTrue(blockedForced is CursorFxPolicy.GuardDecision.Block)
        assertEquals("EXTERNAL_FORCED_CURSOR", (blockedForced as CursorFxPolicy.GuardDecision.Block).reasonCode)

        // When our own POC session already owns the custom cursor, re-triggering is allowed.
        assertEquals(
            CursorFxPolicy.GuardDecision.Allow,
            CursorFxPolicy.evaluateOverwriteGuard(externalCustom, none, alreadyOwnedByUs = true),
        )
    }

    @Test
    fun autoRestoreRespectsExternalTakeover() {
        val none = CursorFxPolicy.PointerIconSnapshot(present = false)
        val ourCustom = CursorFxPolicy.PointerIconSnapshot(
            present = true,
            type = CursorFxPolicy.TYPE_CUSTOM,
            hasBitmap = true,
            equalsExpected = true,
        )
        val otherAppIcon = CursorFxPolicy.PointerIconSnapshot(
            present = true,
            type = 1007,
            equalsExpected = false,
        )

        assertTrue(
            CursorFxPolicy.shouldAutoRestore(
                currentDefault = ourCustom,
                currentForced = none,
                sessionOwnedByUs = true,
                matchesOurCustomIcon = true,
            ),
        )
        assertFalse(
            CursorFxPolicy.shouldAutoRestore(
                currentDefault = otherAppIcon,
                currentForced = none,
                sessionOwnedByUs = true,
                matchesOurCustomIcon = false,
            ),
        )
        assertFalse(
            CursorFxPolicy.shouldAutoRestore(
                currentDefault = ourCustom,
                currentForced = none,
                sessionOwnedByUs = false,
                matchesOurCustomIcon = true,
            ),
        )
    }

    @Test
    fun reflectionSignatureSelectorPicksPreferredArity() {
        val methods = FakeFramework::class.java.declaredMethods

        val sem = CursorFxPolicy.selectMethod(
            methods = methods,
            name = "semSetDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int", "java.lang.String")),
            requireStatic = true,
        )
        assertNotNull(sem)
        assertEquals(2, sem!!.parameterCount)

        val threeArg = CursorFxPolicy.selectMethod(
            methods = methods,
            name = "setDefaultPointerIcon",
            preferredParamTypeNames = listOf(
                listOf("int", "java.lang.String", "boolean"),
                listOf("int", "java.lang.String"),
            ),
            requireStatic = false,
        )
        assertNotNull(threeArg)
        assertEquals(3, threeArg!!.parameterCount)

        val zeroArgGetter = CursorFxPolicy.selectMethod(
            methods = methods,
            name = "getDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int"), emptyList()),
            requireStatic = false,
        )
        assertNotNull(zeroArgGetter)
        assertEquals(0, zeroArgGetter!!.parameterCount)

        val missing = CursorFxPolicy.selectMethod(
            methods = methods,
            name = "nonExistentMethod",
            preferredParamTypeNames = listOf(emptyList()),
        )
        assertNull(missing)
    }

    @Test
    fun serviceReplyRoundTripPreservesFieldsAndMultilineDiagnostics() {
        val original = CursorFxPolicy.ServiceReply(
            ok = true,
            code = "APPLIED_VERIFIED",
            active = true,
            apiUsed = "IInputManager.setDefaultPointerIcon(int,PointerIcon,boolean)",
            binderStatus = "alive",
            readbackBefore = "default=null | forced=null",
            readbackAfter = "default=type=-1,bmp=64x64,hot=(6.0,6.0),matchesApplied=true | forced=null",
            bitmapVerified = true,
            cursorPos = "(960.0, 540.0)@display#2",
            remainingMs = 14_600L,
            detail = "Applied cleanly",
            diagnostics = "line1=ok\nline2=detail",
        )
        val encoded = original.encode()
        val decoded = CursorFxPolicy.ServiceReply.decode(encoded)
        assertEquals(original, decoded)
        assertEquals(15, CursorFxPolicy.remainingSeconds(decoded.remainingMs))
        assertEquals(0, CursorFxPolicy.remainingSeconds(0L))
    }
}
