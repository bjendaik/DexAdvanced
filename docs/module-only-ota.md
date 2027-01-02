# Independent Module OTA

## Quy trình DEV và nghiệm thu hiện hành

Tuân thủ mục **Quy định bắt buộc: phát hành DEV và nghiệm thu trên máy thật** trong [AGENTS.md](../AGENTS.md). Chủ dự án thử trực tiếp trên Galaxy S24 Ultra SM-S928B (Android 17 / One UI platform 180000) bằng bản DEV được phát hành từ GitHub Actions; không dùng emulator, không yêu cầu USB/ADB từ máy tính. Unit test, Robolectric, lint và kiểm tra artifact/OTA trên CI vẫn được phép nhưng không thay nghiệm thu. Chỉ công bố Stable khi chủ dự án xác nhận trên máy thật và đồng ý phát hành.

Bất kỳ yêu cầu tạo/build Module DEV (DEV1, DEV2, ...) mặc định bao gồm phát hành OTA vào kênh DEV (`dev-index.json`) trên Base tương thích, chỉ hiện với Developer Mode; không thay Base/Core nếu không cần và phải báo chủ dự án trước mọi thay đổi Base/Core vượt phạm vi. Không cần chủ dự án nhắc hoặc xác nhận lại để chạy catalog DEV. Sau khi xác minh Base đích và kênh thử nghiệm không ghi đè Stable, chọn `publishModule=true` cho lần phát hành chính thức đầu tiên. Artifact review (`publishModule=false`) chưa phải OTA: chỉ dùng nếu được yêu cầu rõ hoặc cần kiểm tra trước có lý do; nếu chỉ là bước kiểm tra, tự tiếp tục phát hành với `publishModule=true` khi đạt điều kiện. Không build lặp không cần thiết. Theo dõi job catalog/index và xác minh `dev-index.json` của đúng Base Build ID chứa đúng module, phiên bản DEV, kênh, URL APK truy cập được và SHA-256 khớp, đồng thời `index.json` Stable và `latest.json` không bị ảnh hưởng. Chỉ báo Module DEV sẵn sàng cài khi các điều kiện phát hành này đạt; vẫn cần chủ dự án nghiệm thu trên điện thoại thật.

Với Base DEV, dùng Acceptance/DEV (`channel=acceptance`) và đường cài/cập nhật Base chính thức riêng trên điện thoại. Không thay luồng cài Base bằng Module-only OTA. Nếu chưa có đích thử nghiệm an toàn hoặc kiểm tra tương thích thất bại, báo blocker cụ thể và cách xử lý; không ghi đè Stable, không bỏ qua kiểm tra tương thích, không dùng ADB/USB hoặc thay `latest.json` Stable để phát hành DEV.

## Kiến trúc OTA hai kênh độc lập (Base 0.4.37 / versionCode 121+)

- **Hai kênh, một bản cài đặt:** Mỗi Base Build ID duy trì hai index OTA độc lập trên nhánh `ota-catalog`:
  - `module-updates/<BASE_BUILD_ID>/index.json`: kênh **Stable** (tương thích ngược hoàn toàn với Base cũ).
  - `module-updates/<BASE_BUILD_ID>/dev-index.json`: kênh **DEV** và các bản thử nghiệm đã phê duyệt (`dev`, `alpha`, `beta`, `rc` với `distributionApproved=true`).
