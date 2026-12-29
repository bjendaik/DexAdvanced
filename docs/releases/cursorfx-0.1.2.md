# CursorFX 0.1.2 (Stable)

Ngày phát hành: `2026-12-27`  
Phạm vi: **Module-only OTA (`add-module`)** (`cursorfx`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và các module khác.

## Hồ sơ nghiệm thu & nguồn phát hành

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI 9 (`platform 180000`), Samsung DeX và Shizuku UID 2000 (không root).
- **Người nghiệm thu:** Chủ dự án Hữu Biên (`bjendaik`), đã kiểm thử thực tế **CursorFX `0.1.2-dev.7`** trên Samsung DeX ngày `2026-12-27` và xác nhận hoạt động ổn định, đồng ý phát hành chính thức Stable `0.1.2`.
- **Snapshot DEV7 đã nghiệm thu:** commit `953fb71d0a1e001dfb2c1e10dc9120c07c3cf80b` (GitHub Actions Run `52105571162`, catalog `f61c1e35d4d64f3986202abc0a5546f60d98fb7d`, artifact ID `17975330163`, APK SHA-256 `6d0c55b91aa016a7a1f58c2a2d26c6a92f2babef00be3f2ad51a8299cc6488eb`, `1,286,509` bytes).
- **Đóng băng tính năng:** giữ nguyên 100% mã chức năng, giao diện, renderer, Native Bitmap, hệ số `0.9f` và logic đồng bộ hai chiều của DEV7; chỉ chuyển metadata/version từ `0.1.2-dev.7` (`dev`) sang `0.1.2` (`stable`).

## Changelog

### Tiếng Việt
- Cải thiện độ ổn định của CursorFX.
- Cải thiện xử lý lỗi Cursor API tạm thời.
- Khắc phục các trường hợp mất phản hồi click chuột.
- Cải thiện kích thước và độ sắc nét Native Bitmap (giữ pipeline DEV3).
- Bổ sung hai tùy chọn kích thước **Bình thường** (`~43px`) và **Lớn** (`~86px`) với hệ số cố định `90%`.
- Đồng bộ kích thước hai chiều với Samsung khi CursorFX đang bật (`mức 1 ↔ Bình thường`, `mức 2 ↔ Lớn`).
- Giới hạn kích thước Samsung tối đa mức `2` qua Shizuku Shell (`/system/bin/settings put/get`) khi CursorFX đang hoạt động; khôi phục đủ 9 mức khi tắt CursorFX.
- Chuyển tùy chọn kích thước về ngay dưới mục **Xem trước trực tiếp** trong **Cài đặt chung**.
- Duy trì khả năng tương thích Multi Monitor, khôi phục con trỏ sau khi xem video, Color Picker, tooltip và hiệu năng hiện có.

### English
- Improved overall CursorFX stability.
- Improved transient Cursor API error handling and bounded runtime recovery.
- Fixed cases of lost mouse click responsiveness.
- Improved Native Bitmap sizing consistency and sharpness (preserving the DEV3 pipeline).
- Added **Normal** (`~43px`) and **Large** (`~86px`) cursor size options with fixed `90%` scaling.
- Added two-way cursor size sync with Samsung Settings while CursorFX is ON (`step 1 ↔ Normal`, `step 2 ↔ Large`).
- Capped Samsung pointer size at step `2` via Shizuku Shell (`/system/bin/settings put/get`) while CursorFX is active; all 9 steps work normally when turned OFF.
- Moved the size selector directly below **Live Preview** in **General Settings**.
- Preserved Multi Monitor compatibility, browser video auto-hide recovery, Color Picker, tooltips, and existing performance.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Chính sách Android `versionCode`:** theo chuẩn module-only OTA (`docs/module-only-ota.md`), Split APK giữ `versionCode: 120` khớp Base đích; phiên bản logic `0.1.2` trong `module.json` nâng cấp trực tiếp từ `0.1.1` và `0.1.2-dev.7` và bảo toàn toàn bộ dữ liệu/cấu hình người dùng.
- **Stable `0.1.1` giữ nguyên để rollback:** Tag `cursorfx-0.1.1`, commit `7d245710f4433da6d58682c00dde5aeaa3eead96`, Run `52072698138`, APK SHA-256 `b0e6569b0e68c385f063b72e05ce76182d0b5b622f68b2312ba5dd2002d4999a` (`1,229,165` bytes).
- **Stable `0.1.0` giữ nguyên để rollback:** Tag `cursorfx-0.1.0`, commit `91c3584e25206425d3416ed40659335ca35813a0`, Run `52056412911`, APK SHA-256 `e82714eb7556dec41ea80be6eba86f0576da4f7f994afca20356a5001cf8ef17` (`1,225,069` bytes).
- **Phạm vi code:** chỉ sửa trong `cursorfx/` và `docs/releases/cursorfx-0.1.2.md`; **0 thay đổi** ở `multimonitor/`, `WindowDragAssist`, `app/` (Base) hay `core-*` (Core).
