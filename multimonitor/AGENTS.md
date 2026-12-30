# Module: Multi Monitor (`:multimonitor`)

## Features
- Discover and connect Miracast displays / Wireless DeX through Shizuku `MultiMonitorService`.
- Arrange pointer positions across displays (`PointerLayoutPanel` + `PointerLayoutStore`).
- Use `WiredDisplayRecovery` from `:core-shizuku` and `WirelessDisplaySetting` to restore `wifi_display_on` when the cable is disconnected or the session ends.

## Core & Bridge Contracts
- Implement `com.dexadvanced.bridge.ModularFeature` in `com.dexadvanced.lab.multimonitor.MultiMonitorFeatureEntry`.
- Declare resources through `CoreServices.resources()`:
  - `display.wireless.miracast`
  - `display.pointer.layout`
- Register a `RecoveryRegistry.Provider` through `CoreServices.recovery()` to check and restore `wifi_display_on`.

## Build & Test
- `./gradlew :multimonitor:testDebugUnitTest :app:lintDebug`