- **Kho APK dùng chung theo SHA-256:** `module-updates/<BASE_BUILD_ID>/<SHA256>/DexAdvanced-<MODULE_ID>.apk`. Không xóa APK cũ đang dùng; phát hành kênh này không ghi đè kênh kia và không ảnh hưởng các module khác.
- **Một phiên bản duy nhất trên thiết bị:** Stable và DEV của cùng một module dùng chung `moduleId`, package, split ID và vùng dữ liệu. Cài bản DEV sẽ thay thế trực tiếp bản Stable bằng `MODE_INHERIT_EXISTING`, giữ nguyên cài đặt, thứ tự ghim, quyền và nhật ký phục hồi.
- **Tự động chọn kênh theo `releaseState`:** `scripts/lab-catalog.py publish-module` tự định tuyến `stable` → `index.json`, các bản thử nghiệm được phê duyệt → `dev-index.json`, đồng thời xác minh chữ ký, SHA-256, `versionCode`, Core API, SDK tối thiểu, capability, tài nguyên, phụ thuộc và đồng nhất metadata bên trong APK.
- **Cấp phát & chống trùng Android resource package ID (`resource-package-ids.json`):** Mọi module thêm độc lập qua OTA (`mode=add-module`) trên một Base Build ID đều được cấp phát một Android resource package ID duy nhất, xác định (`0x80`–`0xfe`) và lưu bền vững tại `module-updates/<BASE_BUILD_ID>/resource-package-ids.json` (không sửa catalog Base bất biến). Trước khi build, `scripts/build-lab.sh` tải `catalog.json`, `index.json`, `dev-index.json`, `resource-package-ids.json` và các APK liên quan, gọi `lab-catalog.py resolve-package-id` để chọn ID chưa dùng và truyền `-PlabAddModulePackageId` vào AGP `FeatureSetMetadata`. Cả `generate-module` lẫn `publish-module` (dưới khóa `ota-catalog-write`, bắt buộc kiểm tra `aapt2 dump resources`) đều đối chiếu đồng thời Base, toàn bộ split đi kèm Base, kênh Stable, kênh DEV và bảng ID đã giữ chỗ/retired; từ chối xuất bản nếu phát hiện trùng ID, đổi ID ngoài ý muốn ở bản cập nhật thường hoặc bảng tài nguyên không xác minh được. Không được bỏ qua Base APK hoặc bất kỳ split nào trong catalog hay APK được tham chiếu bởi Stable/DEV: phải kiểm tra filename, kích thước, SHA-256 và bảng tài nguyên thực tế; thiếu, hỏng hoặc không đọc được thì dừng cấp phát, build acceptance và publication, kể cả khi đã có ID giữ chỗ. Job phát hành module dùng publisher đã review trên nhánh mặc định hiện tại. Đồng bộ công cụ và kiểm thử bảo vệ ID trên các nhánh DEV đang hoạt động. Bản Stable và DEV của cùng một `moduleId` dùng chung ID đã cấp phát. Trên Base `0.4.37 (122)` (`1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`), Workspace Manager giữ nguyên `0x89`; Game Mapper được sửa một lần duy nhất ở `0.1.0-dev.3` từ `0x89` sang `0x8a`.
- **Chính sách giao diện Module Center:** Mỗi module luôn hiển thị đúng **một thẻ duy nhất**.
  - Khi **Developer Mode tắt**: chỉ hiện và thông báo bản Stable; module chưa có Stable bị ẩn; nếu đang cài sẵn DEV rồi tắt Developer Mode, app giữ nguyên bản DEV đang chạy, không gỡ và không tự hạ cấp, nhưng vẫn cho cập nhật khi có bản Stable mới hơn.
  - Khi **Developer Mode bật** (7 lần nhấn phiên bản hiện tại, dùng cho mọi người muốn thử nghiệm): hiển thị rõ bản đang cài, bản Stable hiện hành (nếu có), bản DEV hiện hành (nếu có), changelog riêng từng kênh và nút cài/cập nhật tương thích do người dùng tự chọn (không tự động cài DEV).
  - Lỗi hoặc thiếu `dev-index.json` không bao giờ làm gián đoạn kênh Stable.
