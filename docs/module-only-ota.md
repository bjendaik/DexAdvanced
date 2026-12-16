# Nghiệm thu Independent Module OTA

Base 0.4.32 (107) là bản đầu tiên đọc phiên bản từ APK đã cài và kiểm tra
`module-updates/<targetBaseBuildId>/index.json`. Core vẫn là 1.4.1 / API 2.

## Chuẩn bị trên Galaxy S24 Ultra

1. Chạy **Modular Build and Catalog** với `mode=base`, `channel=catalog-only`. Tải bộ APK có chữ ký persistent từ artifact, lưu `Build ID` trong `BUILD-INFO.txt` và cài cùng lúc Base, sáu split Stable và Camera Viewer `0.1.0-dev.2`. Nếu nâng từ 106, dùng bộ 107 cùng chữ ký để giữ dữ liệu.
2. Bật Experimental Mode bằng bảy lần nhấn theo luồng hiện có. Đổi một tùy chọn Camera, ghim Camera và Display Control ở vị trí dễ nhận biết, sau đó ghi lại trạng thái.
3. Chạy module-only cho `camera` phiên bản `0.1.0-dev.3` với `targetBaseBuildId` ở bước 1, `publishModule=true`. Kiểm tra artifact chỉ có APK Camera, `index.json`, `SHA256SUMS.txt` và `BUILD-INFO.txt`.

## Kiểm tra trên máy thật

- Mở Trung tâm module, xác nhận chấm và nút **Cập nhật** cho Camera, không có đề nghị nâng Base. Có thể giữ phiên DeX đang hoạt động. Mở Camera hoặc cửa sổ nổi rồi nhấn cập nhật. Cho phép Android xác nhận nếu được hỏi và mở lại app nếu Android dừng tiến trình.
- Đối chiếu đường dẫn APK bằng `adb shell pm path com.dexadvanced.app`. Chạy `adb shell sha256sum <đường-dẫn-apk>` cho từng file trước và sau. Base (chứa Core) và sáu split Stable phải có cùng SHA-256; Camera phải khớp SHA-256 trong index. App xác minh phiên bản và SHA-256 của split đã cài trước khi báo thành công.
- Bật chế độ máy bay, dừng rồi mở lại app. Camera vẫn hiện `0.1.0-dev.3`, nút cập nhật biến mất, tùy chọn Camera và thứ tự ghim giữ nguyên. Bật mạng, gỡ riêng Camera rồi cài lại từ Trung tâm module: kết quả phải là DEV.3.
- Khi có một Base mới hơn dùng để thử nghiệm, kiểm tra Base OTA từ chối bộ APK chứa Camera cũ hơn DEV.3. Kiểm tra lại với bộ APK có phiên bản Camera bằng hoặc mới hơn.
- Lặp lại cập nhật riêng với Display Control `1.0.0 → 1.0.1` trên đúng Base 107. Tắt Experimental Mode để xác nhận cập nhật Stable không phụ thuộc chế độ này. Nếu Display Control còn Scale chờ khôi phục, kết nối Shizuku và màn hình gốc trước khi thử lại. Khi thành công, chỉ SHA-256 của Display Control được thay đổi.

## Phát hành riêng Display Control

Tăng `version` trong `displaycontrol/module.json` cùng thay đổi của module.
Dùng Build ID của bộ Base đã phát hành hoặc bộ Base thử nghiệm cần nhận cập
nhật. Giữ `hostVersionCode` và Core như bộ đích.

```sh
gh workflow run modular-build.yml --ref feature/module-only-ota \
  -f mode=module-only -f moduleId=displaycontrol \
  -f targetBaseBuildId="$BASE_BUILD_ID" -f publishModule=false
```

Chạy lại với `publishModule=true` sau nghiệm thu để cập nhật index của Base
đích. Trong giai đoạn nghiệm thu, chỉ bật `publishModule` khi đích là bộ Base
`catalog-only`. Workflow kiểm tra chữ ký, nội dung Base được dựng lại, manifest
của split và các ID tài nguyên Android hiện có. Nếu thay đổi cần Base mới
hoặc đổi hợp đồng module, dùng luồng build Base.
