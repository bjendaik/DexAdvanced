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

## Quy định bắt buộc: phát hành DEV và nghiệm thu trên máy thật

- Thiết bị nghiệm thu hiện tại: Samsung Galaxy S24 Ultra SM-S928B, Android 17, One UI platform 180000. Chủ dự án Hữu Biên (bjendaik) trực tiếp tải, cài và thử nghiệm trên điện thoại thật.
- Không sử dụng Android Emulator/AVD để kiểm thử chức năng hoặc nghiệm thu; không yêu cầu chủ dự án cắm USB vào máy tính, kết nối ADB từ máy tính hay cho AI điều khiển điện thoại. Shizuku chạy bằng Wireless debugging trên chính điện thoại vẫn được phép; cáp/màn hình/USB UVC dùng để thử chức năng phần cứng vẫn bình thường.
- Unit test, Robolectric, mock, lint, static analysis, kiểm tra build, chữ ký và hợp đồng OTA bằng GitHub Actions vẫn được phép. Các kiểm tra này không phải bằng chứng nghiệm thu thiết bị thật. Chỉ chạy kiểm tra cần thiết, không tự tạo AVD hay build APK cục bộ khi không cần.
- Khi chủ dự án yêu cầu tạo/build bản DEV để thử (DEV1, DEV2, ...), mặc định yêu cầu đó bao gồm cả phát hành đến kênh thử nghiệm phù hợp, không cần hỏi lại có phát hành hay không. Hoàn thành cả quy trình: sửa mã → tăng phiên bản DEV phù hợp → cập nhật changelog VI/EN → commit/push GitHub → chạy GitHub Actions → xác minh artifact → phát hành → kiểm tra đường tải/cài/cập nhật trực tiếp trên điện thoại. Không dừng ở mã nguồn hoặc build artifact.
- **Module DEV:** với thay đổi tương thích, giữ Base/Core, chọn đúng `targetBaseBuildId` và xác minh kênh DEV không ghi đè Stable. Sau khi kiểm tra điều kiện này, mặc định chạy `.github/workflows/modular-build.yml` với `mode=module-only`, đúng `moduleId`, `targetBaseBuildId` và `publishModule=true` ngay từ lần build chính thức đầu tiên; workflow vẫn phải vượt qua toàn bộ kiểm tra tương thích. `publishModule=false` chỉ được dùng khi chủ dự án yêu cầu rõ chỉ tạo artifact hoặc khi thực sự cần build kiểm tra trước. Nếu dùng false để kiểm tra, tự tiếp tục phát hành với true khi đạt điều kiện, không chờ chủ dự án nhắc chạy catalog và không build lặp thừa.
- **Điều kiện hoàn thành Module DEV:** theo dõi GitHub Actions đến khi job phát hành catalog/index thành công, đọc lại index OTA của đúng Base Build ID, xác nhận đúng module, phiên bản DEV, kênh phát hành, URL APK truy cập được và SHA-256 khớp artifact. Bản DEV phải có đường cài/cập nhật qua Trung tâm module (Module Center) với Developer Mode; artifact tải từ Actions không thay thế Module Center. Không yêu cầu cài APK module thủ công, ADB/USB hay cài lại Base chỉ để thử module tương thích. Không đưa DEV vào kênh Stable, không đổi `latest.json` chỉ vì phát hành module.
- Nếu kiến trúc/catalog hiện tại chưa phân tách an toàn bản DEV và Stable của cùng một module, không ghi đè bản Stable để có bản thử; dùng đích thử nghiệm riêng tương thích hoặc báo rõ blocker và đề xuất cách mở kênh thử nghiệm an toàn. Không tuyên bố có OTA nếu index chưa được phát hành.
- **Base DEV:** khi bắt buộc nâng Base, dùng GitHub Actions tạo ứng viên Acceptance/DEV có chữ ký chính thức; tiếp tục dùng luồng cài/cập nhật Base riêng hiện có, không áp dụng quy trình Module-only OTA cho Base. Cung cấp đường tải/cập nhật chính thức ngay trên điện thoại, bảo toàn dữ liệu và split đang cài. Không yêu cầu ADB/USB để cài; nếu Base hiện tại chưa hỗ trợ luồng cập nhật thử nghiệm trực tiếp, báo rõ giới hạn và đề xuất sửa luồng đó. Không đổi `latest.json` Stable trước nghiệm thu.
- Sau mỗi bản thử nghiệm, báo phiên bản Base/Core/module, nhánh, commit SHA, GitHub Actions Run ID và link, trạng thái build/artifact/catalog, Build ID đích nếu có, changelog, đường tải/cách cập nhật và checklist ngắn. Phân biệt rõ “build thành công”, “artifact đã tạo”, “catalog đã phát hành”, “chủ dự án có thể cài” và “đã nghiệm thu trên máy thật”.
- Chủ dự án gửi kết quả bằng văn bản, ảnh, video, thông báo lỗi hoặc file chẩn đoán xuất ngay trong DexAdvanced. Ưu tiên báo cáo lỗi trong app; không bắt chủ dự án chạy ADB/logcat trên máy tính. Nếu thiếu bằng chứng, ghi rõ chưa nghiệm thu, không suy đoán kết quả.
- Chỉ chuyển DEV/Beta sang Stable hoặc phát hành Base Stable khi chủ dự án xác nhận đã kiểm tra thành công trên máy thật **và** đồng ý phát hành Stable. CI xanh, mock và nhận định của AI không thay thế xác nhận này. Lưu kết quả nghiệm thu thực tế vào tài liệu dự án.
- Các hướng dẫn ADB/emulator trong tài liệu cũ là tham khảo lịch sử hoặc kỹ thuật của nhà phát triển, không phải yêu cầu đối với chủ dự án. Quy trình này áp dụng cho tất cả Base, Core, module hiện tại và module tương lai.

## SDK S Pen

- Mã tích hợp S Pen nằm trong `spen/src/main/java/vn/spenairmouse/dex/`. Bắt đầu với `SpenSource.kt` để đọc kết nối Samsung SDK và `MouseSessionService.kt` để đọc luồng xử lý sự kiện.
- Hai JAR Samsung là thư viện bên ngoài. Có thể đọc và chỉnh mã Kotlin từ một checkout công khai khi chưa có hai JAR. Build có S Pen cần trỏ `LAB_SPEN_SDK_DIR` hoặc `-PlabSpenSdkDir` tới thư mục chứa hai JAR thật.
- GitHub Actions nạp SDK từ secret `SPEN_SDK_BASE64`. Khi làm việc với checkout có ZIP SDK được cấp sẵn, làm theo mục **Chuẩn bị SDK S Pen** trong README để đặt đúng hai JAR vào thư mục Gradle dùng.
