# Independent Module OTA

## Quy trình DEV và nghiệm thu hiện hành

Tuân thủ mục **Quy định bắt buộc: phát hành DEV và nghiệm thu trên máy thật** trong [AGENTS.md](../AGENTS.md). Chủ dự án thử trực tiếp trên Galaxy S24 Ultra SM-S928B (Android 17 / One UI platform 180000) bằng bản DEV được phát hành từ GitHub Actions; không dùng emulator, không yêu cầu USB/ADB từ máy tính. Unit test, Robolectric, lint và kiểm tra artifact/OTA trên CI vẫn được phép nhưng không thay nghiệm thu. Chỉ công bố Stable khi chủ dự án xác nhận trên máy thật và đồng ý phát hành.

Bất kỳ yêu cầu tạo/build Module DEV (DEV1, DEV2, ...) mặc định bao gồm phát hành qua Trung tâm module trên Base tương thích, chỉ hiện với Developer Mode; không thay Base/Core nếu không cần. Không cần chủ dự án nhắc hoặc xác nhận lại để chạy catalog DEV. Sau khi xác minh Base đích và kênh thử nghiệm không ghi đè Stable, chọn `publishModule=true` cho lần build chính thức đầu tiên. Artifact review (`publishModule=false`) chưa phải OTA: chỉ dùng nếu được yêu cầu rõ hoặc cần kiểm tra trước; nếu chỉ là bước kiểm tra, tự tiếp tục phát hành khi đạt điều kiện. Không build lặp không cần thiết. Theo dõi job catalog/index và xác minh index của đúng Base Build ID chứa đúng module, phiên bản DEV, kênh, URL APK truy cập được và SHA-256 khớp. Chỉ báo Module DEV sẵn sàng cài khi các điều kiện phát hành này đạt; vẫn cần chủ dự án nghiệm thu trên điện thoại thật.

Với Base DEV, dùng Acceptance/DEV và đường cài/cập nhật Base chính thức riêng trên điện thoại. Không thay luồng cài Base bằng Module-only OTA. Nếu chưa có đích thử nghiệm an toàn hoặc kiểm tra tương thích thất bại, báo blocker cụ thể và cách xử lý; không ghi đè Stable, không bỏ qua kiểm tra tương thích, không dùng ADB/USB hoặc thay `latest.json` Stable để phát hành DEV.


## Base 0.4.34 (109)

Base 109 includes Camera Viewer `0.1.0-dev.7` (DEV) and keeps Core `1.4.1` / API
`2`. Its Camera split declares the private `:camera_uvc` service in the
immutable manifest. Use the **published Base 109 Build ID** when dispatching
later Camera module-only builds. Keep that split manifest byte-for-byte
compatible, and preserve all published resource IDs. The verifier still
compares the rebuilt Base payload, signer, and existing split contract.
For a module-only build, the Base is rebuilt with the target Base's published
release states so promoting a module from DEV to Stable does not alter the
Base; the split itself carries the new release state from its `module.json`.

Include [release notes](release-notes.md) for new Base and module releases.
For a module-only update, change the notes in that module’s `module.json`;
keep the bundled Base notes as they were for the target Build ID.

Use `modular-build.yml` with `mode=base`, `channel=acceptance` for a signed
candidate. `acceptance.json` identifies the candidate; the production Base
updater reads `latest.json`. Base 0.4.34 (109) was accepted by the project
owner on Samsung hardware and promoted to `latest.json`. Camera Viewer
`0.1.0` is published as a Stable module update for Base 109. The immutable
Base 109 catalog remains available for in-place testing and later module-only
builds.

Base 0.4.32 (107) là bản đầu tiên đọc phiên bản từ APK đã cài và kiểm tra
`module-updates/<targetBaseBuildId>/index.json`. Core vẫn là 1.4.1 / API 2.

## Kết quả nghiệm thu 0.4.32 (107)

Chủ dự án xác nhận các kết quả sau trên Samsung Galaxy S24 Ultra (`SM-S928B`) với Build ID `a0c7fe997d39faf8bb25c1de70dab7ea98ffbb13-49777465652-1`:

