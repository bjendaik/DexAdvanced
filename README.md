# DeX Advanced

**DeX Advanced** (`com.dexadvanced.app`) is an Android app built for **non-rooted devices** running **Android 12 (API 31) or later** (`arm64-v8a` and `x86_64`). It brings **DeX Auto Hz**, **Multi Monitor**, **PhoneMirror**, **S Pen Air Mouse**, **Battery protection**, and **DeX Web** together into a single APK.

[Download the latest stable APK from GitHub Releases](https://github.com/bjendaik/DexAdvanced/releases/latest)

---

## Device Compatibility

### General Requirements
- **Android version:** Android 12 (API 31) or later (`targetSdk = 35`, `compileSdk = 36`).
- **CPU architectures (ABI):** `arm64-v8a`, `x86_64`.
- **Target devices:** **Samsung Galaxy** phones and tablets running **One UI** (with Samsung DeX support). Specific features depend on your hardware, SoC, and firmware:

| Feature / Module | Required Device & Android Version | Compatibility Notes |
|---|---|---|
| **DeX Auto Hz** (`:feature-display`) | Android 12+, Samsung device with **wired Samsung DeX** | Uses `SamsungHighRefresh` (`IMultiTaskingBinder`), `SurfaceFlinger`, and `IDisplayManager`. Reading/changing **Qualcomm** display timings requires a Qualcomm Snapdragon device exposing `vendor.qti.hardware.display.config.IDisplayConfig`. Exynos/MediaTek devices or firmware that restricts `requestDisplayModes` / `RESTRICT_DISPLAY_MODES` for shell UID `2000` cannot force external display modes. Wireless DeX reports Android Miracast modes only. |
| **Multi Monitor** (`:feature-multimonitor`) | Samsung Wireless DeX, a compatible **Miracast receiver**, and Shizuku | Samsung firmware determines whether wired and wireless DeX can run together. Pointer movement between screens uses the display topology exposed by Android. |
| **PhoneMirror** (`:feature-phonemirror`) | Android 12+, active **Samsung DeX** session (wired, wireless, or DeX Web) | Mirrors and controls your phone screen inside DeX (in-app panel or bottom-right floating PiP window). Includes a switch to keep the physical phone screen off during DeX while automatically waking for biometric prompts (`BiometricPrompt`). Floating PiP requires the "Display over other apps" permission. |
| **DeX Web** (`:feature-dexweb`) | **Android 14 (API 34) or later** | **Internal Wireless DeX** mode requires a Samsung device with Wireless DeX (`SemWifiDisplayConfig`). It streams H.264 to Chrome over LAN. |
| **S Pen Air Mouse** (`:feature-spen`) | Android 12+, Samsung device with `com.sec.feature.spen_usp` and an **Air Actions (BLE) S Pen** | The **S Pen** menu appears only on devices reporting Samsung's S Pen feature flag (hidden automatically on non-S Pen devices). Requires an APK built with the two Samsung S Pen Remote SDK JARs, **Air actions** enabled in One UI, plus **Nearby devices** and **Notifications** permissions. |
| **Battery protection** (`:feature-bypass`) | Android 12+, Samsung One UI with **Maximum battery protection** settings | Reads/writes Samsung's Battery protection settings (`protect_battery`, `battery_protection_threshold`, `battery_protection_recharge_level`) from **20% to 100%** (1% steps). **Live Updates** notifications require Android 16 (API 36) or later. Custom charge thresholds do not apply on non-Samsung devices without these One UI settings. |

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

Miracast and DeX Web's **Internal Wireless DeX** use the same Wireless Display service. End the active wireless session before switching between these modes. DeX Web's **Virtual display** mode can run alongside Miracast. [DeX Web Usage Guide (VI)](feature-dexweb/USAGE.md)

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

The modular architecture separates the Base Host (`:app` + Core) from the 6 dynamic feature splits (`displaycontrol`, `bypass`, `phonemirror`, `multimonitor`, `dexweb`, `spen`), with version metadata in `lab-version.properties`:

1. **Build & stage immutable catalog (`Modular Build and Catalog`, `.github/workflows/modular-build.yml`):** Run via `workflow_dispatch` (with `channel` set to `catalog-only` or `acceptance`; automatic `push` triggers are temporarily disabled for manual release control). It runs Python unit tests (`scripts/test_*.py`), `:checkFeatureIsolation`, module unit tests, `:app:lintDebug`, and `scripts/build-lab.sh` (`:app:bundleRelease` + `bundletool` + `apksigner` + `scripts/lab-catalog.py generate`), then publishes the signed Base + 6 split APKs to `ota-catalog/catalog/<buildId>/` without changing `latest.json`.
2. **Real-device acceptance:** Install and verify the staged candidate on real Samsung hardware before public release (see [0.4.29 Acceptance & Release Record](docs/releases/0.4.29.md)).
3. **Promote & publish GitHub Release (`Publish DeX Advanced Release`, `.github/workflows/publish-apk.yml` → `.github/workflows/android-release.yml`):** Run via `workflow_dispatch` with the accepted `build_id`. Without rebuilding, it verifies all 7 APKs in `ota-catalog/catalog/<build_id>/`, promotes `ota-catalog/latest.json` (for stable releases), and creates the GitHub Release `<hostVersionName>` attaching **only** the accepted Base APK named `DeX-Advanced-<version>.apk` (preserving legacy `<= 0.4.28` GitHub Release OTA compatibility). [GitHub Releases](https://github.com/bjendaik/DexAdvanced/releases)

Run the one-time setup below using the GitHub CLI (signed in with permission to manage repository Actions secrets). Use the same keystore that signed earlier DeX Advanced releases so updates can install over existing builds, and point the last argument to the folder containing the two Samsung S Pen SDK JARs:

```bash
bash scripts/configure-github-release.sh bjendaik/DexAdvanced /path/to/signing.keystore /path/to/spen/libs
```

Inside the app, go to **Settings → Software update** (and **Module Center**) to check `ota-catalog/latest.json` and install paired Base + split updates directly via `PackageInstaller`. Release notes shown on GitHub Releases are read from `app/src/main/res/raw/release_notes.txt` (Vietnamese) and `app/src/main/res/raw-en/release_notes.txt` (English), with `versionName` on the first line followed by the changelog.

---

## Modules & Architecture

| Module | Source | Notes |
|---|---|---|
| **DeX Auto Hz** | `SDA-1.10.3-source.zip` | Java, AIDL, JNI (`libdexddc.so`), widget, and background service in `:feature-display`. Powers the **Display** page. |
| **Multi Monitor** | Built in `:feature-multimonitor` | Miracast discovery and connection, saved receivers, and native Android pointer layout. |
| **PhoneMirror** | Built in `:feature-phonemirror` | Mirrors and controls the phone screen on DeX (in-app or floating PiP), supports always-off phone screen on DeX and automatic wake on biometric prompts. |
| **S Pen Air Mouse** | `S-Pen-Air-Mouse-DeX-1.3.7-Chuyen-Du-An.zip` ([bjendaik/S-Pen-Air-Mouse-Dex @ 1c2bf04](https://github.com/bjendaik/S-Pen-Air-Mouse-Dex/tree/1c2bf0455f28de50ddaead3303c0b1de1269881c)) | Kotlin, AIDL, JNI, and unit tests in `:feature-spen`. Packages the two Samsung SDK JARs. |
| **Battery protection** | `SamsungChargingDisplayTest.zip` v0.6 | Maximum battery protection controller, `BatteryManager` reader, widget, overlay, notifications, and diagnostics across `:feature-bypass`, `:charging-data`, and `:charging-presentation`. |
| **DeX Web** | `DeX-Web-0.1.8-DexAdvanced.zip` | Appears as **DeX Web** in the main menu on Android 14+. Supports Wireless DeX or virtual displays in Chrome with mouse, keyboard, and LAN file transfer. [DeX Web Usage Guide (VI)](feature-dexweb/USAGE.md) |

### Key Module Details

- **DeX Auto Hz (`:feature-display`):** Identifies displays by Display ID and hardware ID; supports Samsung High Refresh, Android display modes, or Qualcomm `IDisplayConfig` depending on firmware, with SurfaceFlinger pacing and automatic rollback on wired disconnect or after the 15-second confirmation timeout. Includes `TelemetryWidget`, `FloatingWidgetService`, and `BootReceiver`.
- **S Pen Air Mouse (`:feature-spen`):** Supports ×1–×4 sensitivity (100%–400%), quick press for left-click, 500 ms hold-still + release for right-click, hold + move for drag, scroll, Back/Next gestures, center/90° calibration, auto-reconnect, and auto-start on pen removal via `MouseSessionService` and `ShellMouse` (UHID/`uinput` under `UID 2000`).
- **Battery protection (`:feature-bypass`):** Sets charge limits from 20% to 100% manually or automatically when a wired external display is connected (when DeX Advanced is open and Shizuku is ready), logs changes before applying, and restores prior Samsung settings when unplugging or stopping via **Restore charging settings**.
- **App shell (`:app`, `:core-shizuku`, `:core-notifications`):** Compose Material 3 UI with responsive bottom/left navigation (switches at `840dp`), side-by-side panels on **Display** (`≥ 560dp` content width), Light/Dark/System themes, Vietnamese & English UI, JSON settings backup/restore, and shared Shizuku state.

---

## Preparing the Samsung S Pen SDK (Local Builds)

The Kotlin integration code is included in public checkouts ([SpenSource.kt](feature-spen/src/main/java/vn/spenairmouse/dex/SpenSource.kt) · [MouseSessionService.kt](feature-spen/src/main/java/vn/spenairmouse/dex/MouseSessionService.kt) · [Samsung S Pen Remote SDK Docs](https://developer.samsung.com/galaxy-spen-remote/s-pen-remote-sdk.html)).

To build with S Pen hardware support, download **S Pen Remote SDK 1.0.1** from [Samsung Developer](https://developer.samsung.com/galaxy-spen-remote/download.html) and extract both JARs from the repository root:

```bash
unzip -j /path/to/S-Pen-Remote-SDK-2-JAR.zip '*sdk-v1.0.0.jar' '*spenremote-v1.0.1.jar' -d feature-spen/libs
```

Gradle expects `feature-spen/libs/sdk-v1.0.0.jar` and `feature-spen/libs/spenremote-v1.0.1.jar` (supplied via the `SPEN_SDK_BASE64` secret in GitHub Actions). Redistribution is subject to [Samsung Developer License Terms](https://developer.samsung.com/end-user-license?location=global&version=1).

---

## Building & Testing Locally

1. Install **JDK 17**, **Android SDK Platforms 35 & 36**, **Build Tools 35.0.0**, and **NDK 27.2.12479018**. Set `ANDROID_HOME` or `sdk.dir` in `local.properties`.
2. Add the two Samsung S Pen JARs to `feature-spen/libs/` (see [Preparing the Samsung S Pen SDK](#preparing-the-samsung-s-pen-sdk-local-builds)).
3. Run unit tests, Lint, and build/install the debug APK (`-PrequireSpenSdk=true` fails the build if either JAR is missing):

```bash
./gradlew -PrequireSpenSdk=true testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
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
