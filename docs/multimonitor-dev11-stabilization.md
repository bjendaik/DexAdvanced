# Multi Monitor 1.2.1-dev.11 — Legacy Display 0 Stabilization & Diagnostic Integrity

Tài liệu ghi nhận kết quả kiểm thử DEV10 trên thiết bị thật **Samsung Galaxy S24 Ultra (SM-S928B, Android 17 / API 37 / One UI platform 180000, Shizuku UID 2000 không root)** và phạm vi ổn định hóa của `1.2.1-dev.11`.

## 1. Kết quả kiểm thử máy thật từ DEV10 (đã xác nhận bởi chủ dự án)

- **Cấu hình đã xác nhận hiệu quả**: `LegacyExperimentEnabled=TRUE`, `EffectiveResetTriggerMode=immediate_on_drag_start`, `EffectiveResetTarget=display0_legacy_phone`, `ResetDeviceDisplayId=0`, `PhonePointerEnabled=OFF`, `PhoneInPointerTopology=FALSE`, `ResetRouteVerified=TRUE`.
- **Trải nghiệm thực tế**: Kéo cửa sổ về mép và vượt mép rất chậm giữa màn hình DeX có dây (`d140`) và không dây (`d141`) đã cải thiện rõ rệt so với `Immediate + External` và `DEV2` gốc.
- **Bằng chứng log native nổi bật (13 phiên hiển thị `s#33`–`s#45`)**:
  - `s#35` (`task=54562`): 10 lượt qua mép liên tục (`d140 <-> d141`), thả về nguồn với `NO_INDICATOR` + `ACTION_UP`.
  - `s#37` (`task=54562`): chuyển task native thành công `d140 -> d141` (`Transition 7423`, `desk=54557`, `NATIVE_TRANSFER_CONFIRMED`).
  - `s#38` (`task=54562`): chuyển task native ngược chiều `d141 -> d140` (`Transition 7424`, `desk=54551`, `NATIVE_TRANSFER_CONFIRMED`).
  - `s#45` (`task=54428`): 2 lượt qua mép, quay lại nguồn (`NATIVE_CONTINUITY_OBSERVED`, không phải lỗi chuyển màn hình).
  - `s#33` (`task=54562`): 1 phiên báo `EARLY_NATIVE_CANCEL_CONFIRMED` (`dur=10ms`, `NO_INDICATOR`), nhưng DEV10 chưa lưu snapshot cấu hình riêng cho từng phiên nên chưa kết luận chắc chắn nguyên nhân.
- **Tác dụng phụ đã quan sát**: `PhoneScreenWakeObserved=TRUE` / `PhoneDisplayPowerState=ON` khi định tuyến Display 0. DEV11 chỉ ghi nhận thụ động (`PhonePowerStateBeforeReset`, `PhonePowerStateAfterReset`, `PhoneWakeCorrelation`, `PhoneWakeCauseConfidence`) và **không** thao tác nguồn màn hình hay đánh đổi cơ chế kéo đã hoạt động.

## 2. Cơ chế được khóa nguyên vẹn trong DEV11

1. **DEV2 gốc (khi Legacy Reset Experiment = TẮT)**: giữ nguyên 100% (`uinput`, `REL_X=1`, `EDGE_TRIGGERED`, `EXTERNAL`, `2dp`, `0.5dp`, `20ms`, mặc định `0ms`), bỏ qua toàn bộ thiết lập thử nghiệm đã lưu, không thêm tác vụ đồng bộ trên đường chạy nóng.
2. **Đường chạy Legacy Display 0 đã xác nhận**: giữ nguyên 100% đăng ký `uinput` (`DexAdvanced Drag Reset`, `6353:57005`, `dexadvanced-window-drag-reset`), lệnh `[2,0,1,0,0,0]`, kích hoạt tức thì `0ms`, tối đa 1 lần/lượt kéo, gắn Display 0 khi Phone Pointer = OFF và xác minh ngoài topology.

## 3. Các lỗi chẩn đoán đã sửa trong DEV11

- **Bug A (`s#20`)**: Đóng băng sự kiện `WM_DRAG_END` khớp đầu tiên; tương tác thanh tiêu đề sau đó tự động chốt phiên cũ và chuyển sang ngữ cảnh mới.
- **Bug B (`s#40`)**: Loại trừ hoàn toàn sự kiện resize (`ctrlType > 0`, ví dụ `ctrlType=10`) và sự kiện của task khác (`54428` vs `54562`).
- **Bug C (`s#39`)**: Giới hạn cửa sổ bằng chứng muộn sau `WM_DRAG_END`, tự động lưu trữ phiên đã xong và chặn sự kiện cảm ứng `TOOL_TYPE_FINGER` / `displayId=0` / `Launcher` / `QuickSettings` / `Recents` / `WAKE` / `OPEN`.
- **Phân loại chuyển màn hình (`s#8`, `s#12`)**: Tách `DisplayAtNativeDragEnd`, `DisplayAfterTransferCommit` và `LaterTaskDisplay` để lần mở ứng dụng về sau không ghi đè chuyển đổi native đã xác nhận; tách thao tác thả cùng màn hình không qua mép thành `NATIVE_SAME_DISPLAY_DROP` (`NativeDragSurvivedFirstCrossing=NOT_APPLICABLE`).
- **Snapshot cấu hình bất biến & thời lượng theo mốc xảy ra (`s#45`)**: Lưu `SessionConfigSnapshot` cho từng phiên, gom thống kê theo cấu hình hiệu lực (loại `UNKNOWN` khỏi tỷ lệ từng cấu hình), tính thời lượng theo mốc xảy ra (occurrence) trong cùng epoch đồng hồ.
- **Bản đồ topology & desk**: Đọc `displayId=` trên dòng `Task`, đặt lại ngữ cảnh khi gặp mục tóm tắt không thuộc cây hiển thị, lọc bỏ màn hình cũ/không liên quan (như `d21`), cập nhật từ `addDeskActivationChanges`, và tách `ObservedPointerCrossings` (topology hiện tại) khỏi `HistoricalPointerCrossings`.

## 4. Các điểm chưa xác minh (chờ nghiệm thu DEV11 trên SM-S928B)

- Nguyên nhân gốc của `s#33` trong bộ log DEV10 (cần dữ liệu DEV11 có `SessionConfigurationSnapshot` đầy đủ).
- Chưa nghiệm thu thực tế gói `1.2.1-dev.11` trên SM-S928B (20+ lượt vượt mép chậm mỗi chiều + kiểm tra hồi quy DEV2 khi tắt thử nghiệm).
- Dưới Shizuku UID 2000 không root, `PhysicalButtonContinuityVerified` tiếp tục báo trung thực là `UNKNOWN`.
