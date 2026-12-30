# Workspace Manager (`workspace`)

Independent dynamic feature module for **DexAdvanced** providing Samsung DeX application workspace profiles, target display verification, window layout management, and grouped launching via Shizuku (`UID 2000`).

## Scope (DEV1 — `0.1.0-dev.1`)

- Create, rename, change icon, duplicate, delete, and remember selected workspace profiles.
- Multi-select installed launchable apps (real icons & labels, stored by `packageName` + `className`, never by display name).
- Reorder apps, remove apps, and gracefully handle uninstalled apps without corrupting profiles.
- Select target displays (`Active Samsung DeX`, wired DeX, wireless DeX, compatible virtual displays, or phone display) using stable display identifiers rather than volatile display IDs alone.
- Six window layouts (`Fullscreen`, `Two columns`, `Three columns`, `One main, two secondary`, `Four windows`, and `Custom`) with aspect-ratio-accurate interactive preview and normalized `[0..1]` bounds.
- Sequential single-flight workspace launch with task reuse, One UI 9 Desk transfer support, windowing mode / bounds application, and post-launch verification.
- Optional **Capture current layout** shown only when runtime capability checks verify live task bounds can be read on the target display.

## Samsung DeX Technical Architecture (Android 12–17 / One UI 180000 / Shell UID 2000)

`WorkspaceUserService` runs in Shizuku's shell UID 2000 process and probes capabilities dynamically without root, Accessibility Services, force-stopping apps, or simulated pointer dragging:

1. **Launchable App Discovery**: Uses shell-scoped `PackageManager.queryIntentActivities` (`ACTION_MAIN` + `CATEGORY_LAUNCHER`) with `cmd package query-activities` fallback so all user apps are discoverable without modifying Base's `AndroidManifest.xml`.
2. **Display & Work Area Discovery**: Combines Android `DisplayManager` with shell `DisplayManagerGlobal` / `IDisplayManager` metadata (`uniqueId`, `type`, `layerStack`) and `dumpsys window displays` work-area / inset parsing (excluding taskbar, status bar, and navigation bars).
3. **Live Task & Desk Inspection**: Parses `dumpsys activity activities` to discover active `standard` tasks, windowing modes, pixel `mBounds`, and Samsung One UI 9 `Desk` containers (separating active `Desk` from `MinimizedDesk`).
4. **Task Reuse & Display Placement**: Reuses an existing running task when present (never creating unnecessary duplicates), transferring cross-display tasks via Samsung One UI's verified `dumpsys activity service SystemUIService WMShell desktopmode moveTaskToDesk <taskId> <deskId>` with `IActivityTaskManager.moveRootTaskToDisplay` fallback.
5. **Launching & Window Bounds**: Uses `ActivityOptions` (`launchDisplayId`, `launchWindowingMode`, `launchBounds`) and `am start --display --windowingMode` fallback, followed by `IActivityTaskManager.resizeTask` and `am task resize` fallback, then independently re-reads `dumpsys activity activities` to verify exact placement vs Samsung clamping or freeform restrictions.

## Known Platform Limits

- Apps declaring `android:resizeableActivity="false"` or system-enforced minimum window sizes on Samsung DeX may be clamped or kept fullscreen by One UI; Workspace Manager reports these honestly per app.
- When Shizuku is disconnected, third-party package visibility is restricted by Android 11+ package visibility rules and multi-window launching is unavailable until Shizuku is connected.

## Storage & Privacy

- Profiles are stored locally in app-private storage (`files/workspace/profiles.json`) with `schemaVersion` migration support and DexAdvanced backup/restore integration.
- No network access, backend, cloud sync, or sensitive data logging.
