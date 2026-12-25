# DeX Live Wallpaper 0.2.3 (Stable)

Ngày phát hành: `2026-12-25`  
Phạm vi: **Module-only OTA** (`dexwallpaper`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`), Multi Monitor `1.2.0` Stable và các module khác.

## Phê duyệt & nghiệm thu thiết bị thật

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI 9 (`platform 180000`), Shizuku UID 2000 (không root).
- **Người nghiệm thu & phê duyệt:** Chủ dự án Hữu Biên (`bjendaik`), xác nhận ngày `2026-12-25`.
- **Nguồn phát hành:** Ứng viên `0.2.3-dev.2` (commit `077f3092d1bc44e6b4c700be83e210c88b11659a`, Run `51811389889`); giữ nguyên cơ chế đã nghiệm thu, chỉ nâng `version` lên `0.2.3`, chuyển `releaseState` sang `stable`, cập nhật tooltip/header bỏ nhãn DEV và mô tả restart 5 phút cũ.

### Kết quả đã xác nhận trên máy thật
- Áp dụng hình nền động thành công.
- Không còn lỗi `BIND_TIMEOUT` của DEV1.
- Hình nền tiếp tục phát sau mốc 5 phút.
- Không còn hiện tượng chớp đen rồi phát lại.
- Video phát liên tục mà không cần watchdog.
- Khi bật Live Wallpaper, `stay_awake_demo_enabled` bằng `1`.
- Khi tắt Live Wallpaper, giá trị được khôi phục chính xác về `null`.

## Changelog

### Tiếng Việt
- Khắc phục hiện tượng hình nền động DeX bị dừng sau 5 phút.
- Loại bỏ cơ chế tự khởi động lại video định kỳ, giúp hình nền phát liên tục và hạn chế chớp đen.
- Cải thiện độ ổn định kết nối Shizuku.
- Tự động khôi phục cài đặt hệ thống ban đầu khi tắt hình nền động.

### English
- Fixed DeX live wallpaper stopping after five minutes.
- Removed automatic video restarts for smoother continuous playback without black flashes caused by recovery.
- Improved Shizuku UserService connection reliability.
- Automatically restores the original system setting when live wallpaper is disabled.

## Cơ chế giữ nguyên

- **Samsung native video wallpaper:** `which=9`, giữ nguyên hình nền điện thoại.
- **Khắc phục dừng sau 5 phút:** đặt `Settings.Global` `stay_awake_demo_enabled=1` qua Shizuku trước khi khởi tạo video wallpaper (bỏ qua timer `autoReleaseDispatcher` 300000ms của One UI).
- **Recovery journal:** lưu đồng bộ giá trị gốc (`null`, `0`, hoặc `1`) trước khi ghi, không ghi đè backup ở lần apply sau, không nhận quyền sở hữu nếu gốc đã là `1`, khôi phục chính xác khi tắt/ngắt DeX/lỗi apply/cập nhật/gỡ module mà không ghi đè thay đổi từ bên ngoài.
- **Watchdog:** `WATCHDOG_ENABLED = false` mặc định (không khởi chạy `DexWallpaperGuardService`, không tự restart, giữ source code dự phòng).
- **Shizuku UserService:** tuần tự hóa qua `sessionMutex`, tái sử dụng một phiên `IDexWallpaperProbe` duy nhất, bind trên `Dispatchers.Main`, xử lý `onBindingDied`/`onNullBinding`, giữ nguyên `BIND_TIMEOUT = 8000ms`.
- **Chẩn đoán & Recovery:** tích hợp `DiagnosticLog`, `BugReport` (≤ 12 dòng) và `CoreServices.recovery()`.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Stable cũ để rollback (`0.2.2`):** `ota-catalog/catalog/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/` (`426362` bytes, SHA-256 `6c108cc28da88baaf22cd121467f754b208e3c64e076e27a7a443b20f68ad84d`).
- **DEV nghiệm thu trước phát hành (`0.2.3-dev.2`):** `ota-catalog/module-updates/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/02c4ade6255bd6c3f2322bf2213a19e2bb17c50b4fde78269c5b957d0b82c1b0/DexAdvanced-dexwallpaper.apk` (`500090` bytes, commit `077f3092d1bc44e6b4c700be83e210c88b11659a`).
