# DeX Live Wallpaper (`dexwallpaper`) 0.2.0 Stable — Acceptance & Release Record

## Release Summary

- **Module ID:** `dexwallpaper`
- **Version:** `0.2.0` (`releaseState: stable`)
- **Release date:** `2026-12-23`
- **Target Base:** `0.4.35` (`versionCode: 116`) — immutable (`latest.json` unchanged)
- **Target Base Build ID:** `713048ad7db33dd88f48c89f3e2cbb2f24826927-51243147123-1`
- **Core contract:** `coreVersion 1.4.1`, `coreApiVersion 2`
- **Delivery:** Dynamic Feature Split APK via `.github/workflows/modular-build.yml` (`mode=add-module`)

## Real-Device Acceptance (Owner Verified)

- **Device:** Samsung Galaxy S24 Ultra (`SM-S928B`, `e3q`)
- **OS / Firmware:** Android 17 (SDK 37), One UI 9.0 (`oneui=90000`), `CP2A.260605.016.S928BXXS6EZK1`
- **Method:** Direct OTA install/update on phone with Shizuku (UID 2000); no Emulator/AVD, no USB ADB.
- **Verified results:**
  - Native Samsung `which=9` video wallpaper renders behind DeX desktop icons, taskbar, and windows while keeping phone home and lock wallpapers (`which=5`/`6`) untouched.
  - Video looping and multi-image crossfade slideshow work reliably with GPU `Fit`/`Fill`/`Stretch` (`Vừa khung`/`Lấp đầy`/`Kéo giãn`) applied directly to DeX.
  - `0.2.0-dev.11` diagnostic report confirmed `dwp_guard` cleanly resumes playback (`recoveries=1`, `note=playing:frames=110`, `sf.validFrames=102`) after `00:52:54.452` without false triggers or `stall#4` loops.
  - `0.2.0-dev.12` and `0.2.0-dev.13` localized scale modes to Vietnamese, consolidated diagnostics under **Settings → Activity log / Report a bug**, removed the bottom Notes card, and added VI/EN hover tooltips matching other DexAdvanced modules.
  - Owner confirmed real-device acceptance and approved Stable release on `2026-12-23`.

## Known Firmware Behavior (One UI 9.0)

- `ImageWallpaper_9[VideoController]` inside `com.android.systemui` proactively calls `release()` on native `which=9` video wallpaper playback after exactly **300 seconds (~5 minutes)** (`PLAYER_READY -> RELEASED`, `playingMs=300006`).
- All 5 non-destructive `semSendWallpaperCommand(9, ...)` wake/resume candidates were verified on-device to return `OK` with `validFrames=0` (ignored by `ImageWallpaper`).
- `dwp_guard` watches `Wallpaper BBQ wrapper 9_desktop|system` with zero WakeLocks, zero fake input, and zero blind periodic timers, restarting the cached `/data/local/tmp/dexwallpaper_active.mp4` via no-clear `setVideoWallpaper` (~0.5s recovery, one brief flash when `WallpaperManagerService` recreates the `WallpaperWindowToken`).
- Note: Base `0.4.35` remains immutable, so the module menu icon uses `ic_display`; a dedicated `LIVE` monitor icon can be introduced alongside a future Base release.
