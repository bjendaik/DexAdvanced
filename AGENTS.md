Từ nay hãy tối ưu mức sử dụng hạn mức Codex cho dự án này:

- Chỉ đọc những file liên quan đến yêu cầu.
- Không phân tích lại toàn bộ dự án nếu không cần thiết.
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

## SDK S Pen

- Mã tích hợp S Pen nằm trong `feature-spen/src/main/java/vn/spenairmouse/dex/`. Bắt đầu với `SpenSource.kt` để đọc kết nối Samsung SDK và `MouseSessionService.kt` để đọc luồng xử lý sự kiện.
- Hai JAR Samsung trong `feature-spen/libs/` là thư viện bên ngoài. Có thể đọc và chỉnh mã Kotlin từ một checkout công khai khi chưa có hai JAR. Build có S Pen cần hai JAR thật.
- GitHub Actions nạp SDK từ secret `SPEN_SDK_BASE64`. Khi làm việc với checkout có ZIP SDK được cấp sẵn, làm theo mục **Chuẩn bị SDK S Pen** trong README để đặt đúng hai JAR vào thư mục Gradle dùng.