| Hạng mục | Kết quả đã xác nhận |
|---|---|
| Camera Viewer | `0.1.0-dev.2` → `0.1.0-dev.3` qua OTA độc lập; vẫn ở DEV |
| Display Control | `1.0.0` → `1.0.1` qua OTA độc lập sau khi kết nối lại màn hình gốc để khôi phục Scale |
| Base và Core | Giữ nguyên khi cập nhật module |
| Dữ liệu, cấu hình và thứ tự ghim | Giữ nguyên khi cập nhật module |
| Android khởi động lại tiến trình | Phiên bản module chính xác; không báo cập nhật lại sau khi hoàn thành |
| Khởi động offline | Thành công |
| Gỡ rồi cài lại Camera | Nhận đúng `0.1.0-dev.3` từ Module Center |

Chưa có xác nhận thực tế cho nâng lên một Base mới hơn 107 có split cũ hơn bản đã cài, cập nhật trong phiên DeX đang hoạt động hoặc trên mẫu Samsung khác. USB Webcam không thuộc phạm vi bản này. Xác minh chữ ký và SHA-256 của bộ phát hành là bước kiểm tra artifact riêng, không thay cho nghiệm thu thiết bị.

Bộ Base đã nghiệm thu nằm trong [catalog bất biến](https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/catalog/a0c7fe997d39faf8bb25c1de70dab7ea98ffbb13-49777465652-1/catalog.json). Bộ đó giữ Camera DEV.2 và Display Control 1.0.0. [Index module OTA](https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/module-updates/a0c7fe997d39faf8bb25c1de70dab7ea98ffbb13-49777465652-1/index.json) cung cấp Camera DEV.3 và Display Control 1.0.1. Năm module Stable còn lại giữ nguyên: Battery Protection 1.0.0, PhoneMirror 1.0.0, Multi Monitor 1.0.0, DeX Web 1.0.2 và S Pen Air Mouse 1.0.0.

## Chọn phạm vi thay đổi

- Base sở hữu app chính, điều hướng, đăng ký module và OTA. Core cung cấp API và capability dùng chung. Module tự quản lý phiên bản logic, dữ liệu, vòng đời và phục hồi tài nguyên. Module dùng Core cho hợp đồng dùng chung; không thêm phụ thuộc trực tiếp giữa các module. `:checkFeatureIsolation` kiểm tra ranh giới này.
- Chỉnh nội bộ module tương thích: tăng `version` trong `module.json`, giữ Base/Core và phát hành riêng split. `versionCode` Android của split vẫn phải bằng Base đích. Module OTA dùng `MODE_INHERIT_EXISTING` để thay split đã cài; không gỡ trước và không tải Base hoặc split khác.
- Thay đổi Base, manifest split hoặc ánh xạ tài nguyên mà workflow không xác nhận tương thích: đánh giá Base mới, thử luồng OTA ghép Base + các split đã cài và chặn hạ cấp module. Nếu mở rộng hoặc thay đổi API/capability dùng chung, kiểm tra các module hiện có trên hợp đồng mới và đánh giá mức nâng Core trước khi phát hành Base.
- Giữ chính sách DEV, Beta và Stable. Bật/tắt chế độ thử nghiệm bằng bảy lần nhấn **Phiên bản hiện tại** trong **Cài đặt → Cập nhật phần mềm**. Camera DEV là cài đặt tùy chọn.

## Chuẩn bị trên Galaxy S24 Ultra (quy trình nghiệm thu Base 107 lịch sử)

Các phiên bản dưới đây ghi lại quy trình lịch sử, không dùng để chọn Base đích cho bản DEV mới. Áp dụng quy trình hiện hành ở trên cho mọi lần nghiệm thu sau này.

1. Chạy **Modular Build and Catalog** với `mode=base`, `channel=catalog-only`. Tải bộ APK có chữ ký persistent từ artifact, lưu `Build ID` trong `BUILD-INFO.txt` và cài cùng lúc Base, sáu split Stable và Camera Viewer `0.1.0-dev.2`. Nếu nâng từ 106, dùng bộ 107 cùng chữ ký để giữ dữ liệu.
2. Bật Experimental Mode bằng bảy lần nhấn theo luồng hiện có. Đổi một tùy chọn Camera, ghim Camera và Display Control ở vị trí dễ nhận biết, sau đó ghi lại trạng thái.
3. Chạy module-only cho `camera` phiên bản `0.1.0-dev.3` với `targetBaseBuildId` ở bước 1, `publishModule=true`. Kiểm tra artifact chỉ có APK Camera, `index.json`, `SHA256SUMS.txt` và `BUILD-INFO.txt`.

