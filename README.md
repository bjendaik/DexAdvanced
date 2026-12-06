# DeX Advanced

Dự án Android dùng package `com.dexadvanced.app`, hỗ trợ **Android 12 (API 31) trở lên** trên kiến trúc `arm64-v8a` và `x86_64`, thiết kế cho **máy không root**. Ứng dụng tích hợp **DeX Auto Hz**, **PhoneMirror**, **S Pen Air Mouse**, **Bảo vệ pin** và **DeX Web** vào một APK.

## Hỗ trợ thiết bị

### Yêu cầu chung
- **Hệ điều hành:** Android 12 (API 31) trở lên (`targetSdk = 35`, `compileSdk = 36`).
- **Kiến trúc CPU:** `arm64-v8a`, `x86_64`.
- **Thiết bị mục tiêu:** Điện thoại và máy tính bảng **Samsung Galaxy chạy One UI** (hỗ trợ Samsung DeX). Một số tính năng phụ thuộc phần cứng và firmware cụ thể:

| Tính năng / Module | Điều kiện thiết bị & phiên bản Android | Ghi chú tương thích |
|---|---|---|
| **DeX Auto Hz** (`:feature-display`) | Android 12+, thiết bị Samsung có **Samsung DeX có dây** | Dùng `SamsungHighRefresh` (`IMultiTaskingBinder`), `SurfaceFlinger` và `IDisplayManager`. Phần đọc/chỉnh timing **Qualcomm** yêu cầu máy dùng chip Qualcomm có dịch vụ `vendor.qti.hardware.display.config.IDisplayConfig`; máy Exynos/MediaTek hoặc firmware khóa API `requestDisplayModes` / quyền `RESTRICT_DISPLAY_MODES` cho shell UID 2000 sẽ không ép mode ngoài được. DeX không dây chỉ đọc mode Miracast, không chỉnh mode ngoài. |
| **PhoneMirror** (`:feature-phonemirror`) | Android 12+, đang bật **Samsung DeX** (có dây, không dây hoặc DeX Web) | Phản chiếu màn hình điện thoại lên DeX và điều khiển qua chuột/bàn phím/cảm ứng (trong app hoặc PiP nổi góc dưới bên phải). Có công tắc tắt màn hình điện thoại khi chạy DeX và tự đánh thức khi có xác thực sinh trắc học (`BiometricPrompt`). PiP nổi yêu cầu quyền hiển thị trên ứng dụng khác. |
| **DeX Web** (`:feature-dexweb`) | **Android 14 (API 34) trở lên** | Chế độ **Wireless DeX nội bộ** yêu cầu máy Samsung có Wireless DeX (`SemWifiDisplayConfig`). Chế độ **Virtual display (30 FPS)** tạo màn hình phụ qua Android và truyền H.264 tới Chrome trên máy tính qua mạng LAN (khả năng lên tới 4K phụ thuộc encoder phần cứng của máy). |
| **S Pen Air Mouse** (`:feature-spen`) | Android 12+, thiết bị Samsung có cờ hệ thống `com.sec.feature.spen_usp` và S Pen hỗ trợ **Air Actions (BLE)** | Mục **S Pen** chỉ xuất hiện trên máy có tính năng S Pen của Samsung (các máy Galaxy không có cờ này sẽ tự ẩn mục S Pen). Cần APK build kèm 2 JAR Samsung S Pen Remote SDK, bật **Thao tác không chạm** trong One UI, cấp quyền **Thiết bị ở gần** và **Thông báo**. |
| **Bảo vệ pin** (`:feature-bypass`) | Android 12+, Samsung One UI có cài đặt **Bảo vệ pin Tối đa** | Đọc/ghi các khóa cài đặt Bảo vệ pin của Samsung (`protect_battery`, `battery_protection_threshold`, `battery_protection_recharge_level`) theo mức 20%–100%. Thông báo **Live Updates** cần Android 16 (API 36) trở lên. Không hỗ trợ đổi ngưỡng trên máy không dùng cơ chế Bảo vệ pin của Samsung. |

## Yêu cầu Shizuku (Dành cho máy không root)

