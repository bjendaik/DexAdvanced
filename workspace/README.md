# Workspace Manager (`workspace`)

Independent dynamic feature module for **DexAdvanced** providing Samsung DeX application workspace profiles, target display verification, window layout management, grouped launching, and optional auto-launch on Samsung DeX entry via Shizuku (`UID 2000`).

## Scope (`0.1.0-dev.2`)

- Create, rename, change icon, duplicate, delete, and remember selected workspace profiles.
- Exclusive **Auto-launch on DeX entry** (`Tự mở khi vào DeX`) Material 3 switch per profile: at most one profile can be enabled at a time, saved immediately without affecting unsaved layout drafts, launching once per new Samsung DeX session while the DexAdvanced process is active.
- Multi-select installed launchable apps (real icons & labels, stored by `packageName` + `className`, never by display name).
- Reorder apps, remove apps, and gracefully handle uninstalled apps without corrupting profiles.
- Select target displays (`Active Samsung DeX`, wired DeX, wireless DeX, compatible virtual displays, or phone display) using stable display identifiers rather than volatile display IDs alone.
- Six window layouts (`Fullscreen`, `Two columns`, `Three columns`, `One main, two secondary`, `Four windows`, and `Custom`) with aspect-ratio-accurate interactive preview and normalized `[0..1]` bounds.
- Sequential single-flight workspace launch with leaf-task verification, `TaskFragment` isolation, Desk transfer, verified windowing mode transition, and multi-strategy verified resizing (`ActivityOptions.setLaunchBounds` → `WindowContainerTransaction` → `IActivityTaskManager.resizeTask(RESIZE_MODE_USER_FORCED)` → `am task resize` → bounded post-trampoline settled retry).
- Optional **Capture current layout** shown only when runtime capability checks verify live task bounds can be read on the target display.

## Samsung DeX Technical Architecture (Android 12–17 / One UI 180000 / Shell UID 2000)

`WorkspaceUserService` runs in Shizuku's shell UID 2000 process and probes capabilities dynamically without root, Accessibility Services, force-stopping apps, enabling Developer Options, or simulated pointer dragging:

1. **Launchable App Discovery**: Uses shell-scoped `PackageManager.queryIntentActivities` (`ACTION_MAIN` + `CATEGORY_LAUNCHER`) with `cmd package query-activities` fallback so all user apps are discoverable without modifying Base's `AndroidManifest.xml`.
2. **Display & Work Area Discovery**: Combines Android `DisplayManager` with shell `DisplayManagerGlobal` / `IDisplayManager` metadata (`uniqueId`, `type`, `layerStack`) and `dumpsys window displays` work-area / inset parsing (excluding taskbar, status bar, and navigation bars).
3. **Live Leaf-Task & Desk Inspection**: Parses `dumpsys activity activities` while isolating child `TaskFragment` / `ActivityRecord` entries (such as Samsung Settings' two-pane embedding) so parent leaf `Task` bounds and windowing modes are never corrupted, and separating active `Desk` containers from `MinimizedDesk`.
4. **Verified Window Mode & Multi-Strategy Resize**:
   - Attempts atomic `ActivityOptions` launch (`setLaunchDisplayId`, `setLaunchBounds`, `setLaunchWindowingMode`) with `am start` fallback.
   - Reuses existing leaf tasks (including restoring minimized tasks via `WMShell desktopmode moveTaskToDesk <taskId> <deskId>`).
   - Verifies freeform mode transition in `dumpsys activity activities` before resizing.
   - Applies bounds via `WindowContainerTransaction` (`IWindowOrganizerController.applyTransaction`), `IActivityTaskManager.resizeTask(..., RESIZE_MODE_USER_FORCED = 3)`, `am task resize`, and one bounded post-trampoline settled retry, independently re-reading `dumpsys activity activities` after every step.
5. **Event-Driven Auto-Launch (`WorkspaceAutoLaunchManager`)**: Uses a passive `DisplayManager.DisplayListener` + `ShizukuAccess` observer (no background polling service). Fires once on `disconnected → connected` DeX transitions, ignores display sleep/wake, resolution/refresh-rate changes, window resizes, Activity recreation, and Compose recomposition, and cancels any Shizuku wait immediately if DeX exits or the toggle is turned off.

## Known Platform Limits

- Apps with strict minimum window sizes or firmware-enforced bounds constraints on Samsung DeX may be clamped by One UI; Workspace Manager verifies the resulting bounds and reports partial adjustments honestly per app.
- Auto-launch operates whenever the DexAdvanced process is active (foreground or background, regardless of active page). Android does not cold-start a dynamic feature module after the app has been force-stopped without Base-level broadcast receivers/services.
- When Shizuku is disconnected, third-party package visibility is restricted by Android 11+ package visibility rules and multi-window launching is unavailable until Shizuku is connected.

## Storage & Privacy

- Profiles and `autoLaunchProfileId` are stored locally in app-private storage (`files/workspace/profiles.json`, schema v2 with v1→v2 migration) and integrated with DexAdvanced backup/restore.
- No network access, backend, cloud sync, or sensitive data logging.
