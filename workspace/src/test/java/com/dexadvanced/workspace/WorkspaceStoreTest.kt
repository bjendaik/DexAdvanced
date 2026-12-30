package com.dexadvanced.workspace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceStoreTest {

    @Test
    fun emptyStateContainsNoFakeProfiles() {
        val decoded = WorkspaceStore.decodeState("")
        assertTrue(decoded.profiles.isEmpty())
        assertNull(decoded.selectedProfileId)
    }

    @Test
    fun createUpdateDuplicateDeleteAndSelectionPersistAcrossRoundTrip() {
        val (s1, p1) = WorkspaceStore.createProfile(WorkspaceStoreState(), "Work", WorkspaceIcon.WORK, nowMs = 1000L)
        assertEquals(1, s1.profiles.size)
        assertEquals(p1.id, s1.selectedProfileId)

        val withApps = WorkspaceStore.addAppsToProfile(
            p1,
            listOf(
                InstalledAppInfo("com.example.browser", "com.example.browser.Main", "Browser"),
                InstalledAppInfo("com.example.notes", "com.example.notes.NotesActivity", "Notes"),
                // Duplicate entry must be ignored
                InstalledAppInfo("com.example.browser", "com.example.browser.Main", "Browser Renamed"),
            ),
        )
        assertEquals(2, withApps.apps.size)

        val s2 = WorkspaceStore.updateProfile(
            s1,
            withApps.copy(
                layoutType = WindowLayoutType.ONE_MAIN_TWO_SECONDARY,
                targetDisplay = TargetDisplayConfig(
                    policy = TargetDisplayPolicy.SPECIFIC_DISPLAY,
                    uniqueId = "local:4619827677550801152",
                    displayName = "DELL U2723QE",
                    kind = DisplayKind.WIRED_DEX,
                    lastKnownDisplayId = 4,
                    lastWidthPx = 2560,
                    lastHeightPx = 1440,
                ),
            ),
            nowMs = 2000L,
        )

        val dupPair = WorkspaceStore.duplicateProfile(s2, p1.id, "Work (Copy)", nowMs = 3000L)
        assertNotNull(dupPair)
        val (s3, p2) = dupPair!!
        assertEquals(2, s3.profiles.size)
        assertNotEquals(p1.id, p2.id)
        assertEquals(p2.id, s3.selectedProfileId)
        assertEquals(2, p2.apps.size)
        assertEquals(WindowLayoutType.ONE_MAIN_TWO_SECONDARY, p2.layoutType)

        // Round-trip encode/decode
        val encoded = WorkspaceStore.encodeState(s3).toString()
        val decoded = WorkspaceStore.decodeState(encoded)
        assertEquals(2, decoded.profiles.size)
        assertEquals(p2.id, decoded.selectedProfileId)
        assertEquals("local:4619827677550801152", decoded.profiles[0].targetDisplay.uniqueId)
        assertEquals("com.example.notes", decoded.profiles[0].apps[1].packageName)

        // Delete selected profile falls back to remaining profile
        val s4 = WorkspaceStore.deleteProfile(decoded, p2.id)
        assertEquals(1, s4.profiles.size)
        assertEquals(p1.id, s4.selectedProfileId)

        // Delete last profile clears selection cleanly
        val s5 = WorkspaceStore.deleteProfile(s4, p1.id)
        assertTrue(s5.profiles.isEmpty())
        assertNull(s5.selectedProfileId)
    }

    @Test
    fun reorderAndRemoveAppsPreservesIdentity() {
        val (_, profile) = WorkspaceStore.createProfile(WorkspaceStoreState(), "Coding", WorkspaceIcon.CODE)
        val populated = WorkspaceStore.addAppsToProfile(
            profile,
            listOf(
                InstalledAppInfo("pkg.a", "pkg.a.Main", "App A"),
                InstalledAppInfo("pkg.b", "pkg.b.Main", "App B"),
                InstalledAppInfo("pkg.c", "pkg.c.Main", "App C"),
            ),
        ).copy(layoutType = WindowLayoutType.THREE_COLUMNS)

        val reordered = WorkspaceStore.reorderApp(populated, 2, 0)
        assertEquals(listOf("pkg.c", "pkg.a", "pkg.b"), reordered.apps.map { it.packageName })
        assertEquals(listOf(0, 1, 2), reordered.apps.map { it.slotIndex })

        val removed = WorkspaceStore.removeAppFromProfile(reordered, "pkg.a/pkg.a.Main")
        assertEquals(listOf("pkg.c", "pkg.b"), removed.apps.map { it.packageName })
    }

    @Test
    fun schemaMigrationV1ToV2PreservesProfilesAndDefaultsAutoLaunchOff() {
        val v1Json = """
            {
              "schemaVersion": 1,
              "selectedProfileId": "p-work",
              "profiles": [
                {
                  "id": "p-work",
                  "name": "Work",
                  "icon": "work",
                  "layoutType": "two_columns",
                  "targetDisplay": { "policy": "active_dex" },
                  "apps": [
                    { "packageName": "com.android.settings", "className": "com.android.settings.Settings", "label": "Settings" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val decoded = WorkspaceStore.decodeState(v1Json)
        assertEquals(WorkspaceStoreState.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals(1, decoded.profiles.size)
        assertEquals("p-work", decoded.selectedProfileId)
        assertNull(decoded.autoLaunchProfileId)
        assertEquals(1, decoded.profiles[0].apps.size)
    }

    @Test
    fun autoLaunchToggleIsStrictlyExclusiveAndHandledOnDuplicateAndDelete() {
        val (s1, work) = WorkspaceStore.createProfile(WorkspaceStoreState(), "Work", WorkspaceIcon.WORK)
        val (s2, media) = WorkspaceStore.createProfile(s1, "Media", WorkspaceIcon.MEDIA)
        assertNull(s2.autoLaunchProfileId)

        // Enable Work
        val s3 = WorkspaceStore.setAutoLaunchProfile(s2, work.id, enabled = true)
        assertEquals(work.id, s3.autoLaunchProfileId)
        // Switching toggle does NOT change selectedProfileId (Media stays selected)
        assertEquals(media.id, s3.selectedProfileId)

        // Enable Media -> Work automatically turns OFF, Media becomes active
        val s4 = WorkspaceStore.setAutoLaunchProfile(s3, media.id, enabled = true)
        assertEquals(media.id, s4.autoLaunchProfileId)

        // Duplicate Media -> copy is OFF by default; Media keeps autoLaunchProfileId
        val dup = WorkspaceStore.duplicateProfile(s4, media.id, "Media (Copy)")!!
        assertEquals(media.id, dup.first.autoLaunchProfileId)
        assertNotEquals(dup.second.id, dup.first.autoLaunchProfileId)

        // Round-trip encode/decode preserves autoLaunchProfileId
        val roundTrip = WorkspaceStore.decodeState(WorkspaceStore.encodeState(dup.first).toString())
        assertEquals(media.id, roundTrip.autoLaunchProfileId)

        // Delete Media -> autoLaunchProfileId cleared
        val s5 = WorkspaceStore.deleteProfile(roundTrip, media.id)
        assertNull(s5.autoLaunchProfileId)

        // Turning OFF clears autoLaunchProfileId
        val s6 = WorkspaceStore.setAutoLaunchProfile(s5, work.id, enabled = true)
        assertEquals(work.id, s6.autoLaunchProfileId)
        val s7 = WorkspaceStore.setAutoLaunchProfile(s6, work.id, enabled = false)
        assertNull(s7.autoLaunchProfileId)
    }

    @Test
    fun addAppsToProfileEnforcesMaxAppsLimitWithoutCountingExistingApps() {
        val (_, profile) = WorkspaceStore.createProfile(WorkspaceStoreState(), "Cap", WorkspaceIcon.WORK)
        val initial = WorkspaceStore.addAppsToProfile(
            profile,
            listOf(
                InstalledAppInfo("pkg.1", "pkg.1.Main", "App 1"),
                InstalledAppInfo("pkg.2", "pkg.2.Main", "App 2"),
                InstalledAppInfo("pkg.3", "pkg.3.Main", "App 3"),
            ),
        )
        assertEquals(3, initial.apps.size)
        assertEquals(MAX_APPS_PER_PROFILE - 3, WorkspaceStore.remainingAppCapacity(initial))

        // Attempt to add 1 existing app + 4 brand-new apps -> only 2 new apps fit (total 5)
        val capped = WorkspaceStore.addAppsToProfile(
            initial,
            listOf(
                InstalledAppInfo("pkg.2", "pkg.2.Main", "App 2"),
                InstalledAppInfo("pkg.4", "pkg.4.Main", "App 4"),
                InstalledAppInfo("pkg.5", "pkg.5.Main", "App 5"),
                InstalledAppInfo("pkg.6", "pkg.6.Main", "App 6"),
                InstalledAppInfo("pkg.7", "pkg.7.Main", "App 7"),
            ),
        )
        assertEquals(MAX_APPS_PER_PROFILE, capped.apps.size)
        assertEquals(0, WorkspaceStore.remainingAppCapacity(capped))
        assertEquals(listOf("pkg.1", "pkg.2", "pkg.3", "pkg.4", "pkg.5"), capped.apps.map { it.packageName })

        // Removing one app immediately frees 1 slot
        val afterRemove = WorkspaceStore.removeAppFromProfile(capped, "pkg.3/pkg.3.Main")
        assertEquals(MAX_APPS_PER_PROFILE - 1, afterRemove.apps.size)
        assertEquals(1, WorkspaceStore.remainingAppCapacity(afterRemove))
    }

    @Test
    fun legacyProfileExceedingLimitIsPreservedWithoutTruncationAndForbidsAddingMore() {
        val legacyAppsJson = (1..6).joinToString(",") { i ->
            """{"packageName":"pkg.$i","className":"pkg.$i.Main","label":"App $i"}"""
        }
        val json = """
            {
              "schemaVersion": 2,
              "selectedProfileId": "p-legacy",
              "profiles": [
                {
                  "id": "p-legacy",
                  "name": "Legacy 6",
                  "icon": "general",
                  "layoutType": "custom",
                  "targetDisplay": { "policy": "active_dex" },
                  "apps": [$legacyAppsJson]
                }
              ]
            }
        """.trimIndent()

        // Decode / restore preserves all 6 apps without silently truncating
        val decoded = WorkspaceStore.decodeState(json)
        assertEquals(1, decoded.profiles.size)
        val legacy = decoded.profiles.first()
        assertEquals(6, legacy.apps.size)
        assertEquals(0, WorkspaceStore.remainingAppCapacity(legacy))

        // Adding another app is refused without losing existing 6 apps
        val afterAdd = WorkspaceStore.addAppsToProfile(
            legacy,
            listOf(InstalledAppInfo("pkg.7", "pkg.7.Main", "App 7")),
        )
        assertEquals(6, afterAdd.apps.size)

        // Duplicating preserves existing configuration without silently deleting apps
        val dup = WorkspaceStore.duplicateProfile(decoded, legacy.id, "Legacy 6 (Copy)")!!
        assertEquals(6, dup.second.apps.size)

        // Deleting one app brings it back to MAX_APPS_PER_PROFILE
        val trimmed = WorkspaceStore.removeAppFromProfile(legacy, "pkg.6/pkg.6.Main")
        assertEquals(MAX_APPS_PER_PROFILE, trimmed.apps.size)
    }

    @Test
    fun reorderAppsByKeysCommitsAtomicallyAndRejectsInvalidLists() {
        val (_, profile) = WorkspaceStore.createProfile(WorkspaceStoreState(), "Order", WorkspaceIcon.WORK)
        val populated = WorkspaceStore.addAppsToProfile(
            profile,
            listOf(
                InstalledAppInfo("pkg.a", "pkg.a.Main", "A"),
                InstalledAppInfo("pkg.b", "pkg.b.Main", "B"),
                InstalledAppInfo("pkg.c", "pkg.c.Main", "C"),
                InstalledAppInfo("pkg.d", "pkg.d.Main", "D"),
            ),
        ).copy(layoutType = WindowLayoutType.FOUR_WINDOWS)

        val reordered = WorkspaceStore.reorderAppsByKeys(
            populated,
            listOf("pkg.d/pkg.d.Main", "pkg.a/pkg.a.Main", "pkg.c/pkg.c.Main", "pkg.b/pkg.b.Main"),
        )
        assertEquals(listOf("pkg.d", "pkg.a", "pkg.c", "pkg.b"), reordered.apps.map { it.packageName })
        assertEquals(listOf(0, 1, 2, 3), reordered.apps.map { it.slotIndex })

        // Duplicate or unknown keys must be ignored without losing or duplicating apps
        val dupAttempt = WorkspaceStore.reorderAppsByKeys(
            reordered,
            listOf("pkg.d/pkg.d.Main", "pkg.d/pkg.d.Main", "pkg.c/pkg.c.Main", "pkg.b/pkg.b.Main"),
        )
        assertEquals(reordered.apps, dupAttempt.apps)

        val missingAttempt = WorkspaceStore.reorderAppsByKeys(
            reordered,
            listOf("pkg.d/pkg.d.Main", "pkg.x/pkg.x.Main", "pkg.c/pkg.c.Main", "pkg.b/pkg.b.Main"),
        )
        assertEquals(reordered.apps, missingAttempt.apps)
    }

    @Test
    fun appReorderMathUsesMeasuredRowHeightsAcrossMultiplePositions() {
        val order = listOf("a", "b", "c", "d")
        val heights = mapOf("a" to 60, "b" to 80, "c" to 60, "d" to 70)
        val spacing = 8f

        val tops = AppReorderMath.computeTopOffsets(order, heights, fallbackHeightPx = 54, spacingPx = spacing)
        assertEquals(0f, tops["a"]!!, 0.01f)
        assertEquals(68f, tops["b"]!!, 0.01f)
        assertEquals(156f, tops["c"]!!, 0.01f)
        assertEquals(224f, tops["d"]!!, 0.01f)

        // Dragging "a" (top=0, height=60, center=30) down by 165px -> center=195 > c center (186) => moves past b and c
        val movedDown = AppReorderMath.computeTargetOrder(
            currentOrder = order,
            draggedKey = "a",
            baseTopPx = tops["a"]!!,
            dragOffsetY = 165f,
            heightsPx = heights,
            fallbackHeightPx = 54,
            spacingPx = spacing,
        )
        assertEquals(listOf("b", "c", "a", "d"), movedDown)

        // Dragging "d" (top=224, height=70, center=259) up by -240px -> center=19 < a center (30) => moves to top
        val movedUp = AppReorderMath.computeTargetOrder(
            currentOrder = order,
            draggedKey = "d",
            baseTopPx = tops["d"]!!,
            dragOffsetY = -240f,
            heightsPx = heights,
            fallbackHeightPx = 54,
            spacingPx = spacing,
        )
        assertEquals(listOf("d", "a", "b", "c"), movedUp)

        // Consecutive arrow steps stay exact and clamped at edges
        val s1 = AppReorderMath.moveOrderByDelta(order, "c", -1)
        val s2 = AppReorderMath.moveOrderByDelta(s1, "c", -1)
        val s3 = AppReorderMath.moveOrderByDelta(s2, "c", -1) // already at index 0
        assertEquals(listOf("c", "a", "b", "d"), s3)
    }
}