Ứng dụng **không cần root máy** và được thiết kế để chạy thông qua **Shizuku**.

- **Phiên bản & chế độ bắt buộc:** Phải dùng **Shizuku ≥ 13** chạy bằng quyền **ADB shell (`UID 2000`)**.
- **Không dùng chế độ Root (`UID 0`):** Mã kiểm tra trong `:core-shizuku` (`ShizukuAccess`) và các UserService (`DisplayUserService`, `PhoneMirrorShellService`, `ShellDisplay`, `ShellMouse`, `ShizukuChecks`) đều khóa cứng `UID == 2000`. Nếu khởi động Shizuku bằng root, ứng dụng sẽ báo *"Shizuku cần chạy bằng ADB shell (UID 2000)"* và không kích hoạt dịch vụ.
- **Nếu chưa bật Shizuku:** Bạn vẫn mở được giao diện Tổng quan, xem thông tin màn hình/pin cơ bản và vào Cài đặt, nhưng các thao tác điều khiển hệ thống sẽ bị khóa.

### Shizuku được dùng để làm gì trong từng tính năng?
- **DeX Auto Hz:** Gọi API ẩn của `SurfaceFlinger`, `IDisplayManager`, `IMultiTaskingBinder`, đọc/đổi mode Qualcomm và tự hoàn nguyên độ phân giải/Hz khi rút màn hình.
- **PhoneMirror:** Phản chiếu `Display.DEFAULT_DISPLAY`, khóa/tắt màn hình điện thoại trong phiên DeX và bơm thao tác chạm/chuột/phím (`InputManager.injectInputEvent`) về điện thoại.
- **DeX Web:** Khởi tạo phiên Wireless DeX / Virtual Display và truyền sự kiện chuột, bàn phím từ Chrome vào đúng `Display ID`.
- **S Pen Air Mouse:** Tạo thiết bị chuột ảo UHID / `uinput` dưới quyền shell UID 2000 (`ShellMouse`).
- **Bảo vệ pin:** Đọc và ghi tạm thời các thiết lập Bảo vệ pin Samsung kèm nhật ký hoàn nguyên an toàn khi rút cáp hoặc dừng phiên.

