# Module: Phone Mirroring (`:phonemirror`)

## Features
- Mirror the phone screen (Display 0) into an app window on a DeX display or floating PiP (`PhoneMirrorOverlayService`) using `VirtualDisplay` or `FrameCapture`.
- Support touch, scrolling, hardware keys, navigation controls and turning off the phone's physical display (`DexScreenOffService` + `PhoneMirrorShellService`), with automatic wake for biometric authentication.

## Core & Bridge Contracts
- Implement `com.dexadvanced.bridge.ModularFeature` in `com.dexadvanced.lab.phonemirror.PhoneMirrorFeatureEntry`.
- Shared `DexScreenOffService` and Shizuku transport live in Base `:core-shizuku`. Phone Mirroring and Display Control share the same phone display state and configuration.
- Read `CoreServices.displayState().usesPhonePanelPacing()` to warn when Phone Panel Pacing is active.
- Declare resources through `CoreServices.resources()`:
  - `display.virtual.mirror`
  - `input.injection.phone`
  - `overlay.window`
  - `display.phone.power`
- Safe recovery: `PhoneScreenRecovery` in `:core-shizuku` ensures that the physical phone display can be turned back on even after process death, cable removal or split removal, provided Shizuku is available.

## Build & Test
- `./gradlew :phonemirror:testDebugUnitTest :app:lintDebug`
