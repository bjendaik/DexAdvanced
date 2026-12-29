# Display Control 1.2.0 (Stable)

Ngày phát hành: `2026-12-29`  
Phạm vi: **Module-only OTA (`module-only`)** (`displaycontrol`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và toàn bộ các module khác.

## Hồ sơ nghiệm thu & nguồn phát hành

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI platform `180000`, Samsung DeX và Shizuku UID 2000 (không root).
- **Người nghiệm thu:** Chủ dự án Hữu Biên (`bjendaik`), đã cài đặt và kiểm thử thực tế **Display Control `1.2.0-dev.13`** trên Samsung Galaxy S24 Ultra ngày `2026-12-29`, xác nhận hoạt động ổn định, đáp ứng nhu cầu sử dụng và đồng ý phát hành chính thức **Display Control `1.2.0` Stable**.
- **Snapshot DEV13 đã nghiệm thu:** commit `f4354fffe46df7f3f3114505010b778e07682714` (GitHub Actions Run `52413163304`, catalog `c4556f6ae7c32bb8431645376761fae9a82dd6b9`, artifact `DexAdvanced-displaycontrol-1.2.0-dev.13` ID `18097889898`, APK SHA-256 `a8761f82a6d538ee7550b9c12c2940b2ee6b5e25088f3bfbf50d913f904750be`, `5,685,534` bytes).
- **Đóng băng mã nguồn:** giữ nguyên 100% mã nguồn chức năng, giao diện, `USER_SERVICE_VERSION` (`92`), `QualcommModeController`, `ExternalPacesetter`, `ExternalDisplayModeController`, `DexScaleController`, `DisplayUserService`, `DisplayPanel`, `SamsungHighRefresh` và `PhoneScreenWakeGuard` của DEV13; chỉ cập nhật metadata phát hành (`displaycontrol/module.json`) và tài liệu nghiệm thu này.

## Changelog

### Tiếng Việt
- Cải thiện độ ổn định điều khiển màn hình DeX và khả năng nhận diện màn hình trên DeX có dây, Miracast, DeX nội bộ, DeX Web và màn hình điện thoại.
- Chuẩn hóa và tối ưu lựa chọn độ phân giải logic (HD, Full HD, 2K, 4K), tỷ lệ màn hình, tần số quét và hỗ trợ tinh chỉnh DPI từ 25% đến 200%.
- Cập nhật giao diện tức thời ngay sau khi áp dụng cấu hình; bổ sung cơ chế đánh thức màn hình điện thoại trước khi thay đổi tần số quét hoặc bật/tắt Samsung High Refresh (hoạt động độc lập).
- Tinh giản giao diện điều khiển màn hình, loại bỏ hoàn toàn các dòng trạng thái kỹ thuật thừa; giữ nguyên bố cục hai cột thích ứng, nút Giữ/Hủy kèm đếm ngược hoàn tác, hiển thị FPS gọn ở tiêu đề và tooltip danh sách mode hỗ trợ.
- Giữ nguyên cơ chế Qualcomm High Refresh cùng nguồn nhịp màn hình ngoài và chuyển đầy đủ thông tin chẩn đoán kỹ thuật vào Báo cáo lỗi.

### English
- Improved DeX display control stability and display detection across wired DeX, Miracast, internal DeX, DeX Web, and phone displays.
- Standardized and refined logical resolution (HD, Full HD, 2K, 4K), aspect ratio, refresh rate selection, and DPI scaling from 25% to 200%.
- Ensured immediate UI synchronization after applying settings and added automatic phone screen wake protection before changing refresh rates or toggling independent Samsung High Refresh.
- Streamlined the Display Control UI by removing redundant technical status text while preserving responsive two-column layout, Keep/Cancel confirmation with revert countdown, clean header FPS readout, and supported display modes tooltip.
- Preserved Qualcomm High Refresh and external display pacing controls while moving technical diagnostics into Bug Report.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Chính sách Android `versionCode`:** theo chuẩn module-only OTA (`docs/module-only-ota.md`), Split APK giữ `versionCode: 120` khớp Base đích; phiên bản logic `1.2.0` (`stable`) nâng cấp trực tiếp từ `1.1.0` và `1.2.0-dev.13` qua Trung tâm module (người dùng phổ thông không cần bật Developer Mode) và bảo toàn dữ liệu, cấu hình cùng thứ tự ghim module.
- **Stable trước đó (`1.1.0`) giữ nguyên trong catalog Base bất biến:** `ota-catalog/catalog/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/catalog.json`, APK SHA-256 `a7e67b5a2af462f9045be82626c3ebec06d2bacdcf165580b1fce21cac681db7` (`5,599,518` bytes).
- **Phạm vi thay đổi so với DEV13:** chỉ sửa `displaycontrol/module.json` và thêm `docs/releases/displaycontrol-1.2.0.md`; **0 thay đổi** ở mã nguồn chức năng `displaycontrol/src/`, `displaycontrol/build.gradle`, `app/` (Base), `core-*` (Core) hoặc bất kỳ module nào khác.
