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
    fun schemaMigrationHandlesOlderVersionCleanly() {
        val legacy = JSONObject()
            .put("schemaVersion", 0)
            .put("profiles", org.json.JSONArray())
        val decoded = WorkspaceStore.decodeJson(legacy)
        assertEquals(WorkspaceStoreState.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
        assertTrue(decoded.profiles.isEmpty())
    }
}
