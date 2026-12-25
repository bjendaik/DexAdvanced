# Multi Monitor 1.2.0 (Stable)

Ngày phát hành: `2026-12-25`  
Phạm vi: **Module-only OTA** (`multimonitor`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và các module khác.

## Phê duyệt & nghiệm thu thiết bị thật

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI 9 (`platform 180000`), Shizuku UID 2000 (không root).
- **Người nghiệm thu & phê duyệt:** Chủ dự án Hữu Biên (`bjendaik`), xác nhận ngày `2026-12-25`.
- **Nguồn phát hành:** Nguyên trạng source ứng viên cuối `1.2.0-dev.16` (commit `a74dd558dbf3fc7979afb6ac40f3469a906b7953`, người dùng gọi là DEV15; không chỉnh sửa thuật toán hay bổ sung tính năng).

## Changelog

### Tiếng Việt
- Hỗ trợ kéo và thả cửa sổ ứng dụng giữa nhiều màn hình DeX.
- Hỗ trợ bật/tắt di chuyển chuột sang màn hình chính ngay trong DexAdvanced.
- Đồng bộ hai chiều với Samsung DeX Settings.
- Cải thiện độ ổn định khi kéo cửa sổ qua rìa màn hình.
- Khắc phục hiện tượng màn hình điện thoại tự sáng do cơ chế reset chuột.
- Khắc phục lỗi kết nối Miracast đồng thời với màn hình có dây đã được kiểm thử.
- Tối ưu giao diện và bổ sung chú thích tính năng.

### English
- Supports dragging and dropping app windows between multiple DeX displays.
- Adds a direct switch to flow the pointer to the device's main screen right inside DexAdvanced.
- Syncs two-way with Samsung DeX Settings via ContentObserver.
- Improves window drag stability across display edges.
- Fixes the device screen waking unexpectedly caused by mouse reset routing.
- Fixes the tested Miracast simultaneous connection failure with a wired display.
- Streamlines the UI and adds standard hover tooltips for both switches.

## Cấu hình giữ nguyên

- **Edge Trigger:** cố định `2 dp` (tối đa 1 lần reset mỗi phiên kéo, không thêm delay).
- **Reset Target:** cố định `External Display` (ưu tiên màn hình có dây, sau đó Miracast; không fallback về `display 0`).
- **Window Drag Assist:** mặc định `ON` nếu chưa có lựa chọn đã lưu; chỉ hiển thị khi có `>= 2` màn hình thực tế tham gia topology; tôn trọng trạng thái bật/tắt của người dùng.
- **Quyền / hiển thị ảo:** không yêu cầu root, không tạo thêm màn hình ảo phục vụ reset.
- **Công tắc chuột sang màn hình chính:** đọc/ghi trực tiếp `Settings.Secure` (`include_default_display_in_topology`, `1`/`0`) với đồng bộ hai chiều `ContentObserver`.
- **Báo cáo lỗi (DiagnosticLog):** tích hợp sẵn vào hệ thống Báo cáo lỗi trong Cài đặt (`DiagnosticLog` + `BugReport`), ghi nhận lỗi thực tế (Window Drag Assist, Edge Trigger, External Reset Target, `include_default_display_in_topology`, Shizuku binding), giữ lại lỗi đã tự phục hồi, kèm trạng thái màn hình, ngưỡng `2 dp`, số lần reset thành công/thất bại; phân biệt rõ `[DIAGNOSTIC]` và `[ERROR]`, không báo lỗi khi tính năng chỉ đang bật và không thu thập dữ liệu nhạy cảm.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Stable cũ để rollback (`1.1.1`):** `ota-catalog/catalog/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/` (`295,206` bytes, SHA-256 `7d15a8014510abcbf98f6cf9890f739bb6b2c56ef5fd1de7e618228d7cac6f44`).
- **DEV nghiệm thu trước phát hành (`1.2.0-dev.16`):** `ota-catalog/module-updates/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/efda59f23b4f6e671897128d32e0a0c9104187edf3779c01af3a97d62e4b7f2d/DexAdvanced-multimonitor.apk` (`459,046` bytes, commit `a74dd558dbf3fc7979afb6ac40f3469a906b7953`).