- **Hỗ trợ tự động mọi module tương lai & Báo cáo lỗi GitHub:** Module mới chỉ cần một `moduleId` duy nhất sẽ tự động hỗ trợ cả hai kênh OTA (phát hành DEV đầu tiên vào `dev-index.json` mà không cần tạo Stable giả) và tự động xuất hiện trong hệ thống xuất báo cáo lỗi TXT + mở trang tạo GitHub Issue (`https://github.com/bjendaik/DexAdvanced/issues/new`), bao gồm cả module lỗi khởi tạo hoặc lỗi OTA.
- **Base Acceptance:** Từ Base `0.4.37 (121+)`, bật Developer Mode cũng kiểm tra `acceptance.json` để cập nhật các ứng viên Base Acceptance tiếp theo trực tiếp trên điện thoại mà không đụng `latest.json` Stable.
- **Kết quả nghiệm thu Base `0.4.37 (122)`:** Chủ dự án (Hữu Biên / `bjendaik`) đã nghiệm thu thực tế bản Acceptance `1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1` (Core `1.4.1 / API 2`) trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) và xác nhận phát hành chính thức Stable `0.4.37` qua `publish-apk.yml` (`prerelease=false`), giữ nguyên `dexwallpaper 0.2.3` Stable cùng `0.2.4-dev.1` trong kênh DEV riêng (`dev-index.json`).
- **Kết quả nghiệm thu S Pen Air Mouse `1.0.1` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã nghiệm thu thực tế bản `1.0.1-dev.2` trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) — xác nhận giao diện 3 khung thẻ đồng bộ Display Control, công tắc đồng bộ đúng trạng thái phiên, độ nhạy bước `×0.1` (`×1.0`–`×4.0`), tùy chỉnh nút bấm 1/2/3 lần & nhấn giữ ổn định không crash và bảo toàn kéo thả/cuộn trang — và xác nhận phát hành chính thức **S Pen Air Mouse `1.0.1` Stable** qua `modular-build.yml` (`mode=module-only`, `moduleId=spen`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core. Chỉ báo pin S Pen giữ ở dạng tùy chọn (ẩn khi thiết bị/firmware không cung cấp nguồn đọc an toàn).
- **Phát hành S Pen Air Mouse `1.0.2` Stable (ngoại lệ do chủ dự án phê duyệt):** Cho thay đổi nhỏ thuần bố cục responsive 2 cột trên Samsung DeX / cửa sổ rộng (tham khảo `DisplayColumns`, không đổi thuật toán, kết nối, nút bấm hay pin), chủ dự án (Hữu Biên / `bjendaik`) đã phê duyệt phát hành trực tiếp **`1.0.2` Stable** vào `index.json` của Base `0.4.37 (122)` không qua DEV trung gian. **Lưu ý:** bố cục hai cột mới của `1.0.2` chưa được nghiệm thu trực tiếp trên thiết bị thật tại thời điểm phát hành.
- **Kết quả nghiệm thu DeX Web `1.0.4` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã nghiệm thu thực tế bản `1.0.4-dev.1` trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) — xác nhận khoảng cách ngang hai cột `24 dp` trên màn hình rộng Samsung DeX không còn sát viền, giữ nguyên khoảng cách dọc `14 dp` và bố cục một cột trên điện thoại, tên chế độ hiển thị rút gọn thành `Màn hình ảo` / `Virtual display` (giữ nguyên giới hạn 30 FPS và thông số FPS phiên) — và xác nhận phát hành chính thức **DeX Web `1.0.4` Stable** qua `modular-build.yml` (`mode=module-only`, `moduleId=dexweb`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core.
- **Kết quả nghiệm thu S Pen Air Mouse `1.0.3` Stable (trên Base `0.4.37 / 122`):** Sau khi sửa lỗi đường phân cách bị kéo giãn thành khối màu lớn trên Samsung DeX (`dividerParams` + `DividerView` cố định `1dp`) và đồng bộ tỷ lệ hai cột `1:1.2` tự co theo nội dung trong `1.0.3-dev.1`, chủ dự án (Hữu Biên / `bjendaik`) đã kiểm thử thực tế bản `1.0.3-dev.1` trên Samsung DeX (Samsung Galaxy S24 Ultra `SM-S928B`, Android 17 / One UI platform 180000), xác nhận giao diện hoạt động tốt và phê duyệt phát hành chính thức **S Pen Air Mouse `1.0.3` Stable** qua `modular-build.yml` (`mode=module-only`, `moduleId=spen`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core.
- **Kết quả nghiệm thu Bảo vệ pin (`bypass`) `1.1.0` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã nghiệm thu thực tế bản `1.1.0-dev.1` trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) — xác nhận thẻ Công suất pin mới theo Design System Display Control (viền `1 dp`, bo góc `12 dp`, padding `18 dp`, bố cục responsive `24 dp` hai cột / `14 dp` dọc), ô công suất sạc/xả động `P = U × I`, phần trăm pin với thanh tiến trình Material 3, nhiệt độ, điện áp, chu kỳ pin, SOH thực tế cùng toàn bộ chức năng giới hạn sạc Samsung Maximum Battery Protection và tự động bảo vệ pin theo DeX có dây — và phê duyệt phát hành chính thức **Bảo vệ pin `1.1.0` Stable** qua `modular-build.yml` (`mode=module-only`, `moduleId=bypass`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core.
- **Kết quả nghiệm thu Phản chiếu điện thoại / Phone Mirroring (`phonemirror`) `1.1.0` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã nghiệm thu thực tế bản `1.1.0-dev.3` trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) — xác nhận giao diện chính Material 3 đồng bộ Design System (viền `1 dp`, bo góc `12 dp`, padding `18 dp`, bố cục responsive 2 cột giữ nguyên `Surface`, công tắc Material 3 `Tắt màn hình ĐT`, thanh điều hướng nhỏ gọn song ngữ, cặp nút **Xoay màn hình | Nguồn**, bỏ nút Chụp khung hình thủ công nhưng giữ fallback tự động), sửa lỗi cuộn chuột/touchpad trong khung phản chiếu chính không xung đột cuộn trang DexAdvanced, cửa sổ nổi PiP liền khối tự ẩn sau 2 giây với chỉ hiện khi bấm, Fade In `200 ms` / Fade Out `250 ms` không nhảy khung hình, resize 8 hướng (4 cạnh + 4 góc kèm con trỏ chuột), xoay màn hình Display 0 qua Shizuku có khôi phục tự động xoay, nút `×` dừng hoàn toàn phiên tách biệt nút Mở rộng và chuẩn hóa tên hiển thị song ngữ **Phản chiếu điện thoại** / **Phone Mirroring** — và phê duyệt phát hành chính thức **Phản chiếu điện thoại `1.1.0` Stable** qua `modular-build.yml` (`mode=module-only`, `moduleId=phonemirror`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core.
- **Kết quả xác nhận Trình xem camera / Camera Viewer (`camera`) `0.2.0` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã xác nhận giao diện bản `0.2.0-dev.5` đạt yêu cầu và đồng ý phát hành chính thức **Trình xem camera / Camera Viewer `0.2.0` Stable** (đóng băng nguyên trạng mã nguồn DEV5: thiết kế Material 3 đồng bộ, bố cục responsive điện thoại/DeX, hai nút điều khiển cùng hàng trong layout Camera, tối ưu diện tích khung camera, bỏ dòng trạng thái dư thừa, cửa sổ nổi với thanh công cụ bên trong hình ảnh, hiệu ứng ẩn/hiện, resize, sửa lỗi mở rộng cửa sổ nổi tiếp tục phát camera giữ nguyên cấu hình, nút `×` dừng camera và song ngữ VI/EN) qua `modular-build.yml` (`mode=module-only`, `moduleId=camera`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json` hay Base/Core. (Ghi nhận theo đúng phạm vi chủ dự án đã xác nhận; không tự suy diễn kết quả kiểm thử phần cứng bổ sung.)
- **Kết quả nghiệm thu Không gian làm việc / Workspace Manager (`workspace`) `0.1.0` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã kiểm thử thực tế bản `0.1.0-dev.12` trên Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000), xác nhận hoạt động hoàn hảo và đồng ý phát hành chính thức **Không gian làm việc / Workspace Manager `0.1.0` Stable** (đóng băng nguyên trạng mã nguồn DEV12: quản lý hồ sơ tối đa 5 ứng dụng, sắp xếp ứng dụng và bố cục cửa sổ, lựa chọn màn hình đích, mở không gian hai lượt, tự động mở khi vào Samsung DeX kèm chờ sẵn sàng và delay 3 giây, thu nhỏ cửa sổ xuống thanh tác vụ trước khi mở thủ công và tự động, giao diện responsive Material 3, tooltip và song ngữ VI/EN, xuất báo cáo chẩn đoán TXT) qua `modular-build.yml` (`mode=add-module`, `moduleId=workspace`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json`, Base/Core hay các module khác.
- **Kết quả nghiệm thu Tường lửa ứng dụng / Internet Firewall (`firewall`) `0.1.0` Stable (trên Base `0.4.37 / 122`):** Chủ dự án (Hữu Biên / `bjendaik`) đã kiểm thử thực tế bản ứng viên cuối `0.1.0-rc.1` (commit `c8ad6c2d0eaf779c8074f06fbad24aef990fd17a`, GitHub Actions Run `53298352496`) trên thiết bị thực tế Samsung Galaxy S24 Ultra (`SM-S928B`, Android 17 / One UI platform 180000) và Samsung DeX, chính thức phê duyệt phát hành **Tường lửa ứng dụng / Internet Firewall `0.1.0` Stable** (đóng băng nguyên trạng mã nguồn RC1: chặn Internet từng ứng dụng qua Shizuku `chain3`/`OEM_DENY_3` xác minh BPF, chặn tạm thời, hồ sơ Firewall cập nhật theo khác biệt tối thiểu, cặp shortcut Bật/Tắt Samsung Modes & Routines, DNS riêng tư toàn hệ thống, DNS tự động theo ứng dụng qua Shizuku TaskStack, Recovery Journal v6 và bảo vệ quyền sở hữu trước khi thực thi lệnh cho đa người dùng/Secure Folder, đầy đủ Hover Tooltip VI/EN và Guided Tour v6 gồm 21 bước) qua `modular-build.yml` (`mode=add-module`, `moduleId=firewall`, `targetBaseBuildId=1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1`, `publishModule=true`, resource package ID `0x8b`) vào kênh Stable (`index.json`) mà không ảnh hưởng `dev-index.json`, `latest.json`, Base/Core hay các module khác.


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
