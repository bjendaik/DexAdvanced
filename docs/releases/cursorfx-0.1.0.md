# CursorFX 0.1.0 (Stable)

Ngày chuẩn bị phát hành: `2026-12-27`  
Phạm vi: **Module-only OTA (`add-module`)** (`cursorfx`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và các module khác.

## Hồ sơ nghiệm thu & nguồn phát hành

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI 9 (`platform 180000`), Samsung DeX và Shizuku UID 2000 (không root).
- **Người nghiệm thu baseline:** Chủ dự án Hữu Biên (`bjendaik`), đã kiểm thử và xác nhận bản **DEV14 (`0.1.0-dev.14`)** hoạt động ổn định trên thiết bị thật ngày `2026-12-27`.
- **Snapshot DEV14 (Git tag):** `cursorfx-0.1.0-dev.14` → commit `e4027defc2aa239bb61452dceee6360a5f792afe` (GitHub Actions Run `52053747313`).
- **Thay đổi trong `0.1.0` so với DEV14:** chỉ bổ sung **Hướng dẫn sử dụng nhanh (Quick Start Guide)** lần đầu/mở lại, **Tooltip song ngữ VI/EN** (di chuột + nhấn giữ cảm ứng), đồng bộ version string chẩn đoán (`0.1.0`), dọn nhãn DEV/thử nghiệm ở UI, cập nhật `module.json` (`releaseState: "stable"`) và tài liệu phát hành. **Không thay đổi** core logic, render pipeline, hệ số scale `0.9f`, cơ chế fallback hay Multi Monitor.

### Trạng thái kiểm thử
- **Đã xác nhận ổn định trên máy thật ở DEV14 (`0.1.0-dev.14`):**
  - Giao diện 3 tab kiểu trình duyệt hiện đại, đồng bộ màu chữ & sáng/tối DexAdvanced.
  - Bảng chọn màu HSV tái sử dụng và các hiệu ứng con trỏ còn lại (đã loại bỏ Mouse Click Highlight).
  - Đã bỏ nút Chỉnh sửa và ẩn mục chỉnh kích thước riêng; hệ số cố định `0.9f` đồng bộ theo Cài đặt Samsung (`100% → 90%`, `150% → 135%`, `200% → 180%`).
  - Rendering `HardwareNodeCursorView`, độ trễ thấp, custom bitmap/hotspot, chạy nền, fallback cạnh màn hình/Taskbar/App Drawer/cửa sổ hệ thống và tương thích Multi Monitor (di chuyển chuột & kéo cửa sổ xuyên màn hình).
- **Mục mới của `0.1.0` chờ xác nhận nhanh sau khi cài APK Stable:**
  - Hướng dẫn sử dụng nhanh (tự hiện lần đầu, Bỏ qua / Đã hiểu, mở lại từ nút **Hướng dẫn**).
  - Tooltip song ngữ khi hover chuột DeX và nhấn giữ cảm ứng trên 15+ mục ưu tiên.
  - Nâng cấp trực tiếp từ `0.1.0-dev.14` lên `0.1.0` giữ nguyên dữ liệu/cấu hình.

## Hướng dẫn sử dụng nhanh (User Guide)

1. **Bật CursorFX:** Trong **Cài đặt chung**, gạt **Bật CursorFX** (yêu cầu Shizuku UID 2000 đã kết nối). Tắt công tắc sẽ tự khôi phục con trỏ mặc định Samsung.
2. **Chọn hoặc nhập bộ con trỏ:** Mở tab **Giao diện con trỏ**, chọn nhập gói Windows `.zip`/`.inf`/`.theme`, thư mục hoặc file lẻ `.png`/`.cur`/`.ani`.
3. **Áp dụng bộ con trỏ:** Nhấn **Áp dụng** trên bộ con trỏ muốn dùng để kích hoạt ngay trên Samsung DeX. Có thể đặt mặc định, đổi tên, nhân bản, xuất `.zip` hoặc xóa.
4. **Tùy chỉnh vai trò con trỏ:** Mở tab **Tùy chỉnh con trỏ** để chọn/đổi ảnh từng vai trò, chỉnh **Hotspot / Cỡ**, **Áp nhiều vai trò** hoặc **Khôi phục gốc** theo vai trò.
5. **Chọn hiệu ứng và màu sắc:** Mở tab **Hiệu ứng**, chọn hiệu ứng chuyển động (hoặc **Không hiệu ứng**), sau đó chọn màu nhanh hoặc mở **Bảng chọn màu** HSV (vùng SV 2D, thanh Hue, nhập HEX, so sánh màu hiện tại/đang chọn).
6. **Kích thước con trỏ:** Thay đổi trực tiếp trong **Cài đặt Samsung**; CursorFX tự đồng bộ ở hệ số cố định **90%** (`0.9f`) để khớp kích thước gốc Samsung.
7. **Xem lại hướng dẫn & tooltip:** Nhấn nút **Hướng dẫn** trong **Cài đặt chung** để mở lại hướng dẫn bất cứ lúc nào. Di chuột DeX (hoặc nhấn giữ trên màn hình cảm ứng) vào các tab, nút và tùy chọn để xem tooltip song ngữ.

## Changelog

### Tiếng Việt
- Hệ thống con trỏ Hybrid tự động cho Samsung DeX hỗ trợ bộ con trỏ Windows `.cur`/`.ani`/`.zip`, vai trò ngữ cảnh, chỉnh hotspot, hiệu ứng chuyển động và chạy nền qua Shizuku UID 2000.
- Thanh tab ngang kiểu trình duyệt hiện đại nối liền khung nội dung (**Giao diện con trỏ**, **Tùy chỉnh con trỏ**, **Hiệu ứng**) đồng bộ bảng màu sáng/tối DexAdvanced và Bảng chọn màu HSV tái sử dụng (SV pad 2D, thanh Hue, màu phổ biến, nhập HEX, xem trước trực tiếp).
- Bổ sung Hướng dẫn nhanh khi mở lần đầu (có thể mở lại bất cứ lúc nào) cùng tooltip song ngữ khi di chuột hoặc nhấn giữ cảm ứng trên các tab, nút thao tác, vai trò, Color Picker và cài đặt DeX.
- Tương thích ổn định với Multi Monitor nhờ cơ chế fallback cạnh nối từ `DisplayTopology`, chống dao động, fallback Taskbar/App Drawer/cửa sổ hệ thống và di chuyển con trỏ/kéo cửa sổ xuyên màn hình mượt mà.
- Gỡ bỏ an toàn Mouse Click Highlight (kể cả cấu hình cũ) và cố định hệ số kích thước CursorFX ở 90% (`0.9f`) so với kích thước đồng bộ từ Cài đặt Samsung (`100% → 90%`, `150% → 135%`, `200% → 180%`).
- Tinh gọn giao diện Stable: bỏ nút Chỉnh sửa và mục chỉnh cỡ riêng, gỡ nhãn DEV/thử nghiệm không cần thiết, giữ nguyên hệ thống chẩn đoán, dữ liệu người dùng và toàn bộ độ ổn định của DEV14.

### English
- Automatic Hybrid Cursor engine for Samsung DeX supporting custom Windows `.cur`/`.ani`/`.zip` themes, contextual cursor roles, hotspot editing, motion effects, and background runtime via Shizuku UID 2000.
- Modern connected browser-style tabs (**Cursor Theme**, **Cursor Customization**, **Effects**) with unified DexAdvanced Light/Dark theme tokens and a reusable HSV Color Picker (2D SV pad, Hue bar, presets, HEX input, and live preview).
- Added a first-launch and reopenable Quick Start Guide plus bilingual hover and touch long-press tooltips across tabs, theme actions, role controls, Color Picker, and DeX settings.
- Full Multi Monitor compatibility with `DisplayTopology` shared-edge native fallback, anti-oscillation hysteresis, Taskbar/App Drawer/protected window fallbacks, and seamless cross-display pointer and window dragging.
- Retired Mouse Click Highlight safely (including legacy configurations) and fixed CursorFX scale at 90% (`0.9f`) relative to Samsung's synced pointer size (`100% → 90%`, `150% → 135%`, `200% → 180%`).
- Streamlined Stable interface by removing redundant Edit and separate cursor size controls, cleaning up DEV/experimental labels, and preserving full diagnostics, data integrity, and DEV14 behavior.

## Thành phần DEV14 & Multi Monitor được bảo toàn

- **Scale cố định:** `SamsungPointerSizeSync.CURSORFX_SCALE_FACTOR = 0.9f` (một điểm tính toán duy nhất cho preview, bitmap, overlay và native fallback; đồng bộ hai chiều `mouse_pointer_size_step` giữ nguyên).
- **Pipeline & runtime:** `HardwareNodeCursorView`, hardware acceleration, Choreographer scheduling, Frame Readiness Handshake, foreground service, background runtime, click-through overlay, custom bitmap & hotspot.
- **Fallback & Multi Monitor:** Screen Edge Fallback từ `DisplayTopology`, Taskbar/App Drawer/protected system window fallback, native cursor visibility. **0 thay đổi** ở `multimonitor/`, `WindowDragAssist`, `app/` (Base) hay `core-*` (Core).
- **Quyền & dữ liệu:** giữ nguyên `Shizuku (UID 2000)` và `INJECT_EVENTS (Shell)`; không thêm quyền mới; dữ liệu/cấu hình cũ từ DEV14 giữ nguyên khi nâng cấp (`cursorfx_ui_prefs` chỉ lưu trạng thái đã xem hướng dẫn nhanh).

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **DEV14 đã nghiệm thu để rollback (`0.1.0-dev.14`):** Tag `cursorfx-0.1.0-dev.14`, commit `e4027defc2aa239bb61452dceee6360a5f792afe`, GitHub Actions Run `52053747313`, APK SHA-256 `cde61c1ec457255a697c3fdc566d94ca8870064e36f31569bc3fa88642b2bdb3` (`1,163,629` bytes).