## Kiểm tra trên máy thật

- Mở Trung tâm module, xác nhận chấm và nút **Cập nhật** cho Camera, không có đề nghị nâng Base. Có thể giữ phiên DeX đang hoạt động. Mở Camera hoặc cửa sổ nổi rồi nhấn cập nhật. Cho phép Android xác nhận nếu được hỏi và mở lại app nếu Android dừng tiến trình.
- Tham khảo kỹ thuật lịch sử (không bắt chủ dự án chạy ADB): đối chiếu đường dẫn APK bằng `adb shell pm path com.dexadvanced.app`. Chạy `adb shell sha256sum <đường-dẫn-apk>` cho từng file trước và sau. Base (chứa Core) và sáu split Stable phải có cùng SHA-256; Camera phải khớp SHA-256 trong index. App xác minh phiên bản và SHA-256 của split đã cài trước khi báo thành công.
- Bật chế độ máy bay, dừng rồi mở lại app. Camera vẫn hiện `0.1.0-dev.3`, nút cập nhật biến mất, tùy chọn Camera và thứ tự ghim giữ nguyên. Bật mạng, gỡ riêng Camera rồi cài lại từ Trung tâm module: kết quả phải là DEV.3.
- Khi có một Base mới hơn dùng để thử nghiệm, kiểm tra Base OTA từ chối bộ APK chứa Camera cũ hơn DEV.3. Kiểm tra lại với bộ APK có phiên bản Camera bằng hoặc mới hơn.
- Lặp lại cập nhật riêng với Display Control `1.0.0 → 1.0.1` trên đúng Base 107. Tắt Experimental Mode để xác nhận cập nhật Stable không phụ thuộc chế độ này. Nếu Display Control còn Scale chờ khôi phục, kết nối Shizuku và màn hình gốc trước khi thử lại. Khi thành công, chỉ SHA-256 của Display Control được thay đổi.

## Phát hành riêng Display Control

Tăng `version` trong `displaycontrol/module.json` cùng thay đổi của module.
Dùng Build ID của bộ Base đã phát hành hoặc bộ Base thử nghiệm cần nhận cập
nhật. Giữ `hostVersionCode` và Core như bộ đích.

```sh
gh workflow run modular-build.yml --ref main \
  -f mode=module-only -f moduleId=displaycontrol \
  -f targetBaseBuildId="$BASE_BUILD_ID" -f publishModule=true
```

Ví dụ trên dùng `main`; khi phát hành từ nhánh khác, chọn đúng ref chứa thay đổi DEV cần thử. Xác minh đích thử nghiệm an toàn trước khi chạy. Với Module DEV, dùng `publishModule=true` ngay khi build chính thức; không dừng ở `publishModule=false` rồi chờ yêu cầu phát hành lần nữa. Kiểm tra job catalog/index thành công, đọc lại index đúng Base Build ID và xác minh phiên bản, kênh, URL APK, SHA-256 trước khi báo chủ dự án cập nhật trực tiếp trong Trung tâm module. Nếu chỉ có một entry cho module và việc phát hành sẽ ghi đè bản Stable, dùng Base thử nghiệm `catalog-only` có đường cài tương thích trực tiếp trên điện thoại hoặc báo blocker. Chỉ phát hành Stable sau khi chủ dự án nghiệm thu máy thật và đồng ý. Không thay `latest.json` cho module-only. Workflow kiểm tra chữ ký, nội dung Base được dựng lại, manifest
của split và các ID tài nguyên Android hiện có. Nếu thay đổi cần Base mới
hoặc đổi hợp đồng module, dùng luồng build Base. Kiểm tra package, split ID,
`versionCode`, chữ ký, SHA-256, SDK tối thiểu, Core API, capability và ID tài
nguyên. Dừng phát hành nếu kiểm tra thất bại.

Khi phát hành Base, chạy `publish-apk.yml` trên `main` với `build_id` đã nghiệm
thu. Workflow xác minh và phát hành lại đúng các byte đã ký trong catalog; Base
Stable được trỏ qua `latest.json`. Không sửa catalog bất biến hoặc index riêng
của Build ID chỉ để đồng bộ số phiên bản.
