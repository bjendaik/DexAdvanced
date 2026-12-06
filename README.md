# DeX Advanced

**DeX Advanced** (`com.dexadvanced.app`) is an Android app built for **non-rooted devices** running **Android 12 (API 31) or later** (`arm64-v8a` and `x86_64`). It brings **DeX Auto Hz**, **PhoneMirror**, **S Pen Air Mouse**, **Battery protection**, and **DeX Web** together into a single APK.

---

## Device Compatibility

### General Requirements
- **Android version:** Android 12 (API 31) or later (`targetSdk = 35`, `compileSdk = 36`).
- **CPU architectures (ABI):** `arm64-v8a`, `x86_64`.
- **Target devices:** **Samsung Galaxy** phones and tablets running **One UI** (with Samsung DeX support). Specific features depend on your hardware, SoC, and firmware:

| Feature / Module | Required Device & Android Version | Compatibility Notes |
|---|---|---|
| **DeX Auto Hz** (`:feature-display`) | Android 12+, Samsung device with **wired Samsung DeX** | Uses `SamsungHighRefresh` (`IMultiTaskingBinder`), `SurfaceFlinger`, and `IDisplayManager`. Reading/changing **Qualcomm** display timings requires a Qualcomm Snapdragon device exposing `vendor.qti.hardware.display.config.IDisplayConfig`. Exynos/MediaTek devices or firmware that restricts `requestDisplayModes` / `RESTRICT_DISPLAY_MODES` for shell UID `2000` cannot force external display modes. Wireless DeX reports Android Miracast modes only. |
| **PhoneMirror** (`:feature-phonemirror`) | Android 12+, active **Samsung DeX** session (wired, wireless, or DeX Web) | Mirrors and controls your phone screen inside DeX (in-app panel or bottom-right floating PiP window). Includes a switch to keep the physical phone screen off during DeX while automatically waking for biometric prompts (`BiometricPrompt`). Floating PiP requires the "Display over other apps" permission. |
| **DeX Web** (`:feature-dexweb`) | **Android 14 (API 34) or later** | **Internal Wireless DeX** mode requires a Samsung device with Wireless DeX (`SemWifiDisplayConfig`). **Virtual display (30 FPS)** creates an Android secondary display and streams H.264 to Chrome over LAN (resolutions up to 4K depend on the hardware video encoder). |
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
1. Install **Shizuku** (v13 or later) from [shizuku.rikka.app/download](https://shizuku.rikka.app/download).
2. Enable **Developer options** on your phone and turn on **Wireless debugging** (or use USB debugging from a PC).
3. Open Shizuku and choose **Start via Wireless debugging** (or start it via `adb`) so Shizuku runs as **ADB shell (UID 2000)**. See the [Shizuku setup guide](https://shizuku.rikka.app/guide/setup/).
4. Open **DeX Advanced** → go to **Settings → Shizuku → Manage Shizuku access** → tap **Allow**.
5. *(Recommended on One UI)* Set battery usage to **Unrestricted** for both **Shizuku** and **DeX Advanced** so One UI does not kill background services when the phone screen turns off.

---

## Tested Devices

Based on test logs and documentation in this repository:

- **Samsung Galaxy S24 Ultra (`SM-S928B`):** Primary real-device test hardware for the full app — covering **DeX Auto Hz** (wired DeX, wireless DeX, 15-second confirmation rollback, cable disconnect restore), **PhoneMirror** (in-app view & floating PiP, phone screen-off toggle, biometric auto-wake), **S Pen Air Mouse**, **Battery protection** (20%–100%), and **DeX Web** (confirmed working on `SM-S928B` running **Android 17** since standalone DeX Web 0.1.1).
- **Variant reference:** Qualcomm `IDisplayConfig` AIDL handling also references research documented for the **Galaxy S24 Ultra (`SM-S928U`)**.
- **Other Samsung Galaxy / Android devices:** No direct on-device test results are recorded in this repository yet. Other Galaxy devices (One UI 5.1+ / Android 12+) or Android 14+ devices using DeX Web's Virtual display mode may work partially depending on firmware, SoC, and permissions granted to `UID 2000`.

---

## Automated GitHub Releases

Open the project from the repository root. To publish a new release, bump both `versionCode` and `versionName` in `app/build.gradle.kts`, then commit and push to `main`. The **Publish DeX Advanced APK** workflow runs unit tests and Android Lint, builds the release APK, verifies the signing certificate, and publishes the APK to [GitHub Releases](https://github.com/bjendaik/DexAdvanced/releases) using `versionName` as the tag. If the tag already has a release, the workflow only runs build and checks.

Run the one-time setup below using the GitHub CLI (signed in with permission to manage repository Actions secrets). Use the same keystore that signed earlier DeX Advanced releases so updates can install over existing builds, and point the last argument to the folder containing the two Samsung S Pen SDK JARs:

```bash
bash scripts/configure-github-release.sh bjendaik/DexAdvanced /path/to/signing.keystore /path/to/spen/libs
```

Once configured, you can also trigger **Actions → Publish DeX Advanced APK → Run workflow** on the default branch to rebuild the current version. Keystore and Samsung SDK files are loaded from GitHub Actions secrets during CI builds.

Inside the app, go to **Settings → Software update** to view release notes and download newer versions directly from GitHub Releases, then tap **Install** to launch the Android package installer. Release notes shown in-app and on GitHub Releases are read from `app/src/main/res/raw/release_notes.txt` (Vietnamese) and `app/src/main/res/raw-en/release_notes.txt` (English), with `versionName` on the first line followed by the changelog.

### Reusing the Release Workflow for Another Android Project

Copy `.github/workflows/android-release.yml`, `.github/workflows/publish-apk.yml`, and `scripts/configure-github-release.sh` to the root of your repository. Update the workflow names, branches, `apk_name`, `sdk_packages`, and `build_tools` as needed. For standard Android projects without the Samsung S Pen SDK, remove `require_spen_sdk` and `spen_sdk`, run the script with the first two arguments, and update `certificate_sha256` to match your signing key (or omit it if no previous release exists).

---

## Modules & Architecture

| Module | Source | Notes |
|---|---|---|
| **DeX Auto Hz** | `SDA-1.10.3-source.zip` | Java, AIDL, JNI (`libdexddc.so`), widget, and background service in `:feature-display`. Powers the **Display** page. |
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
./gradlew -PrequireSpenSdk=true :feature-display:testDebugUnitTest :feature-spen:testDebugUnitTest :feature-bypass:testDebugUnitTest :app:lintDebug :app:assembleDebug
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
