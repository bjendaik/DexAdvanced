# Workspace Manager (`workspace`)

Independent dynamic feature module for **DexAdvanced** providing Samsung DeX application workspace profiles, target display verification, window layout management, grouped launching, and optional auto-launch on Samsung DeX entry via Shizuku (`UID 2000`).

## Scope (`0.1.0` Stable)

Accepted on real hardware (`Samsung Galaxy S24 Ultra SM-S928B`, Android 17 / One UI platform `180000`) from `0.1.0-dev.12` and promoted unchanged to Stable `0.1.0`:

- Create, rename, change icon, duplicate, delete, and remember selected workspace profiles.
- Exclusive **Auto-launch on DeX entry** (`Tự mở không gian khi vào DeX`) Material 3 switch per profile: at most one profile can be enabled at a time, saved immediately without affecting unsaved layout drafts, launching once per new Samsung DeX session while the DexAdvanced process is active. After the target display exists with valid dimensions and `dumpsys` readiness, auto-launch waits an additional non-blocking `3000 ms`, re-verifies DeX/display/profile/toggle state, and cancels immediately if DeX disconnects, the toggle is turned off, or the user launches manually during the wait. Both **manual** (no 3s delay) and **automatic** workspace launches share the exact same single-flight **Minimize-All** → **Dual-pass Launch** pipeline inside `WorkspaceLauncher.launchProfile()` without double-minimizing, touching phone display `0`, closing/killing tasks, or affecting DeX Launcher / System UI.
- Complete bilingual VI/EN hover (DeX mouse) and long-press (phone touch) tooltips via DexAdvanced's shared tooltip helper across all icon buttons, the auto-launch switch, Launch workspace, and Save layout, with matching `contentDescription` attributes and no added permanent hint text.
- Three-card responsive layout: wide Samsung DeX screens stack **Profiles** and **Apps** in the left column next to the **Profile Detail & Preview** card on the right; narrow phone screens display **Profiles → Apps → Profile Detail** vertically with full-page scrolling.
- Dedicated **Apps** card with `0/5`–`5/5` counter, real icons & labels (stored by `packageName` + `className`), smooth animated drag-to-reorder and arrow-button reordering using measured row heights, region editing, removal, uninstalled-app detection, and a centralized `MAX_APPS_PER_PROFILE = 5` cap enforced in UI and core logic without mutating legacy profiles exceeding 5 apps.
- Side-by-side **Target display** and **Window layout** dropdown selectors in a 50:50 row (responsive stack on very narrow widths or large font scales), supporting all six window layouts (`Fullscreen`, `Two columns`, `Three columns`, `One main, two secondary`, `Four windows`, and `Custom`) with aspect-ratio-accurate interactive preview and normalized `[0..1]` bounds.
- Single-flight **Dual-pass Workspace Launch** (confirmed working accurately for manual launch on real hardware in DEV8; shared by manual launch and DeX auto-launch): **Pass 1** (Cold/Warm launch, stabilization, initial placement, and reconciliation) → non-blocking transition settle wait (`1000–1500 ms`) → **Pass 2** (mandatory warm placement with its own independent budget: refreshes live tasks/Desks/window frames, re-activates existing tasks via system APIs without duplicating or restarting apps, unconditionally re-applies bounds even when ATM already reports matching bounds, and verifies final state) with non-truncated multi-line TXT diagnostics.
- Optional **Capture current layout** shown only when runtime capability checks verify live task bounds can be read on the target display, with a selection dialog when more than 5 windows are open.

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