### Cách bật Shizuku trên máy không root
1. Cài ứng dụng **Shizuku** (phiên bản 13 trở lên).
2. Bật **Tùy chọn nhà phát triển** trên điện thoại → bật **Gỡ lỗi không dây (Wireless debugging)** (hoặc dùng cáp USB + ADB trên máy tính).
3. Mở Shizuku → chọn **Khởi động qua Gỡ lỗi không dây** (hoặc chạy lệnh `adb` theo hướng dẫn của Shizuku) để Shizuku chạy ở chế độ **ADB shell (UID 2000)**. [Hướng dẫn Shizuku](https://shizuku.rikka.app/guide/setup/)
4. Mở **DeX Advanced** → vào **Cài đặt → Shizuku → Quản lý quyền Shizuku** → chọn **Cho phép**.
5. *(Khuyên dùng trên One UI)* Vào cài đặt pin của ứng dụng để đặt **Không hạn chế** cho cả **Shizuku** và **DeX Advanced**, tránh bị hệ thống đóng tiến trình nền khi tắt màn hình điện thoại.

## Thiết bị đã thử nghiệm

Theo nhật ký kiểm thử và tài liệu trong mã nguồn hiện tại:

- **Samsung Galaxy S24 Ultra (`SM-S928B`):** Thiết bị kiểm thử chính cho toàn bộ ứng dụng — bao gồm **DeX Auto Hz** (DeX có dây, không dây, xác nhận 15 giây, khôi phục khi rút cáp), **PhoneMirror** (cửa sổ trong app & PiP nổi, tắt màn hình điện thoại, đánh thức khi có sinh trắc học), **S Pen Air Mouse**, **Bảo vệ pin** (20%–100%) và **DeX Web** (bản độc lập 0.1.1 trở đi đã xác nhận hoạt động trên `SM-S928B` chạy **Android 17**).
- **Tham chiếu biến thể khác:** Phần giao tiếp Qualcomm `IDisplayConfig` có đối chiếu cấu trúc AIDL từ tài liệu nghiên cứu trên **Galaxy S24 Ultra (`SM-S928U`)**.
- **Các thiết bị Samsung Galaxy / Android khác:** Chưa có kết quả kiểm thử trực tiếp được ghi nhận trong repo. Các máy Galaxy đời khác (One UI 5.1+ / Android 12+) hoặc máy Android 14+ dùng Virtual Display của DeX Web có thể hoạt động từng phần tùy theo firmware, SoC và quyền API hệ thống cấp cho `UID 2000`.

## Phát hành tự động trên GitHub

Mở dự án ngay ở thư mục gốc của repo. Khi muốn tạo bản mới, tăng cả `versionCode` và `versionName` trong `app/build.gradle.kts`, rồi commit và push mã nguồn lên `main`. Workflow **Publish DeX Advanced APK** chạy unit test và Android Lint, build APK release, xác minh chữ ký và đăng APK vào GitHub Releases. Tag lấy từ `versionName` của APK. Nếu tag đã có bản phát hành, workflow chỉ chạy build và kiểm thử.

Thiết lập một lần bằng GitHub CLI đã đăng nhập bằng tài khoản có quyền quản lý Actions secrets của repo. Dùng keystore đã ký các bản DeX Advanced trước đây để cài đè. Tham số cuối trỏ tới thư mục chứa hai JAR Samsung từ dự án S Pen gốc.

```bash
bash scripts/configure-github-release.sh bjendaik/DexAdvanced /path/to/signing.keystore /path/to/spen/libs
```

Sau khi thiết lập, có thể chọn **Actions → Publish DeX Advanced APK → Run workflow** trên nhánh mặc định để chạy lại cùng phiên bản. Keystore và Samsung SDK được tải từ GitHub Actions secrets khi build. [GitHub Releases](https://github.com/bjendaik/DexAdvanced/releases)

Trong ứng dụng, vào **Cài đặt → Cập nhật phần mềm** để xem nội dung thay đổi và tải bản mới từ Releases. Khi tải xong, bấm **Cài đặt** để mở trình cài đặt Android. Ứng dụng kiểm tra khi mở và định kỳ khi Android cho phép chạy nền. Thông báo bản mới tuân theo cài đặt thông báo của DeX Advanced.

Khi phát hành, ghi `versionName` trên dòng đầu tiên và mô tả thay đổi ở các dòng tiếp theo của `app/src/main/res/raw/release_notes.txt` (Tiếng Việt) và `app/src/main/res/raw-en/release_notes.txt` (English). Nội dung hiển thị trong ứng dụng và GitHub Releases.

### Dùng lại cho dự án Android khác

Chép `.github/workflows/android-release.yml`, `.github/workflows/publish-apk.yml` và `scripts/configure-github-release.sh` vào thư mục gốc của repo mới. Đổi tên workflow, nhánh, `apk_name`, `sdk_packages` và `build_tools` theo dự án. Nếu dự án chỉ dùng Android SDK thông thường, bỏ `require_spen_sdk` và ánh xạ `spen_sdk`, rồi chạy script với hai tham số đầu. Đặt `certificate_sha256` theo chứng chỉ ký của dự án mới hoặc bỏ dòng đó nếu chưa có bản phát hành để so sánh. Mẫu dùng Gradle Wrapper và một APK từ module `:app`.

## Mã nguồn và phạm vi hiện tại

| Module | Nguồn | Trạng thái |
|---|---|---|
| DeX Auto Hz | `SDA-1.10.3-source.zip` do người dùng cung cấp | Giữ mã Java, AIDL, JNI, widget và dịch vụ nền trong `:feature-display`. Trang **Màn hình** dùng lại bộ điều khiển gốc. |
| S Pen Air Mouse | `S-Pen-Air-Mouse-DeX-1.3.7-Chuyen-Du-An.zip` do người dùng cung cấp, trùng mã nguồn với [bjendaik/S-Pen-Air-Mouse-Dex @ 1c2bf04](https://github.com/bjendaik/S-Pen-Air-Mouse-Dex/tree/1c2bf0455f28de50ddaead3303c0b1de1269881c) | Giữ mã Kotlin, AIDL, JNI, cấu hình và bài kiểm thử trong `:feature-spen`. Đóng gói hai JAR Samsung từ ZIP. |
| Bảo vệ pin | `SamsungChargingDisplayTest.zip` v0.6 do người dùng cung cấp | Dùng bộ điều khiển Bảo vệ pin Tối đa cùng mã đọc BatteryManager, widget, overlay, thông báo và phần chẩn đoán gốc. |
| DeX Web | `DeX-Web-0.1.8-DexAdvanced.zip` do người dùng cung cấp | Có mục **DeX Web** trong menu chính trên Android 14 trở lên. Hỗ trợ Wireless DeX hoặc virtual display qua Chrome, chuột, bàn phím và truyền tệp trong mạng LAN. [Hướng dẫn DeX Web](feature-dexweb/USAGE.md) |
| PhoneMirror | Phát triển nội bộ trong `:feature-phonemirror` | Có mục **PhoneMirror** để phản chiếu và điều khiển màn hình điện thoại ngay trên DeX (trong app hoặc PiP nổi), hỗ trợ tắt màn hình điện thoại khi dùng DeX và tự sáng lại khi có xác thực sinh trắc học. |

### DeX Auto Hz 1.10.3

- Mã gốc nhận diện màn hình bằng Display ID và định danh phần cứng, sử dụng Samsung High Refresh, đường mode Android hoặc Qualcomm tùy firmware, và điều phối nhịp qua SurfaceFlinger. Tùy chọn giữ nhịp điện thoại là thao tác riêng. Mặc định chỉ thử mode trên màn hình đã chọn. Nếu người dùng từng xác nhận một mode điện thoại, cơ chế gốc có thể áp lại chính hồ sơ đó.
- Khi màn hình có dây ngắt, dịch vụ trả chính sách độ phân giải và tần số quét của điện thoại về giá trị trước khi áp cấu hình trong phiên màn hình ngoài. Dịch vụ chờ một khoảng ngắn để nhận diện màn hình đang kết nối lại và đọc lại chính sách sau khôi phục.
- Báo riêng Hz Android, nhịp vẽ đo tại cửa sổ đang mở và timing Qualcomm khi đọc được. DeX không dây chỉ báo mode Miracast mà Android cung cấp. Mã gốc chỉ điều chỉnh mode ngoài trên đường có dây.
- Sau khi bấm **Áp dụng**, mục xác nhận hiện ngay dưới nút với thời gian còn lại, **Hủy** và **Giữ thay đổi**. Bấm **Giữ thay đổi** trong 15 giây để lưu ngay độ phân giải và Hz của phiên thử cho màn hình tương ứng. Số đo Android và Qualcomm được hiển thị riêng. UserService xử lý hết hạn kể cả khi chuyển trang hoặc thu nhỏ ứng dụng và dùng nhật ký shell riêng theo package để hoàn tác khi cần.
- Giữ widget launcher `TelemetryWidget`, dịch vụ nền `FloatingWidgetService` loại `specialUse`, `BootReceiver`, thông báo xác nhận và áp lại hồ sơ theo đúng định danh màn hình. Công tắc áp lại hồ sơ nằm trong trang **Màn hình**. Hai bộ chọn độ phân giải và Hz đọc lại chế độ thực tế sau khi áp hồ sơ hoặc khôi phục. Quyền thông báo được quản lý trong **Cài đặt → Thông báo**.
- Mã gốc dùng Application `DexApplication`, quyền foreground service, thông báo, Wi-Fi state, nhận boot và Shizuku API 13.1.5. Các thư viện Android gồm Material 1.12.0, AppCompat và AndroidX Core. JNI `libdexddc.so` dùng NDK 27.2.12479018. Các quyền và provider Shizuku được hợp nhất trong APK.

### S Pen Air Mouse

- Mục S Pen hiện khi PackageManager báo tính năng Samsung `com.sec.feature.spen_usp`. Trang có hai phần **Kết nối** và **Độ nhạy**. Air Mouse ưu tiên màn hình DeX khi có và dùng chế độ tiết kiệm pin khi bút không hoạt động. [Samsung Galaxy Store](https://seller.samsungapps.com/guidePopup.as?localeLanguage=ko&numcid=0201020000&viewmore=0201020102)
- Thanh **Độ nhạy** chạy từ ×1 đến ×4, tương ứng 100% đến 400%. Mức đã lưu dưới 100% được đưa về ×1 khi sử dụng hoặc khôi phục.
- Bấm rồi thả nhanh để nhấp trái. Giữ nút và giữ bút yên ít nhất 500 ms, sau đó thả để nhấp phải. Giữ nút và di chuyển bút trong chế độ rê chuột để kéo bằng chuột trái. Nút vẫn gửi thao tác chuột khi đồng thời đánh thức cảm biến chuyển động.

- Giữ bộ lọc và thuật toán di chuyển, nhấn trái/phải, kéo, cuộn, Back/Next, hiệu chỉnh tâm và góc 90°, tùy chọn hướng trục, theo dõi khe và tự kết nối lại. `MouseSessionService` dùng loại foreground service `connectedDevice` và giữ phiên khi chuyển menu. `ShellMouse` dùng UHID hoặc uinput dưới ADB shell UID 2000.
- `PenWatcherBootReceiver` khôi phục theo dõi nếu đủ điều kiện. `PenConnectionActivity` là cửa sổ kỹ thuật của SDK, có quyền `DUMP` và kiểm tra token. Quyền người dùng gồm Thiết bị ở gần và thông báo. Quyền khai báo thêm là `BIND_SPEN_REMOTE`.

#### Chuẩn bị SDK S Pen

Mã kết nối Samsung SDK và mã xử lý sự kiện bút có sẵn trong checkout công khai. [SpenSource.kt](feature-spen/src/main/java/vn/spenairmouse/dex/SpenSource.kt) · [MouseSessionService.kt](feature-spen/src/main/java/vn/spenairmouse/dex/MouseSessionService.kt) · [Tài liệu Samsung S Pen Remote SDK](https://developer.samsung.com/galaxy-spen-remote/s-pen-remote-sdk.html)

Để build có hỗ trợ phần cứng S Pen, lấy ZIP S Pen Remote SDK 1.0.1 từ Samsung Developer hoặc dùng bản ZIP SDK bạn đã có. Chạy lệnh sau từ thư mục gốc repo, thay đường dẫn ZIP bằng vị trí tệp của bạn. [Tải SDK từ Samsung Developer](https://developer.samsung.com/galaxy-spen-remote/download.html)

```bash
unzip -j /path/to/S-Pen-Remote-SDK-2-JAR.zip '*sdk-v1.0.0.jar' '*spenremote-v1.0.1.jar' -d feature-spen/libs
```

Gradle tìm `feature-spen/libs/sdk-v1.0.0.jar` và `feature-spen/libs/spenremote-v1.0.1.jar`. Hai JAR được chuẩn bị cục bộ hoặc nạp từ secret `SPEN_SDK_BASE64` trong GitHub Actions. Việc phân phối lại SDK cần có quyền theo điều khoản của Samsung. [Điều khoản Samsung Developer](https://developer.samsung.com/end-user-license?location=global&version=1)

### Bảo vệ pin

- Trong **Bảo vệ pin → Giới hạn sạc**, chọn từ 20% đến 100%, theo từng 1%, rồi bấm **Bật Bảo vệ pin** hoặc bật **Tự bật khi cắm màn hình có dây**. Ứng dụng dùng loại kết nối màn hình do Android báo để tự bật khi DeX Advanced đang hiển thị và Shizuku đã sẵn sàng. Phiên mở khi có màn hình ngoài kết thúc và trả cài đặt Bảo vệ pin về trước phiên khi rút màn hình, kể cả nếu dock vẫn cấp nguồn. Phiên sạc USB độc lập theo dõi việc rút và cắm lại cáp sạc.
- Trang **Bảo vệ pin** có hai thẻ là **Công suất pin** và **Giới hạn sạc**. Thẻ công suất tự cập nhật số watt ước tính, phần trăm pin và nhiệt độ khi trang hiển thị. Phương án đọc dòng theo mA được dùng khi phương pháp ước tính gốc cần giá trị dự phòng. **Ngưỡng đã đọc lại** trong Tổng quan là giá trị Samsung Settings trả về.
- Ứng dụng ghi nhật ký hoàn nguyên trước khi đổi cấu hình. Chọn **Dừng và khôi phục** để kết thúc phiên. Nếu còn cấu hình cần hoàn nguyên sau khi cập nhật hoặc khi Android dừng ứng dụng, khởi động Shizuku và chọn **Khôi phục cấu hình sạc**.
- `BypassMonitorService` giữ phiên giới hạn sạc. `TestService` chạy khi bắt đầu theo dõi hiển thị hoặc phép chẩn đoán. Hai dịch vụ dùng foreground `specialUse` và thông báo riêng. `ChargingWidget` mở trang Bảo vệ pin. Các UserService điều khiển sạc và khảo sát SystemUI kiểm tra ADB shell UID 2000.
- Live Updates cần API 36 trở lên. Phiên bản Android và One UI quyết định trạng thái ưu tiên thông báo. Chế độ mẫu của nguồn gốc chỉ khả dụng trong bản debug riêng với `-PenableChargingSamples=true`.

## Cấu trúc và build

- `:app` chứa Activity chính và tối đa sáu trang với menu Compose Material 3. Menu tự đổi sang bên trái từ 840dp. Mỗi cửa sổ giữ trang và vị trí cuộn riêng. Hồ sơ, hoạt động nền và quyền Shizuku được dùng chung.
- Giao diện dùng màu xanh dương với chế độ Sáng, Tối hoặc Theo hệ thống. Cấu hình AMOLED từ bản cũ chuyển sang Tối khi cập nhật hoặc nhập bản sao lưu.
- Trang **Màn hình** xếp **Thiết bị hiển thị** và **Nhịp vẽ ứng dụng** cạnh nhau từ 560dp chiều rộng nội dung sau khi trừ menu và lề. Khi cửa sổ hẹp hơn, hai khối xếp dọc trong cùng vùng cuộn.
- `:core-shizuku` quản lý một provider. Thao tác cấp quyền nằm trong **Cài đặt → Shizuku**. Các module dùng UserService riêng để giữ cơ chế nền sẵn có.
- `:feature-display` và `:feature-spen` giữ giao diện điều khiển Android View gốc trong vùng nội dung Compose. Namespace nguồn được giữ cho AIDL và JNI.
- `:feature-bypass` giữ giao diện Compose và bộ điều khiển sạc. `:charging-data` giữ số đọc BatteryManager. `:charging-presentation` giữ widget, overlay và thông báo.
- `:feature-dexweb` đóng gói giao diện quản lý phiên, dịch vụ nền, màn hình ảo và tài nguyên trang web. [Hướng dẫn kiểm thử kết nối](feature-dexweb/USAGE.md)
- Trang **S Pen → Kết nối** cho phép bật Air Mouse hoặc tự chạy khi rút bút. Phiên đã bắt đầu chạy trong dịch vụ nền khi chuyển trang hoặc thu nhỏ.

1. Cài JDK 17, Android SDK Platform 35 và 36, Build Tools 35.0.0 và NDK 27.2.12479018. Đặt `ANDROID_HOME` hoặc `sdk.dir` trong `local.properties`.
2. Thêm hai JAR Samsung vào `feature-spen/libs/` theo mục [Chuẩn bị SDK S Pen](#chuẩn-bị-sdk-s-pen).
3. Build và cài APK. Cờ `-PrequireSpenSdk=true` khiến Gradle dừng nếu thiếu một trong hai JAR.

```bash
./gradlew -PrequireSpenSdk=true :feature-display:testDebugUnitTest :feature-spen:testDebugUnitTest :feature-bypass:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

4. Trên Galaxy S24 Ultra, khởi động Shizuku bằng ADB hoặc gỡ lỗi không dây. Trong DeX Advanced, mở **Cài đặt → Shizuku → Quản lý quyền Shizuku**. Cấp quyền thông báo để có thể mở xác nhận trên điện thoại nếu màn hình ngoài tạm tắt. Cấp **Thiết bị ở gần** khi lần đầu dùng S Pen và bật **Thao tác không chạm** trong One UI. [Hướng dẫn Shizuku](https://shizuku.rikka.app/guide/setup/)
5. Trong **Cài đặt → Thông báo**, chọn **Bật hoặc tắt thông báo trong Android** để đổi quyền thông báo của DeX Advanced. Để thu hồi quyền Shizuku, chọn **Thu hồi quyền trong Shizuku**, mở **Quản lí ứng dụng** rồi tắt DeX Advanced.

## Kiểm thử trên Galaxy S24 Ultra

1. Ghi lại phiên bản One UI và Android. Thử điện thoại, DeX có dây và DeX không dây. Trong trang Màn hình, chọn màn hình và tần số rồi phóng to và thu cửa sổ qua ngưỡng 840dp. Kiểm tra hai khối, lựa chọn hiện tại, cuộn, sidebar và đồng bộ cấu hình nếu có hai cửa sổ.
2. Trên DeX có dây, chọn màn hình ngoài theo Display ID, bật Samsung High Refresh rồi đổi mode. Đối chiếu với **Tín hiệu Qualcomm** và OSD màn hình. Dùng hàng xác nhận dưới **Áp dụng** để thử giữ, hủy và chờ 15 giây. Thử đổi trang, thu nhỏ, ngắt dây và ngắt Shizuku trong lúc xác nhận. Quan sát chế độ điện thoại trước và sau từng lần thử.
3. Cắm lại đúng màn hình khi trang **Màn hình** đang mở để kiểm tra áp hồ sơ đã giữ. Kiểm tra bộ chọn độ phân giải và Hz tự cập nhật khi cắm lại, khi bấm **Hủy** và khi hết thời gian xác nhận. Thêm widget **DeX Auto Hz** trong launcher và kiểm tra widget mở đúng trang trong DeX Advanced.
4. Thử S Pen khi đổi menu, thu nhỏ và kết nối lại Shizuku. Kiểm tra chuột trên đúng màn hình, thao tác nút, độ nhạy, chạy tự động khi rút bút và khôi phục tiến trình. Trên thiết bị thiếu cờ S Pen, kiểm tra menu dưới, sidebar, Tổng quan và Cài đặt.
5. Xuất cấu hình JSON, đổi tùy chọn, rồi nhập lại để xác nhận giao diện, hồ sơ màn hình, cấu hình S Pen và ngưỡng Bảo vệ pin được phục hồi.
6. Trên tài khoản Android chính, thử giới hạn 20%, 40%, một ngưỡng lẻ và 100%. So mức pin và trạng thái nạp với cài đặt Samsung khi cắm, rút và cắm lại cáp USB. Thử đổi độ phân giải và Hz điện thoại rồi chỉ rút cáp màn hình trong khi dock vẫn cấp nguồn. Đối chiếu cấu hình điện thoại và ngưỡng Bảo vệ pin với giá trị trước phiên, kể cả khi thu nhỏ ứng dụng. Thử tiếp dừng phiên, mất Shizuku và chạy Air Mouse cùng lúc.

## Kiểm chứng

APK debug phục vụ kiểm thử. Các cơ chế điều khiển phần cứng Samsung và kết nối S Pen trên Galaxy S24 Ultra cần kiểm thử trên thiết bị thật.

Bản 0.4.10 build thành công với `-PrequireSpenSdk=true` và vượt qua 71 bài kiểm thử tự động. Bộ kiểm thử bao gồm đồng bộ lựa chọn theo chế độ màn hình đã khôi phục, nhấp trái khi thả nhanh, kéo khi di chuyển lúc giữ nút và nhấp phải khi thả sau khi giữ yên. Bản APK dùng chữ ký debug của các bản DeX Advanced trước và chứa hai thư viện Samsung S Pen.

Ứng dụng dùng SDK 36 để biên dịch Live Updates và target SDK 35 để giữ hành vi tương thích Android của các bản tích hợp trước. Dữ liệu mẫu tắt trong APK kiểm thử mặc định và trong cấu hình release.
