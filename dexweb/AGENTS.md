# Module: DeX Web (`:dexweb`)

## Chức năng
- Phát Samsung Wireless DeX hoặc màn hình ảo H.264 qua LAN tới Chrome (HTTP + WebSocket, MSE fMP4).
- Nhận chuột/bàn phím từ trình duyệt và gửi vào display đích bằng `InputManager` qua Shizuku UserService (`ShellDisplay`).
- Truyền tệp hai chiều giữa Chrome và điện thoại, ghép nối bằng mã trên điện thoại.

## Hợp đồng Core & Bridge
- Implement `com.dexadvanced.bridge.ModularFeature` tại `com.dexadvanced.lab.dexweb.DexWebFeatureEntry`.
- Đăng ký `BridgeRegistry.virtualDisplay` (`VirtualDisplayBridge`) để Display Control gắn cấu hình độ phân giải/DPI cho màn hình ảo DeX Web mà không import trực tiếp giữa hai split.
- Trang DeX Web chọn chế độ chạy. Điều chỉnh màn hình ảo trong trình duyệt hoặc trong Display Control nếu đã cài.
- Tài nguyên độc quyền: `display.virtual.dexweb`.

## Giới hạn
- Yêu cầu Android 14+ (`DexWeb.isSupported`).
- HTTP không mã hóa: chỉ dùng trên LAN/hotspot tin cậy.
- Không dùng chung phiên Wireless Display với Multi Monitor cùng lúc.

## Build & Test
- `./gradlew :dexweb:assembleDebug :app:lintDebug`
- Kiểm thử thiết bị thật cần Galaxy S24 Ultra + Shizuku; chưa chạy trong lần port này.
