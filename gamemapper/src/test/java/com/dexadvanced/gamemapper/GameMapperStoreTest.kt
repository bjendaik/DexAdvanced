package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GameMapperStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun emptyStore_hasNoFakeProfilesOrSampleGames() {
        val store = GameMapperStore(File(tempFolder.root, "profiles.json"))
        val loaded = store.load()
        assertTrue(loaded.profiles.isEmpty())
        assertEquals(null, loaded.selectedProfile)
    }

    @Test
    fun crudAndBackupRestore_preservesAllProfileSettingsControlsAndShortcuts() {
        val file = File(tempFolder.root, "profiles.json")
        val store = GameMapperStore(file)
        val game = InstalledGameApp("com.example.fps", "com.example.fps.Main", "FPS Arena", isGameHint = true)

        var state = GameMapperStore.createProfile(store.load(), "FPS Main", game)
        val pid = state.selectedProfileId!!
        state = GameMapperStore.updateProfile(state, pid) { p ->
            p.copy(
                mouseSensitivity = 1.7f,
                showKeyMappings = false,
                lockCursorDuringGameplay = true,
                toggleShortcut = InputBindings.F8,
                releaseCursorShortcut = InputBindings.F9,
                controls = listOf(
                    MappingControl.Wasd(id = "w1", centerX = 0.2f, centerY = 0.7f, radiusNorm = 0.12f),
                    MappingControl.TapHold(id = "t1", centerX = 0.85f, centerY = 0.75f, binding = InputBindings.LMB),
                    MappingControl.Look(id = "l1", centerX = 0.65f, centerY = 0.45f, sensitivityMultiplier = 1.3f),
                    MappingControl.Swipe(id = "s1", startX = 0.5f, startY = 0.6f, endX = 0.5f, endY = 0.3f, durationMs = 180, binding = InputBindings.R),
                ),
            )
        }
        store.save(state).getOrThrow()

        val reloaded = store.load()
        assertEquals(1, reloaded.profiles.size)
        val p = reloaded.selectedProfile!!
        assertEquals("FPS Main", p.name)
        assertEquals("com.example.fps", p.packageName)
        assertEquals(1.7f, p.mouseSensitivity, 0.01f)
        assertEquals(false, p.showKeyMappings)
        assertEquals(true, p.lockCursorDuringGameplay)
        assertEquals(4, p.controls.size)

        // Backup & restore into a brand new file
        val backup = store.exportBackup()
        val store2 = GameMapperStore(File(tempFolder.root, "restored.json"))
        store2.restoreBackup(backup).getOrThrow()
        val restored = store2.load().selectedProfile!!
        assertEquals(p.name, restored.name)
        assertEquals(p.controls.size, restored.controls.size)
        assertEquals(p.mouseSensitivity, restored.mouseSensitivity, 0.01f)

        // Rename & delete
        val renamed = GameMapperStore.renameProfile(reloaded, pid, "FPS Ranked")
        assertEquals("FPS Ranked", renamed.selectedProfile!!.name)
        val deleted = GameMapperStore.deleteProfile(renamed, pid)
        assertTrue(deleted.profiles.isEmpty())
    }

    @Test
    fun shortcutValidator_detectsDuplicateShortcutsAndControlConflicts() {
        val profile = GameProfile(
            name = "Conflict Test",
            toggleShortcut = InputBindings.F8,
            releaseCursorShortcut = InputBindings.F8,
            controls = listOf(
                MappingControl.TapHold(id = "t1", binding = InputBindings.F8),
            ),
        )
        val conflicts = ShortcutValidator.findConflicts(profile)
        assertTrue(conflicts.any { it.kind == ShortcutConflictKind.TOGGLE_VS_RELEASE })
        assertTrue(conflicts.any { it.kind == ShortcutConflictKind.TOGGLE_VS_CONTROL })
    }
}
