# CursorFX 0.1.1 (Stable)

Ngày phát hành: `2026-12-27`  
Phạm vi: **Module-only OTA (`add-module`)** (`cursorfx`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và các module khác.

## Hồ sơ nghiệm thu & nguồn phát hành

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI 9 (`platform 180000`), Samsung DeX và Shizuku UID 2000 (không root).
- **Người nghiệm thu:** Chủ dự án Hữu Biên (`bjendaik`), đã kiểm thử và xác nhận bản **CursorFX `0.1.1-dev.1`** sửa thành công lỗi phục hồi con trỏ khi xem video trên thiết bị thật ngày `2026-12-27`.
- **Snapshot DEV1 đã nghiệm thu:** commit `0d19bb47a793c1af0b1e0bb967e1782172436c3b` (GitHub Actions Run `52070281956`, catalog `e1d74165f1bbd6b7b2c6f874d09de3aaec24b78d`, APK SHA-256 `93825b52e3ff851bdab3646a71c9df8272749d243c163dd73872c9a038f0b281`, `1,229,165` bytes).
- **Thay đổi cuối cùng so với DEV1:** ẩn hai dòng **Trạng thái** (`Đang bật chế độ Native`) và **Màn hình DeX** trong phần **Cài đặt chung** (`CursorFxPanel.kt`) để giao diện gọn hơn và không để khoảng trống thừa. **Giữ nguyên 100%** logic nhận diện và quản lý trạng thái/màn hình DeX bên dưới, cơ chế phục hồi DEV1, Multi Monitor, fallback, renderer, bitmap cache, hệ số kích thước `0.9f`, tooltip và hiệu năng.

## Nguyên nhân gốc đã sửa trong `0.1.1`

1. **Lỗi đỏ giả `"Native Bitmap PointerIcon API is unsupported on this firmware."`**:
   - Trước đây lỗi probe/Binder tạm thời (`!ok`, JSON lỗi, `inputBinderAlive == false`, `BINDER_DEAD`, `IPC_ERROR`, `bind_timeout`) bị gắn nhãn `UNSUPPORTED` và ghi đè cache năng lực `Build.FINGERPRINT` đã xác minh, khiến CursorFX kẹt ở `BLOCKED`.
   - Nay phân loại rõ lỗi tạm thời (`CapabilityStatus.FAILED` + `transientFailure = true`), bảo vệ cache đã xác minh bằng `shouldOverwriteCachedProfile()` (vẫn kiểm tra an toàn trực tiếp, không dùng cache cũ bỏ qua Binder chết), và tái sử dụng backoff có giới hạn của `SessionRecoveryPolicy` (`1.5s`, `4s`, `10s`, sau đó dừng; không bao giờ tự bật lại nếu người dùng đã tắt).
2. **Tự động ẩn con trỏ khi xem video kích hoạt nhầm phục hồi**:
   - Helper thuần `isCursorSampleSystemHidden()` nhận diện chính xác `TYPE_NULL (0)` và `SEM_TYPE_TRANSPARENT (10119)` khi `pointerSource != "unknown"` là trạng thái ẩn có chủ đích của hệ thống.
   - `samplingLoop` không tính đó là `coordinate_stream_lost` hay `cursor_head_draw_stalled`, giữ nguyên session/cache/lease và vẫn giữ fallback Multi Monitor (`pointerOnAnotherDisplay`).
   - `HardwareNodeCursorView` và `HardwareSurfaceCursorView` ẩn sạch cả đầu con trỏ và hiệu ứng chuyển động rồi ngủ idle (`enterIdleSleep()`) — không thêm polling, thread, Binder call hay bitmap mới; tự động vẽ lại ngay khi chuột di chuyển trở lại.

## Changelog

### Tiếng Việt
- Sửa lỗi CursorFX không tự phục hồi sau khi Samsung DeX chủ động ẩn con trỏ (ví dụ khi xem video trên trình duyệt): nhận diện đúng `TYPE_NULL` và con trỏ trong suốt `10119` (khi `InputManager` còn sống) là trạng thái ẩn bình thường thay vì lỗi mất tọa độ, kẹt render hay mất API.
- Loại bỏ lỗi đỏ `UNSUPPORTED` giả do lỗi probe/Binder tạm thời, bảo vệ cache năng lực theo `Build.FINGERPRINT` đã xác minh khỏi bị ghi đè tạm thời và tái sử dụng cơ chế thử lại có giới hạn của `SessionRecoveryPolicy`, đồng thời giữ nguyên kiểm tra an toàn khi Binder chết và lỗi cho firmware thực sự không hỗ trợ.
- Ẩn hai dòng **Trạng thái** (chế độ Native) và **Màn hình DeX** trong phần **Cài đặt chung** (loại bỏ tiêu đề, thông tin trạng thái và khoảng trống thừa) nhưng giữ nguyên toàn bộ logic nhận diện và quản lý trạng thái/màn hình DeX bên dưới.
- Giữ nguyên toàn bộ Stable `0.1.0`: tương thích Multi Monitor, fallback cạnh màn hình/taskbar, hệ số kích thước `90%`, giao diện 3 tab, Color Picker, Hướng dẫn nhanh, tooltip và trạng thái đã bỏ Mouse Click Highlight.

### English
- Fixed CursorFX failing to restore after Samsung DeX intentionally auto-hides the cursor (e.g. during browser video playback): `TYPE_NULL` and Samsung transparent pointer `10119` with live `InputManager` are now handled as normal hidden states instead of coordinate/draw stalls or API loss.
- Eliminated false `UNSUPPORTED` firmware errors caused by transient capability probe or Binder failures, protected verified `Build.FINGERPRINT` capability caches from transient overwrites, and reused bounded `SessionRecoveryPolicy` retries while preserving dead-Binder safety checks and genuine unsupported-firmware errors.
- Hid the cursor status (Native mode) and DeX display status rows inside **General Settings** for a cleaner layout with no extra spacing while preserving all underlying runtime, state, and DeX display management logic.
- Kept full parity with Stable `0.1.0`: Multi Monitor compatibility, DEV12 fallbacks, fixed `90%` scale, connected 3-tab UI, Color Picker, Quick Start Guide, tooltips, and retired Mouse Click Highlight remain unchanged.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Stable `0.1.0` giữ nguyên để rollback:** Tag `cursorfx-0.1.0`, commit `91c3584e25206425d3416ed40659335ca35813a0`, Run `52056412911`, APK SHA-256 `e82714eb7556dec41ea80be6eba86f0576da4f7f994afca20356a5001cf8ef17` (`1,225,069` bytes).
- **Dữ liệu & quyền:** không đổi quyền (`Shizuku UID 2000`, `INJECT_EVENTS`), bảo toàn toàn bộ dữ liệu/cấu hình người dùng khi nâng cấp từ `0.1.0` hoặc `0.1.1-dev.1`.
- **Phạm vi code:** chỉ sửa trong `cursorfx/`; **0 thay đổi** ở `multimonitor/`, `WindowDragAssist`, `app/` (Base) hay `core-*` (Core).
