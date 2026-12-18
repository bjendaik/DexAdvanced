# DeX Advanced

**DeX Advanced** (`com.dexadvanced.app`) is an Android app built for **non-rooted devices** running **Android 12 (API 31) or later** (`arm64-v8a` and `x86_64`). Install the Base APK, then choose features in **Module Center**.

[Download the latest stable APK from GitHub Releases](https://github.com/bjendaik/DexAdvanced/releases/latest)

---

## License

Copyright © 2026 Hữu Biên (bjendaik).

The original DexAdvanced source code for which the project copyright holder has the necessary rights is licensed under the [GNU General Public License, version 3 only (GPL-3.0-only)](LICENSE), unless a file or component states otherwise. Third-party code, SDKs, libraries, and their notices remain subject to their respective terms; see [Third-party licensing notes](THIRD_PARTY_NOTICES.md).

The Samsung S Pen Remote SDK is not licensed under GPL-3.0 by this project. The source-code license does not assert that any APK containing that SDK is cleared for redistribution or satisfies GPL distribution obligations. See the third-party notes before distributing such builds.

---

## Device Compatibility

### General Requirements
- **Android version:** Android 12 (API 31) or later (`targetSdk = 35`, `compileSdk = 36`).
- **CPU architectures (ABI):** `arm64-v8a`, `x86_64`.
- **Target devices:** **Samsung Galaxy** phones and tablets running **One UI** (with Samsung DeX support). Specific features depend on your hardware, SoC, and firmware:

| Feature / Module | Required Device & Android Version | Compatibility Notes |
|---|---|---|
| **Display Control** (`:displaycontrol`) | Android 12+, Samsung device with **wired Samsung DeX** | Uses `SamsungHighRefresh` (`IMultiTaskingBinder`), `SurfaceFlinger`, and `IDisplayManager`. Reading/changing **Qualcomm** display timings requires a Qualcomm Snapdragon device exposing `vendor.qti.hardware.display.config.IDisplayConfig`. Exynos/MediaTek devices or firmware that restricts `requestDisplayModes` / `RESTRICT_DISPLAY_MODES` for shell UID `2000` cannot force external display modes. Wireless DeX reports Android Miracast modes only. |
| **Multi Monitor** (`:multimonitor`) | Samsung Wireless DeX, a compatible **Miracast receiver**, and Shizuku | Samsung firmware determines whether wired and wireless DeX can run together. Pointer movement between screens uses the display topology exposed by Android. |
| **PhoneMirror** (`:phonemirror`) | Android 12+, active **Samsung DeX** session (wired, wireless, or DeX Web) | Mirrors and controls your phone screen inside DeX (in-app panel or bottom-right floating PiP window). Includes a switch to keep the physical phone screen off during DeX while automatically waking for biometric prompts (`BiometricPrompt`). Floating PiP requires the "Display over other apps" permission. |
| **DeX Web** (`:dexweb`) | **Android 14 (API 34) or later** | **Internal Wireless DeX** mode requires a Samsung device with Wireless DeX (`SemWifiDisplayConfig`). It streams H.264 to Chrome over LAN. |
| **S Pen Air Mouse** (`:spen`) | Android 12+, Samsung device with `com.sec.feature.spen_usp` and an **Air Actions (BLE) S Pen** | The **S Pen** menu appears only on devices reporting Samsung's S Pen feature flag (hidden automatically on non-S Pen devices). Requires an APK built with the two Samsung S Pen Remote SDK JARs, **Air actions** enabled in One UI, plus **Nearby devices** and **Notifications** permissions. |
| **Battery protection** (`:bypass`) | Android 12+, Samsung One UI with **Maximum battery protection** settings | Reads/writes Samsung's Battery protection settings (`protect_battery`, `battery_protection_threshold`, `battery_protection_recharge_level`) from **20% to 100%** (1% steps). **Live Updates** notifications require Android 16 (API 36) or later. Custom charge thresholds do not apply on non-Samsung devices without these One UI settings. |

---

## Shizuku Setup (For Non-Rooted Devices)

You **do not need root** to use DeX Advanced. Instead, privileged system actions run through **Shizuku**.

- **Required version & mode:** **Shizuku 13 or later** started via **ADB shell (`UID 2000`)**.
- **Root mode (`UID 0`) is NOT supported:** `:core-shizuku` (`ShizukuAccess`) and every module's UserService (`DisplayUserService`, `PhoneMirrorShellService`, `ShellDisplay`, `ShellMouse`, `ShizukuChecks`) strictly require `UID == 2000`. If Shizuku is running as root, the app will report *"Shizuku must run as ADB shell (UID 2000)"* and refuse to start privileged services.
- **Without Shizuku:** You can still open **Overview**, view basic display/battery info, and access **Settings**, while system-level controls stay disabled.

### What Each Feature Uses Shizuku For
- **DeX Auto Hz:** Calls `SurfaceFlinger`, `IDisplayManager`, `IMultiTaskingBinder`, Qualcomm `IDisplayConfig`, and automatically restores phone/external settings on disconnect.
- **PhoneMirror:** Mirrors `Display.DEFAULT_DISPLAY`, keeps the phone screen off while DeX is active, and injects touch/mouse/keyboard events (`InputManager.injectInputEvent`) to the phone.
- **DeX Web:** Starts Wireless DeX / Virtual Display sessions and forwards mouse and keyboard input from Chrome to the target `Display ID`.
- **S Pen Air Mouse:** Creates a virtual UHID / `uinput` mouse under shell `UID 2000` (`ShellMouse`).
- **Battery protection:** Safely reads and updates Samsung Battery protection settings with a recovery journal that restores original values when unplugging or stopping.

### Quick Setup on a Non-Rooted Phone
1. In DeX Advanced, open **Overview → Shizuku → Set up Shizuku**. If Shizuku is missing, the button opens the official download page. Install Shizuku v13 or later. [Official Shizuku downloads](https://shizuku.rikka.app/download)
2. Enable **Developer options** on your phone and turn on **Wireless debugging** (or use USB debugging from a PC).
3. Open Shizuku and choose **Start via Wireless debugging** (or start it via `adb`) so Shizuku runs as **ADB shell (UID 2000)**. See the [Shizuku setup guide](https://shizuku.rikka.app/guide/setup/).
4. Return to **Overview → Shizuku**, tap **Grant Shizuku access**, then tap **Allow** in the Shizuku prompt.
5. *(Recommended on One UI)* Set battery usage to **Unrestricted** for both **Shizuku** and **DeX Advanced** so One UI does not kill background services when the phone screen turns off.

## Using DeX Advanced

### Multi Monitor and DeX Web

1. Open **Multi Monitor → Search** and select **Connect** beside a Miracast receiver. Search turns on Wi-Fi if needed and keeps the current results visible until the next search.
2. Drag the display tiles in **Arrange DeX displays** to match your physical setup. The app refreshes the pointer layout after connection and restores saved arrangements when displays reconnect. Use **Previously connected displays** for quick reconnection or removal.
3. Disconnect from the same receiver row. If an app-managed wireless session disrupts the wired display as it ends, DeX Advanced attempts to reconnect the wired display.

Miracast and DeX Web's **Internal Wireless DeX** use the same Wireless Display service. End the active wireless session before switching between these modes. DeX Web's **Virtual display** mode can run alongside Miracast. [DeX Web Usage Guide (VI)](dexweb/USAGE.md)

### Display Settings

Use **Display → Choose display** to switch between the phone, wired screens, and active DeX Web displays.

| Display | Available controls |
|---|---|
| **Phone** | Set a Samsung-supported resolution and refresh rate. Aspect ratio and DPI show the current values. **Default** returns display control to Android. |
| **Wired DeX** | Change resolution, aspect ratio, DPI, and refresh rate as supported by the device and monitor. |
| **DeX Web virtual display** | While the session is active, set resolution and aspect ratio. Refresh rate and DPI are read-only. |
| **Internal Wireless DeX** | View resolution, aspect ratio, DPI, and refresh rate as negotiated by the session. |

### Overview and Bug Reports

**Overview** shows display information, Shizuku status, and cards for PhoneMirror, Multi Monitor, DeX Web, and S Pen on supported devices. Swipe the bottom navigation horizontally on compact screens to see the remaining tabs. Hover explanations are managed in **Settings → Hover tooltips**.

If something fails, open **Settings → Report a bug → Analyze problems on this device**. Review the detected feature errors and the app's last recorded crash. Select **Copy report** or **Open GitHub issue** to fill in a draft, then add the steps to reproduce before submitting it. [GitHub Issues](https://github.com/bjendaik/DexAdvanced/issues)

---

## Tested Devices

Based on test logs and documentation in this repository:

- **Samsung Galaxy S24 Ultra (`SM-S928B`):** Primary real-device test hardware for **DeX Auto Hz**, **Multi Monitor** with a wired display and Miracast receiver on Android 17, **PhoneMirror** (in-app view, floating PiP, phone screen-off, and biometric wake), **S Pen Air Mouse**, **Battery protection**, and **DeX Web**.
- **Variant reference:** Qualcomm `IDisplayConfig` AIDL handling also references research documented for the **Galaxy S24 Ultra (`SM-S928U`)**.
- **Other Samsung Galaxy / Android devices:** No direct on-device test results are recorded in this repository yet. Other Galaxy devices (One UI 5.1+ / Android 12+) may work partially depending on firmware, SoC, and permissions granted to `UID 2000`.

---

## Automated Modular Releases & OTA Catalog

Base `0.4.34` (`109`) uses Core `1.4.1` (API `2`). **Settings → Software update** checks for Base updates. **Module Center** checks for individual module updates. Both read [release notes](docs/release-notes.md) from OTA metadata. Tap the current version seven times in Software update to enable Experimental Mode; Camera Viewer is optional and available on the Stable channel.

1. **Stage a Base build** with `modular-build.yml`, `mode=base`, and `channel=catalog-only` or `acceptance`. CI runs tests and lint, then publishes signed APKs at `ota-catalog/catalog/<buildId>/`. The Base catalog is immutable.
2. **Verify on real Samsung hardware.** The project owner downloads/updates the signed DEV or Acceptance build directly on a Galaxy S24 Ultra SM-S928B and tests on the physical device. Follow the [mandatory owner acceptance rules](AGENTS.md). No emulator, computer ADB or USB connection to a PC is required. Historical checklists (such as [Base 109](docs/releases/0.4.34.md)) are references; use in-app diagnostics and await the owner's explicit approval before Stable.
3. **Publish a Base release** with `publish-apk.yml` on `main`, passing the accepted `build_id`. The workflow verifies and reuses the accepted APKs, promotes `latest.json` for a stable release, and attaches only `DeX-Advanced-<version>.apk` (Base) to GitHub Releases. Paired Base OTA retains installed modules and blocks downgrades. GitHub release notes can be supplied in `docs/releases/<version>.md` without changing the accepted Base APK.
4. **Publish a compatible module update** with `modular-build.yml`, `mode=module-only`, `moduleId`, and `targetBaseBuildId`. Use `publishModule=false` to build an artifact for review, then `publishModule=true` to publish only the selected split to `ota-catalog/module-updates/<targetBaseBuildId>/`. Base and Core versions and `latest.json` stay unchanged.

Run the one-time setup below using the GitHub CLI (signed in with permission to manage repository Actions secrets). Use the same keystore that signed earlier DeX Advanced releases so updates can install over existing builds, and point the last argument to the folder containing the two Samsung S Pen SDK JARs:

```bash
bash scripts/configure-github-release.sh bjendaik/DexAdvanced /path/to/signing.keystore /path/to/spen/libs
```

---

## Modules & Architecture

Base owns the app shell, navigation, module management, and OTA. Core exposes shared APIs and capabilities. Each module owns its logical version (`module.json`), data, and lifecycle; modules must use Core contracts rather than depend directly on one another.

| Module | Source | Version on Base 0.4.34 |
|---|---|---|
| Battery Protection | [`bypass/`](bypass/) | `1.0.0` · Stable |
| Display Control | [`displaycontrol/`](displaycontrol/) | `1.0.1` · Stable |
| PhoneMirror | [`phonemirror/`](phonemirror/) | `1.0.0` · Stable |
| Multi Monitor | [`multimonitor/`](multimonitor/) | `1.0.0` · Stable |
| DeX Web | [`dexweb/`](dexweb/) | `1.0.2` · Stable |
| S Pen Air Mouse | [`spen/`](spen/) | `1.0.0` · Stable |
| Camera Viewer | [`camera/`](camera/) | `0.1.0` · Stable |

For work on modules or OTA, read [AGENTS.md](AGENTS.md) and the [module OTA guide](docs/module-only-ota.md). A module's logical version is independent of Android `versionCode`. Its split still needs the target Base's package, split ID, version code, signing certificate, and compatible resources, SDK, Core API, and capabilities. Reassess compatibility before changing a shared contract or raising Base/Core.

### Key Module Details

- **Display Control (`:displaycontrol`):** Identifies displays by Display ID and hardware ID; supports Samsung High Refresh, Android display modes, or Qualcomm `IDisplayConfig` depending on firmware, with SurfaceFlinger pacing and automatic rollback on wired disconnect or after the 15-second confirmation timeout. Includes `TelemetryWidget`, `FloatingWidgetService`, and `BootReceiver`.
- **S Pen Air Mouse (`:spen`):** Supports ×1–×4 sensitivity (100%–400%), quick press for left-click, 500 ms hold-still + release for right-click, hold + move for drag, scroll, Back/Next gestures, center/90° calibration, auto-reconnect, and auto-start on pen removal via `MouseSessionService` and `ShellMouse` (UHID/`uinput` under `UID 2000`).
- **Battery protection (`:bypass`):** Sets charge limits from 20% to 100% manually or automatically when a wired external display is connected (when DeX Advanced is open and Shizuku is ready), logs changes before applying, and restores prior Samsung settings when unplugging or stopping via **Restore charging settings**.
- **App shell (`:app`, `:core-shizuku`, `:core-notifications`):** Compose Material 3 UI with responsive bottom/left navigation (switches at `840dp`), side-by-side panels on **Display** (`≥ 560dp` content width), Light/Dark/System themes, Vietnamese & English UI, JSON settings backup/restore, and shared Shizuku state.

---

## Preparing the Samsung S Pen SDK (Local Builds)

The Kotlin integration code is included in public checkouts ([SpenSource.kt](spen/src/main/java/vn/spenairmouse/dex/SpenSource.kt) · [MouseSessionService.kt](spen/src/main/java/vn/spenairmouse/dex/MouseSessionService.kt) · [Samsung S Pen Remote SDK Docs](https://developer.samsung.com/galaxy-spen-remote/s-pen-remote-sdk.html)).

To build with S Pen hardware support, download **S Pen Remote SDK 1.0.1** from [Samsung Developer](https://developer.samsung.com/galaxy-spen-remote/download.html), extract both JARs, and set `LAB_SPEN_SDK_DIR`:

```bash
unzip -j /path/to/S-Pen-Remote-SDK-2-JAR.zip '*sdk-v1.0.0.jar' '*spenremote-v1.0.1.jar' -d /path/to/spen-sdk
export LAB_SPEN_SDK_DIR=/path/to/spen-sdk
```

Gradle expects `sdk-v1.0.0.jar` and `spenremote-v1.0.1.jar` in that directory (supplied via the `SPEN_SDK_BASE64` secret in GitHub Actions). Redistribution is subject to [Samsung Developer License Terms](https://developer.samsung.com/end-user-license?location=global&version=1).

---

## Building & Testing Locally

1. Install **JDK 17**, **Android SDK Platforms 35 & 36**, **Build Tools 35.0.0**, and **NDK 27.2.12479018**. Set `ANDROID_HOME` or `sdk.dir` in `local.properties`.
2. Set `LAB_SPEN_SDK_DIR` when testing S Pen (see [Preparing the Samsung S Pen SDK](#preparing-the-samsung-s-pen-sdk-local-builds)).
3. Run the relevant tests and lint. Use the modular workflow to stage signed APKs for acceptance on Samsung hardware:

```bash
./gradlew --build-cache :checkFeatureIsolation :app:testDebugUnitTest :app:lintDebug
```

---

## Manual Verification Checklist (Galaxy S24 Ultra)

1. Record the One UI and Android versions; test phone mode, wired DeX, and wireless DeX, resizing the window across the `840dp` sidebar threshold.
2. On wired DeX, select the external display by Display ID, toggle Samsung High Refresh, change modes, and compare against **Qualcomm signal** and the monitor OSD; test **Keep changes**, **Cancel**, the 15-second timeout, and wired disconnect rollback.
3. Reconnect the same monitor while **Display** is open to verify saved profile auto-apply and **DeX Auto Hz** launcher widget navigation.
4. Test **S Pen Air Mouse** across navigation, minimize/restore, Shizuku reconnect, pointer buttons, sensitivity, and auto-start on pen removal (and verify the S Pen tab stays hidden on non-S Pen devices).
5. Export settings to JSON, change preferences, and re-import to verify full state restoration.
6. On the primary Android user, test **Battery protection** limits (20%, 40%, an odd percentage, and 100%) across USB plug/unplug and monitor-only disconnect while a dock still supplies power.
7. With wired DeX active, search for and connect a Miracast receiver from **Multi Monitor**. Check pointer movement, rearrange the screens, then verify that reconnecting restores the saved layout.
8. In **DeX Web**, start a virtual display and change its resolution from **Display**. Test **Internal Wireless DeX** after ending Miracast, then verify wired output recovers when the wireless session ends.
9. Check Shizuku setup and permission buttons in **Overview**, and preview a bug report from **Settings**.
