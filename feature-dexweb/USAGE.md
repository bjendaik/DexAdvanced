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

**Virtual display (30 FPS)** tạo màn hình Android phụ. Trong **Màn hình → Chọn màn hình**, chọn **Màn hình ảo DeX Web** rồi chọn độ phân giải, tỷ lệ và DPI rồi bấm **Áp dụng**. Khi phiên đang chạy, ứng dụng đổi độ phân giải ngay. Khi chưa mở phiên, ứng dụng lưu cấu hình cho lần mở tiếp theo. Mặc định là 16:9 ở 1920×1080. Danh sách 16:9 có từ 1280×720 đến 3840×2160 (4K UHD). Có thêm 16:10 và 21:9. Chế độ này mặc định dùng 240 DPI, mã hóa H.264 và có tốc độ mục tiêu cố định 30 FPS. Khả năng mở từng độ phân giải phụ thuộc encoder phần cứng. Trong trình duyệt đã ghép nối, chọn tỷ lệ và độ phân giải rồi bấm **Áp dụng** để đổi kích thước màn hình ảo trong phiên. Màn hình có thể gián đoạn trong lúc chuyển bộ mã hóa.

Bạn có thể mở **Wireless DeX nội bộ** khi đang cắm màn hình có dây. Khả năng chạy hai màn hình cùng lúc phụ thuộc firmware Samsung. Samsung thương lượng độ phân giải, DPI, FPS và bitrate của luồng Wireless DeX. Nếu phiên dừng do lỗi, ứng dụng hiển thị lý do bên dưới nút phiên.

Miracast và Wireless DeX nội bộ dùng chung Wireless Display. Khi một phiên đang chạy, hãy dừng phiên đó trước khi mở phiên còn lại. Nếu Multi Monitor đã kết nối Miracast, bạn vẫn có thể chọn **Mở màn hình ảo (30 FPS)** trong DeX Web. Chế độ này tạo màn hình Android phụ cho Chrome và giữ phiên Miracast đang chạy.

## Truyền file

- **Máy tính → điện thoại.** Sau khi ghép nối, thả một tệp vào ô trong cột **Truyền tệp** bên phải trên Chrome. Cửa sổ hẹp đặt khu vực này dưới video. Bật **Tự động nhận tệp** để lưu ngay tệp từ trình duyệt đã ghép nối vào `Download/DeX Web`, kể cả khi màn hình tắt. Khi công tắc tắt, chọn **Lưu vào Tải về** hoặc **Từ chối** ngay trên trang DeX Web của điện thoại.
- **Điện thoại → máy tính.** Bấm **Truyền file** trên DeX Web để mở trình chọn tệp Android. Chọn tệp rồi xác nhận gửi. Chrome hiện liên kết tải xuống có thể bấm hoặc kéo ra thư mục.
- Mỗi lượt chuyển một file tối đa 256 MB. Tab Chrome cần giữ kết nối trong khi truyền. Lượt chờ bị hủy khi ngắt tab, thu hồi quyền hoặc dừng phiên.

Từ 1100 px, cụm thông số nằm bên dưới khu vực **Truyền tệp** ở cột phải. Độ phân giải nằm trên tỷ lệ video, tốc độ gửi nằm trên tốc độ nhận. Tốc độ được tính mỗi hai giây dựa trên dữ liệu video, điều khiển và tệp của phiên. Độ trễ hình ảnh ước tính từ mốc ghi hình Virtual Display trên điện thoại đến thời điểm trình duyệt dự kiến đưa khung hình lên màn hình. Kết quả gồm thời gian mã hóa, truyền, đệm và giải mã. Wireless DeX hoặc trình duyệt thiếu mốc thời gian cần thiết sẽ hiển thị —.

## Kết nối

Server HTTP/WebSocket chỉ bind địa chỉ IPv4 riêng đã chọn. DeX Web dùng HTTP để Chrome phát H.264 qua MSE trên LAN. Video, mã ghép nối và token đi trên HTTP không mã hóa, vì vậy chỉ dùng trên LAN hoặc hotspot tin cậy. Quyền ghép nối được nhớ theo địa chỉ máy chủ và IP trình duyệt. Có thể thu hồi quyền trên điện thoại; quyền Kết nối ngay có hiệu lực theo phiên. Mỗi lần chỉ có một trình duyệt điều khiển.

Một interface VPN kiểu tunnel trong dải `100.64.0.0/10` có thể xuất hiện để thử Tailscale nếu Android công bố địa chỉ đó cho APK. Cần kiểm thử đường truy cập vào Android từ tailnet vì khả năng nhận kết nối phụ thuộc cấu hình ứng dụng VPN và thiết bị. DeX Web không cấu hình router, Internet hoặc cổng ADB. Wireless DeX dùng phía nhận RTSP/RTP nội bộ riêng, khác với Wireless debugging dùng để khởi động Shizuku.

## Build

Module được build cùng APK DeX Advanced. [Xem cách build và phát hành ở README của dự án](../README.md#phát-hành-tự-động-trên-github).

[Xem đối chiếu mã nguồn, giấy phép và các phương án kỹ thuật](RESEARCH.md).
