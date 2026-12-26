# Multi Monitor 1.2.1-dev.10 — Historical Legacy Reset & Isolated Display 0 Routing

Tài liệu đối chiếu các commit lịch sử thực tế trong `bjendaik/DexAdvanced` được dùng để tái hiện thử nghiệm **Legacy Reset Experiment** trên nền `1.2.1-dev.9` mà không thay đổi đường chạy gốc DEV2.

## 1. Các commit lịch sử đã kiểm tra

| Commit | Phiên bản | Nội dung thực tế tái hiện |
|---|---|---|
| `c37d2192f590b5bf04f1b0dfd4eced08cf86f5c2` | `1.1.0-dev.1` | Khởi tạo reset ngay khi `notifyWindowDragStarted`, dùng uinput `DexAdvanced Drag Reset` (`vid=6353`, `pid=57005`, `port=dexadvanced-window-drag-reset`, `REL_X=1`), gắn `inputAssociation(phone)` với `uniqueId` bắt đầu bằng `local:`. |
| `1dbe29f811db18d8f413358e33ee156af1d1128c` | `1.2.0-dev.6` | Giữ reset tức thì khi bắt đầu kéo qua `DragEventTracker` (0ms, tối đa 1 lần/lượt kéo, debounce/active suppression). |
| `49a5e9f73638ab1ebe7d59d5facb9085dae7d767` | `1.2.0-dev.7` | `effectiveResetTarget(phoneInTopology, configured)` chọn `ResetTarget.PHONE` khi `Boolean.FALSE.equals(phoneInTopology)`, lọc `id == Display.DEFAULT_DISPLAY` với `uniqueId.startsWith("local:")`. |
| `33c5483` (`1.2.0-dev.10`) | `1.2.0-dev.10` | Bổ sung `Mode.EDGE_TRIGGERED` (`edgeTriggered = true`) song song `Mode.FULL`. (Lưu ý: hash đầy đủ trong prompt `33c5483175cd23658e77c60e031a46415` không khớp git object; commit thực trong nhánh là `33c5483`). |
| `8ad47f68af03acc719583a3504f207f99fd1b021` | `1.2.0-dev.12` | Ép `effectiveResetTarget()` về `ResetTarget.EXTERNAL` và gỡ nhánh chọn `ResetTarget.PHONE` khỏi `resolveTargetUniqueId()`. |

## 2. Cơ chế cô lập & 4 cấu hình thử nghiệm

- File cấu hình riêng: `window-drag-legacy-experiment.json` (mặc định **`enabled=false`**, không sửa `window-drag-pref.json` hay journal khôi phục `window-drag.json`).
- Khi **Legacy Reset Experiment = OFF**: bỏ qua toàn bộ thiết lập thử nghiệm đã lưu và chạy 100% DEV2 gốc (`EDGE_TRIGGERED`, `2dp`, `MIN_APPROACH_DP = 0.5f`, `20ms`, `0ms` mặc định, `EXTERNAL`).
- Khi **ON**, hỗ trợ 4 tổ hợp độc lập:
  1. `Edge-triggered + External`
  2. `Immediate + External`
  3. `Edge-triggered + Display 0` *(chỉ khi Phone Pointer = OFF & display 0 xác nhận ngoài topology)*
  4. `Immediate + Display 0` *(chỉ khi Phone Pointer = OFF & display 0 xác nhận ngoài topology)*
- Mọi thay đổi được hoãn lại đến giữa các phiên kéo native (không tạo lại hay đổi route chuột ảo giữa phiên kéo WM Shell đang chạy).
- Nếu Display 0 không hợp lệ hoặc không xác minh được topology (độc lập với trạng thái nguồn màn hình `OFF`/`ON`/`DOZE`), dừng fail-closed và báo lý do — **không** tự ý đổi sang màn hình ngoài.

## 3. Giới hạn đã biết & giả định chưa xác minh

- Dưới Shizuku shell UID 2000 không root, `/dev/input/event*` bị chặn nên `PhysicalButtonContinuityVerified` báo `UNKNOWN` (không suy diễn trạng thái `BTN_LEFT`).
- Giả thuyết việc đổi thời điểm reset (`immediate`) hoặc đích gắn chuột ảo (`display0` vs `external`) có triệt tiêu lỗi hủy sớm và tọa độ bất thường (`x=4656`, `x=4591`, `x=2441`, `x=4299` ở DEV9) **chưa được xác nhận** cho tới khi thử nghiệm trực tiếp trên SM-S928B thật.
- Tác động phụ tiềm ẩn: nếu Display 0 tự sáng màn hình khi nhận sự kiện `REL_X=1`, app sẽ ghi nhận `PhoneScreenWakeObserved=TRUE` (không tự ý đánh thức hay khóa màn hình).
