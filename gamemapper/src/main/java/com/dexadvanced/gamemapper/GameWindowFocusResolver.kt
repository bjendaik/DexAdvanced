package com.dexadvanced.gamemapper

/**
 * Pure, deterministic game window and focus resolver across multi-display Android / Samsung DeX setups.
 *
 * Key invariants:
 * - Strictly filters task lists to [targetDisplayId] before determining Z-order or focus.
 * - Never treats index 0 of an unfiltered multi-display task list as focused on a secondary DeX display.
 * - Handles both firmwares that expose explicit `isFocused` / `getFocusedRootTaskInfo()` and
 *   firmwares where `isFocused` is absent or unsupported.
 * - Never blindly forces focus = true when another task is in front on [targetDisplayId] or the game is hidden.
 */
object GameWindowFocusResolver {

    const val WINDOWING_MODE_FREEFORM = 5

    data class TaskSnapshot(
        val taskId: Int = -1,
        val packageName: String,
        val displayId: Int,
        val visible: Boolean,
        val explicitFocused: Boolean? = null,
        val windowingMode: Int = 1,
        val bounds: PixelRect? = null,
        val appBounds: PixelRect? = null,
        val source: String = "atm_bounds",
    )

    data class FocusResolution(
        val matchedTask: TaskSnapshot?,
        val focused: Boolean,
        val reason: String,
    )

    fun resolve(
        allTasks: List<TaskSnapshot>,
        targetPackageName: String,
        targetDisplayId: Int,
        globalFocusedTaskId: Int? = null,
        globalFocusedDisplayId: Int? = null,
        globalFocusedPackage: String? = null,
    ): FocusResolution {
        if (targetPackageName.isBlank() || targetDisplayId < 0) {
            return FocusResolution(null, false, "invalid_target")
        }

        // Strictly isolate tasks belonging to targetDisplayId, preserving topmost-first Z-order.
        val tasksOnDisplay = allTasks.filter { it.displayId == targetDisplayId }
        if (tasksOnDisplay.isEmpty()) {
            return FocusResolution(null, false, "no_tasks_on_display")
        }

        val visibleOnDisplay = tasksOnDisplay.filter { it.visible }
        val matchingVisible = visibleOnDisplay.firstOrNull {
            it.packageName.equals(targetPackageName, ignoreCase = true)
        }
        val matchingTask = matchingVisible ?: tasksOnDisplay.firstOrNull {
            it.packageName.equals(targetPackageName, ignoreCase = true)
        } ?: return FocusResolution(null, false, "game_not_on_display")

        if (!matchingTask.visible) {
            return FocusResolution(matchingTask, false, "game_not_visible")
        }

        // 1. Authoritative global focused root task when it is located on targetDisplayId.
        if (globalFocusedDisplayId != null && globalFocusedDisplayId == targetDisplayId) {
            val matchedById = globalFocusedTaskId != null && globalFocusedTaskId >= 0 &&
                matchingTask.taskId == globalFocusedTaskId
            val matchedByPkg = !globalFocusedPackage.isNullOrBlank() &&
                globalFocusedPackage.equals(targetPackageName, ignoreCase = true)
            if (matchedById || matchedByPkg) {
                return FocusResolution(matchingTask, true, "global_focused_on_display")
            }
            if ((globalFocusedTaskId != null && globalFocusedTaskId >= 0) || !globalFocusedPackage.isNullOrBlank()) {
                return FocusResolution(matchingTask, false, "other_task_focused_on_display")
            }
        }

        // 2. Explicit per-task isFocused flag among visible tasks belonging to targetDisplayId.
        val explicitlyFocusedOnDisplay = visibleOnDisplay.firstOrNull { it.explicitFocused == true }
        if (explicitlyFocusedOnDisplay != null) {
            val isTarget = explicitlyFocusedOnDisplay.packageName.equals(targetPackageName, ignoreCase = true) &&
                (matchingTask.taskId < 0 || explicitlyFocusedOnDisplay.taskId < 0 || matchingTask.taskId == explicitlyFocusedOnDisplay.taskId)
            return FocusResolution(
                matchedTask = if (isTarget) explicitlyFocusedOnDisplay else matchingTask,
                focused = isTarget,
                reason = if (isTarget) "explicit_isFocused_on_display" else "other_explicit_isFocused_on_display",
            )
        }

        // 3. Fallback when isFocused is missing/unsupported on targetDisplayId:
        //    use ONLY the topmost visible task in the display-filtered list (index 0 of visibleOnDisplay).
        val topVisibleOnDisplay = visibleOnDisplay.firstOrNull()
            ?: return FocusResolution(matchingTask, false, "no_visible_task_on_display")
        val topIsGame = topVisibleOnDisplay.packageName.equals(targetPackageName, ignoreCase = true)
        return FocusResolution(
            matchedTask = if (topIsGame) topVisibleOnDisplay else matchingTask,
            focused = topIsGame,
            reason = if (topIsGame) "top_visible_on_display" else "occluded_by_top_visible_on_display",
        )
    }

    fun isFreeformWindow(
        windowingMode: Int,
        windowBounds: PixelRect,
        displayWidthPx: Int,
        displayHeightPx: Int,
    ): Boolean = windowingMode == WINDOWING_MODE_FREEFORM ||
        (windowBounds.width < displayWidthPx - 8 || windowBounds.height < displayHeightPx - 8)
}
