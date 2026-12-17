Từ nay hãy tối ưu mức sử dụng hạn mức Codex cho dự án này:

- Chỉ đọc những file liên quan đến yêu cầu.
- Không phân tích lại toàn bộ dự án nếu không cần thiết.
- Không refactor ngoài phạm vi yêu cầu.
- Không tự build APK sau mỗi lần chỉnh sửa.
- Chỉ chạy các kiểm tra cục bộ cần thiết.
- Sau khi hoàn thành, commit và push code lên GitHub.
- Sử dụng GitHub Actions để tự động build APK.
- Bật Gradle Cache để tăng tốc build.
- Tự động lưu APK sau khi build thành công.
- Nếu build lỗi, chỉ phân tích những đoạn log liên quan đến lỗi.
- Không tự build lại nhiều lần khi chưa xác định được nguyên nhân.
- Trả lời ngắn gọn, tập trung vào những thay đổi đã thực hiện.
- Giữ nguyên toàn bộ chức năng không liên quan đến yêu cầu.

## Kiến trúc module và OTA

- Đọc [docs/module-only-ota.md](docs/module-only-ota.md) trước khi làm việc với module hoặc OTA. Base quản lý ứng dụng chính, điều hướng, module và OTA. Core cung cấp API và capability dùng chung. Mỗi module có phiên bản, dữ liệu, vòng đời và cơ chế cập nhật độc lập; không phụ thuộc trực tiếp vào module khác.
- Khi chỉ sửa nội bộ một module còn tương thích, tăng phiên bản logic trong `module.json` và chỉ phát hành Split APK của module đó. Phiên bản logic độc lập với Android `versionCode`. Không tăng phiên bản Base nếu Base đích vẫn tương thích; không nâng Core nếu không đổi API hoặc capability. Đánh giá tương thích trước khi thay đổi hợp đồng dùng chung hoặc nâng Base/Core.
- Split APK phải khớp Base đích về package, split ID, Android `versionCode`, chữ ký và tài nguyên; kiểm tra thêm SHA-256, SDK, Core API và capability. Dùng `.github/workflows/modular-build.yml` với `mode=module-only`, `moduleId` và `targetBaseBuildId`. Không phát hành nếu kiểm tra tương thích thất bại. Giữ catalog Base bất biến và không cập nhật `latest.json` khi chỉ phát hành module.
- Cập nhật riêng module bằng `MODE_INHERIT_EXISTING`, chỉ ghi APK đích và không gỡ split trước. Giải phóng tài nguyên an toàn trước khi thay thế hoặc gỡ. Bảo toàn dữ liệu, cấu hình và thứ tự ghim; không hạ cấp module khi nâng Base. Không yêu cầu kết thúc phiên Samsung DeX nếu không thực sự cần thiết.
- Giữ nguyên chính sách DEV, Beta và Stable. Chế độ nhà phát triển được bật/tắt bằng bảy lần nhấn phiên bản hiện tại. Không tự cài module DEV cho người dùng phổ thông. Chỉ nghiệm thu chức năng thực tế trên thiết bị Samsung thật.
- Mỗi bản phát hành Base và module mới cần ghi chú VI/EN theo [schema release notes](docs/release-notes.md). Thêm nội dung vào metadata phát hành, không hardcode trong UI hoặc tự suy đoán ghi chú của bản cũ.

## SDK S Pen

- Mã tích hợp S Pen nằm trong `spen/src/main/java/vn/spenairmouse/dex/`. Bắt đầu với `SpenSource.kt` để đọc kết nối Samsung SDK và `MouseSessionService.kt` để đọc luồng xử lý sự kiện.
- Hai JAR Samsung là thư viện bên ngoài. Có thể đọc và chỉnh mã Kotlin từ một checkout công khai khi chưa có hai JAR. Build có S Pen cần trỏ `LAB_SPEN_SDK_DIR` hoặc `-PlabSpenSdkDir` tới thư mục chứa hai JAR thật.
- GitHub Actions nạp SDK từ secret `SPEN_SDK_BASE64`. Khi làm việc với checkout có ZIP SDK được cấp sẵn, làm theo mục **Chuẩn bị SDK S Pen** trong README để đặt đúng hai JAR vào thư mục Gradle dùng.
