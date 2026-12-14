# Module: Multi Monitor (`:multimonitor`)

## Chức năng
- Dò tìm và kết nối màn hình Miracast / Wireless DeX qua Shizuku `MultiMonitorService`.
- Sắp xếp vị trí con trỏ giữa các màn hình (`PointerLayoutPanel` + `PointerLayoutStore`).
- Sử dụng `WiredDisplayRecovery` từ `:core-shizuku` và `WirelessDisplaySetting` để hoàn nguyên `wifi_display_on` khi ngắt cáp hoặc dừng phiên.

## Hợp đồng Core & Bridge
- Implement `com.dexadvanced.bridge.ModularFeature` tại `com.dexadvanced.lab.multimonitor.MultiMonitorFeatureEntry`.
- Khai báo tài nguyên qua `CoreServices.resources()`:
  - `display.wireless.miracast`
  - `display.pointer.layout`
- Đăng ký `RecoveryRegistry.Provider` qua `CoreServices.recovery()` để kiểm tra và khôi phục `wifi_display_on`.

## Build & Test
- `./gradlew :multimonitor:testDebugUnitTest :app:lintDebug`
