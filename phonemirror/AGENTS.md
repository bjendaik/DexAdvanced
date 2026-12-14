# Module: PhoneMirror (`:phonemirror`)

## Chức năng
- Phản chiếu màn hình điện thoại (Display 0) lên cửa sổ ứng dụng trên màn hình DeX hoặc PiP nổi (`PhoneMirrorOverlayService`) qua `VirtualDisplay` hoặc `FrameCapture`.
- Điều khiển cảm ứng, cuộn, phím cứng, thanh điều hướng và tắt màn hình vật lý điện thoại (`DexScreenOffService` + `PhoneMirrorShellService`) có đánh thức sinh trắc học tự động.

## Hợp đồng Core & Bridge
- Implement `com.dexadvanced.bridge.ModularFeature` tại `com.dexadvanced.lab.phonemirror.PhoneMirrorFeatureEntry`.
- `DexScreenOffService` và Shizuku transport dùng chung nằm trong Base `:core-shizuku`. PhoneMirror và Display Control dùng cùng trạng thái và cấu hình màn hình điện thoại.
- Đọc `CoreServices.displayState().usesPhonePanelPacing()` để cảnh báo khi Phone Panel Pacing đang dùng.
- Khai báo tài nguyên qua `CoreServices.resources()`:
  - `display.virtual.mirror`
  - `input.injection.phone`
  - `overlay.window`
  - `display.phone.power`
- Phục hồi an toàn: `PhoneScreenRecovery` trong `:core-shizuku` đảm bảo có thể bật sáng lại màn hình vật lý ngay cả sau process death / tháo cáp / gỡ split nếu Shizuku sẵn sàng.

## Build & Test
- `./gradlew :phonemirror:testDebugUnitTest :app:lintDebug`
