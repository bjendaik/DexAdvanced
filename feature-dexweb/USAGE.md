# DeX Web

DeX Web 0.1.8 tích hợp trong DeX Advanced để dùng Samsung Wireless DeX trong Chrome qua LAN. Điện thoại chạy DeX, server video và nhận chuột, bàn phím. Máy tính chỉ mở trang web. Module yêu cầu Android 14 trở lên. Bản DeX Web độc lập 0.1.1 từng được người dùng thử trên Galaxy S24 Ultra SM-S928B với Android 17.

## Sử dụng

1. Khởi động Shizuku ≥13 bằng **Wireless debugging** rồi cấp quyền trong **Cài đặt → Shizuku** của DeX Advanced.
2. Chọn **DeX Web** trong menu chính. **Địa chỉ máy chủ** mặc định ưu tiên WLAN khi có địa chỉ IPv4 phù hợp. Có thể chọn địa chỉ LAN khác nếu cần.
3. Khi điện thoại đang mở khóa, chọn **Wireless DeX nội bộ** hoặc **Virtual display (30 FPS)** trong thẻ **Phiên DeX Web**, rồi nhấn **Mở phiên**. Cho phép thông báo rồi nhấn lại nếu Android vừa hiện hộp thoại xin quyền.
4. Mở URL cổng **8080** trong Chrome. Với chế độ mặc định, chọn **Yêu cầu ghép nối** và duyệt mã trùng khớp trên điện thoại. Để vào ngay, bật **Kết nối ngay** trước khi mở phiên, rồi mở địa chỉ `http://IP:8080` hiển thị trên điện thoại.
5. Bấm vào video để dùng chuột và bàn phím. Bấm **Ngắt kết nối** trên Chrome để rời tab và giữ phiên chạy trên điện thoại. Nút **Mở phiên** đổi thành **Dừng phiên** khi server chạy. Bạn cũng có thể dừng từ thông báo.

Khi đổi mục trong ứng dụng hoặc tắt màn hình điện thoại, DeX Web giữ phiên nếu firmware vẫn cung cấp màn hình phụ. Trình duyệt đã được cấp quyền có thể xem hình và gửi chuột, bàn phím tới màn hình DeX đang phát. Mở khóa điện thoại để cấp quyền cho trình duyệt mới hoặc gửi tệp từ điện thoại. Bấm thông báo phiên để quay lại mục **DeX Web**.

Phiên tự dừng sau 60 giây nếu chưa có trình duyệt kết nối, hoặc sau 60 giây kể từ khi trình duyệt ngắt. Tab Chrome đã ghép nối sẽ tự thử kết nối lại khi có phiên mới tại cùng địa chỉ máy chủ.

Để gửi âm thanh media trong Wireless DeX hoặc Virtual display, bật **Âm thanh trên trình duyệt** trước khi mở phiên và cấp quyền khi Android hỏi. Sau khi trình duyệt ghép nối, chọn **Bật tiếng** trong Chrome. Chỉ các ứng dụng cho phép thu âm thanh phát lại mới truyền được tiếng. Android có thể dừng phần âm thanh khi khóa màn hình; khi đó phần hình và điều khiển tiếp tục theo phiên DeX.

**Virtual display (30 FPS)** tạo màn hình Android phụ với một trong các độ phân giải 1280×720, 1600×900, 1920×1080 hoặc 2560×1440. Mặc định là 1920×1080. Chế độ này dùng 240 DPI, H.264 6 Mbps và giới hạn 30 FPS. Độ phân giải khả dụng phụ thuộc encoder phần cứng. Dừng phiên để đổi chế độ hoặc độ phân giải.

Samsung thương lượng độ phân giải, DPI, FPS và bitrate của luồng Wireless DeX. Nếu phiên dừng do lỗi, ứng dụng hiển thị lý do bên dưới nút phiên.

## Truyền file

- **Máy tính → điện thoại.** Mở **Truyền file** dưới video trong Chrome và thả một file vào vùng gửi. Bật **Tự động nhận tệp** để lưu ngay tệp từ trình duyệt đã ghép nối vào `Download/DeX Web`, kể cả khi màn hình tắt. Khi công tắc tắt, mở **Truyền file** trên điện thoại rồi chọn **Lưu vào Tải về**.
- **Điện thoại → máy tính.** Mở **Truyền file** trong DeX Web. Thả file từ My Files vào vùng nhận của ứng dụng khi Android cho phép kéo giữa hai cửa sổ, hoặc nhấn **Chọn file để gửi**. Sau khi xác nhận gửi trên Android, Chrome hiện liên kết. Bấm để tải hoặc kéo liên kết ra thư mục bằng Chrome desktop.
- Mỗi lượt chuyển một file tối đa 256 MB. Tab Chrome cần giữ kết nối trong khi truyền. Lượt chờ bị hủy khi ngắt tab, thu hồi quyền hoặc dừng phiên.

## Kết nối

Server HTTP/WebSocket chỉ bind địa chỉ IPv4 riêng đã chọn. DeX Web dùng HTTP để Chrome phát H.264 qua MSE trên LAN. Video, mã ghép nối và token đi trên HTTP không mã hóa, vì vậy chỉ dùng trên LAN hoặc hotspot tin cậy. Quyền ghép nối được nhớ theo địa chỉ máy chủ và IP trình duyệt. Có thể thu hồi quyền trên điện thoại; quyền Kết nối ngay có hiệu lực theo phiên. Mỗi lần chỉ có một trình duyệt điều khiển.

Một interface VPN kiểu tunnel trong dải `100.64.0.0/10` có thể xuất hiện để thử Tailscale nếu Android công bố địa chỉ đó cho APK. Cần kiểm thử đường truy cập vào Android từ tailnet vì khả năng nhận kết nối phụ thuộc cấu hình ứng dụng VPN và thiết bị. DeX Web không cấu hình router, Internet hoặc cổng ADB. Wireless DeX dùng phía nhận RTSP/RTP nội bộ riêng, khác với Wireless debugging dùng để khởi động Shizuku.

## Build

Module được build cùng APK DeX Advanced. [Xem cách build và phát hành ở README của dự án](../README.md#phát-hành-tự-động-trên-github).

[Xem đối chiếu mã nguồn, giấy phép và các phương án kỹ thuật](RESEARCH.md).
