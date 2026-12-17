# Camera Viewer — USB hot-plug

Target: Base 0.4.33 (108), Core 1.4.1 / API 2.
Base Build ID: `a015b26cf064fffb0d03e2e5d8cc21a07710df4f-49797333766-1`.

DEV.4 put Camera2 callbacks and UVC native calls on the same `HandlerThread`.
If native teardown did not return, the 1.5-second wait expired but the worker
was still blocked. This could leave both UVC and Camera2 unable to run.
The native call that blocks on a given device still needs hardware evidence.

DEV.5 has one preview intent and one active session. Camera2 built-in,
Camera2 external, and USB Host each have a separate worker lane; HDMI
capture over USB shares the UVC lane and has its own no-signal behavior.
Retiring a session invalidates its callbacks and releases its preview lease.
Timeout logs a diagnostic; the closing lane remains unavailable until
cleanup actually completes. Camera2 can still open if UVC hangs. The module
does not start a second UVC worker while the old one is quarantined. Explicit
source switches replace the underlying buffer queue while keeping the preview
window, so a blocked producer cannot hold the next backend's surface.

USB discovery and permission handling stay active while the panel or
overlay is in use. An active device can reconnect with a new USB address.
A serial is preferred; for devices without a serial the fallback requires
an unambiguous match and keeps existing same-model devices out of the match.
Physically indistinguishable replacements cannot always be identified.
An HDMI card that stops producing frames stays open and shows a no-signal
message. Cards that keep sending placeholder frames may not expose signal loss.

## DEV.6: replug and USB permission

DEV.5 checked whether the USB worker was free before requesting Android's USB
permission. DEV.6 requests permission for the currently attached device even
while a previous session is closing. The new session can open only when both
permission and teardown are confirmed. Unplug cancels the old permission
token. Denial, request failure, timeout, and blocked teardown have separate
messages. `adb logcat -v time -s DexCameraUsb` captures device addresses,
permission request/result, session open, and the start/end of each close step.

If a log shows a native call still stuck, a follow-up could move UVC to a
non-exported, same-UID bound service in an `android:process=":camera_uvc"`
process declared by the Camera split. Keep USB permission and the preview
window in the main process; pass the `Surface` over Binder and resolve the
current device in the service. Fence callbacks by session and wait for
confirmed worker-process death before rebinding after a hang. A permanently
blocked kernel driver can still prevent recovery. This needs a split manifest
change, OTA compatibility validation, and real-device tests for permission,
process death and DeX. DEV.6 uses the existing manifest.

## Nghiệm thu trên Galaxy S24 Ultra / Samsung DeX

Các mục dưới đây chờ chủ dự án xác nhận trên thiết bị thật:

- [ ] Mở camera trước và sau; mở USB UVC; rút khi preview đang chạy. Cửa sổ giữ nguyên và hiện trạng thái chờ.
- [ ] Cắm lại cùng USB khi vẫn muốn xem; xác nhận preview tự tiếp tục và giữ độ phân giải, FPS, định dạng, xoay, lật, chế độ hiển thị. Lặp lại ít nhất 10 lần.
- [ ] Rút khi đang kết nối hoặc đang tạm dừng. Sau khi tạm dừng/đóng, cắm lại không tự mở.
- [ ] Trong lúc chờ USB, mở camera trước/sau. Cắm lại USB khi Camera2 đang hoạt động; USB không giành preview.
- [ ] Từ chối quyền USB, cấp lại và thử rút USB khi hộp thoại quyền đang mở. Nếu có hai camera cùng loại, xác nhận không tự chọn nhầm.
- [ ] Với HDMI Capture: ngắt và nối lại nguồn HDMI, rồi rút cáp USB của card. Phân biệt mất tín hiệu và ngắt thiết bị.
- [ ] Lặp lại trên cửa sổ nổi DeX ở Normal, Always-on-top và Full-screen; kiểm tra vị trí/kích thước giữ nguyên.
- [ ] Thử bật Camera2 sau nhiều vòng đổi nguồn; kiểm tra tài nguyên/worker không tăng qua những phiên đã đóng. Khi có timeout, ghi chẩn đoán `camera.close.timeout` và kiểm tra tài nguyên chỉ còn bị giữ ở backend bị treo.
- [ ] Cập nhật từ DEV.4 trong Module Center, gỡ rồi cài lại Camera, xác nhận DEV.5. Giữ phiên Samsung DeX; không đóng app hoặc khởi động lại máy để phục hồi preview.

Phát hành và kiểm tra tương thích theo [hướng dẫn Module OTA](../docs/module-only-ota.md).
