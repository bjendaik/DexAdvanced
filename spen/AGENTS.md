# S Pen Air Mouse (`:spen`)

- Port của Classic `feature-spen` vào dynamic feature Lab. Samsung SDK nằm ngoài repo (`LAB_SPEN_SDK_DIR`, hoặc `SPEN_SDK_BASE64` trong CI Lab).
- Module sở hữu phiên S Pen và chuột. Chỉ claim `bluetooth.spen` và `input.virtual.mouse` khi có phiên. Theo dõi khe bút chỉ bật từ cấu hình đã lưu hoặc khi người dùng bật.
- Trang điều khiển hiển thị trong Host Lab. Activity kết nối nền dùng quyền `DUMP` và token phiên. UserService xác thực UID app và Shizuku shell trước khi điều khiển chuột.
- Kiểm tra native và unit test trên emulator; thử kết nối, con trỏ và tự chuyển phiên trên thiết bị Samsung hỗ trợ S Pen Remote.
