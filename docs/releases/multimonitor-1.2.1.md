# Multi Monitor 1.2.1 (Stable)

Ngày phát hành: `2026-12-26`  
Phạm vi: **Module-only OTA** (`multimonitor`) — giữ nguyên Base `0.4.36` (`versionCode: 120`), Core `1.4.1` (API `2`) và các module khác.

## Phê duyệt & nghiệm thu thiết bị thật

- **Thiết bị nghiệm thu:** Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 / One UI (`platform 180000`), Shizuku UID 2000 (không root), màn hình DeX có dây (`1920x1080`) + DeX không dây (`1920x1080`).
- **Người nghiệm thu & phê duyệt:** Chủ dự án Hữu Biên (`bjendaik`), xác nhận nghiệm thu thành công bản `1.2.1-dev.14` trên thiết bị thật và đồng ý phát hành Stable ngày `2026-12-26`.
- **Nguồn phát hành:** Nguồn `1.2.1-dev.14` đã nghiệm thu (commit `634ff22fe254afa988391cc95acc730c725a36b3`, GitHub Actions Run `51944029748`); giữ nguyên toàn bộ cơ chế hoạt động, chỉ cập nhật câu thông báo khóa công tắc sang "màn hình chính" (VI/EN, bảo toàn resource ID), đặt `version: "1.2.1"`, `releaseState: "stable"`, `distributionApproved: true` và cập nhật changelog VI/EN.

### Kết quả đã xác nhận trên máy thật (`1.2.1-dev.14`)
- Cơ chế kéo cửa sổ xuyên màn hình DeX với Edge Trigger Delay cố định `1000 ms`, ngưỡng mép `2 dp`, reset chuột ảo Display 0 và tối đa 1 lần reset mỗi lượt kéo hoạt động ổn định.
- Rời vùng mép hoặc kết thúc kéo trước `1000 ms` hủy bộ đếm chính xác, không kích hoạt reset ngoài ý muốn.
- Cơ chế loại trừ lẫn nhau giữa di chuyển con trỏ sang màn hình chính (Phone Pointer) và kéo cửa sổ giữa các màn hình hoạt động đúng; khi bật Phone Pointer, công tắc kéo cửa sổ tự động tắt và khóa.
- Giao diện Multi Monitor gọn sạch, không còn mục Edge Snap Diagnostic hay nút sao chép chẩn đoán DEV9.

## Changelog

### Tiếng Việt
- Ổn định kéo thả cửa sổ tự nhiên giữa các màn hình DeX bằng cơ chế reset tại mép Display 0 với độ trễ cố định 1000 ms trong vùng mép chung 2 dp và giới hạn tối đa một lần reset mỗi lượt kéo.
- Loại trừ lẫn nhau giữa di chuyển con trỏ sang màn hình chính và kéo cửa sổ giữa các màn hình: khi bật di chuyển con trỏ sang màn hình chính, hỗ trợ kéo cửa sổ tự động tắt và khóa kèm hướng dẫn trực tiếp.
- Khắc phục tình trạng rung giật con trỏ và hủy kéo cửa sổ sớm khi kéo chậm qua mép màn hình trong trạng thái tắt di chuyển con trỏ sang màn hình chính.
- Tự hủy bộ đếm kích hoạt ngay khi con trỏ rời vùng mép hoặc kết thúc thao tác kéo trước 1000 ms, tránh reset ngoài ý muốn.
- Gọn sạch giao diện Multi Monitor cho bản Stable bằng cách gỡ các tùy chọn thử nghiệm và khung xem trước chẩn đoán, đồng thời giữ nguyên chẩn đoán nội bộ và cơ chế phục hồi lỗi.

### English
- Stabilizes native cross-display window dragging on DeX using Display 0 edge-triggered reset with a fixed 1000 ms dwell delay inside the 2 dp shared-edge zone and a strict one-reset-per-gesture limit.
- Enforces mutual exclusion between moving the pointer to the main screen and cross-display window dragging: enabling main-screen pointer flow automatically disables and locks window drag assistance with an inline notice.
- Eliminates cursor jitter and premature window drag cancellation during slow boundary crossings when moving the pointer to the main screen is turned off.
- Cancels the edge-trigger timer immediately if the pointer leaves the shared edge or the drag ends before 1000 ms, preventing unintended resets.
- Streamlines the Multi Monitor interface for Stable by removing experimental controls and diagnostic preview panels while retaining internal diagnostics and error recovery.

## Cấu hình giữ nguyên từ DEV14

- **Edge Trigger:** cố định ngưỡng `2 dp`, độ trễ giữ tại mép cố định `1000 ms`, tối đa `1` lần reset mỗi lượt kéo; rời mép hoặc kết thúc kéo trước `1000 ms` tự hủy bộ đếm.
- **Reset Target:** cố định `Display 0` (chỉ hoạt động khi Phone Pointer TẮT và Display 0 được xác minh nằm ngoài pointer topology; không dùng DEV2/external fallback, không tạo Virtual Display).
- **Loại trừ lẫn nhau:** bật di chuyển con trỏ sang màn hình chính tự động tắt, khóa và chặn runtime đối với Hỗ trợ kéo cửa sổ; tắt lại chỉ mở khóa công tắc để người dùng tự bật.
- **Chẩn đoán & tương thích OTA:** giữ nguyên chẩn đoán nội bộ (`EdgeSnapDiagnostics`, `DiagnosticLog`, recovery) và bảo toàn toàn bộ resource ID đã phát hành cho Module-only OTA.

## Tham chiếu Base đích & Rollback

- **Target Base Build ID:** `26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2` (`0.4.36`, `versionCode: 120`, Core `1.4.1` / API `2`).
- **Signing SHA-256:** `a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461` (`persistent`).
- **Stable cũ để rollback (`1.2.0`):** `ota-catalog/module-updates/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/171e80d5087031d3aa3a2db86c8ff8b1336e61e2217c9fa4ec4452365130d07d/DexAdvanced-multimonitor.apk` (`491,814` bytes, SHA-256 `171e80d5087031d3aa3a2db86c8ff8b1336e61e2217c9fa4ec4452365130d07d`).
- **DEV nghiệm thu trước phát hành (`1.2.1-dev.14`):** `ota-catalog/module-updates/26281c392bdf4c5135ce19ee2b8543e69b1c433e-51626198799-2/c3c82afb9da79eb3d5a3b5c2388e2f32d02183517cee367522a4c6897551a69a/DexAdvanced-multimonitor.apk` (`696,614` bytes, commit `634ff22fe254afa988391cc95acc730c725a36b3`, Run `51944029748`).
