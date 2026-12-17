# Camera Viewer — USB hot-plug

Camera Viewer `0.1.0` (Stable) targets Base 0.4.34 (109), Core 1.4.1 / API 2.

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

On Galaxy S24 Ultra the owner reproduced `USB_TEARDOWN_BLOCKED` in DEV.6. The
old session did not confirm teardown, so the UVC lane remained unavailable.
The field result does not identify which native call stalled or returned an
error.

## DEV.7: USB camera worker process

The Base process owns USB discovery and permission, Camera2, the preview
window, and the Core preview lease. The Camera split declares a private
bound service in `:camera_uvc` using the app UID. Its worker opens the
currently attached device and owns USB connections, UVC handles and the
native watchdog. The host application skips its normal initialization there.

The client sends settings and a `Surface` over Binder Messenger. Frames go
straight to the surface. Generation IDs fence callbacks. On teardown, the
service reports confirmed native cleanup; a separate control deadline can
also terminate the service process if its native worker is stuck. The service
only ever terminates itself. The client waits for Binder death before retiring
a bound session or opening its replacement. It never kills a process by a
previously observed PID.

While viewing the same USB device, the engine can make up to two
automatic retry attempts after a process failure. Camera2 can still open.
The preview window stays in place and can replace its underlying buffer queue.
Update and removal use the existing Core checks: close the overlay, cancel
preview intent, wait for confirmed teardown or Binder death of the tracked
session, and release the lease. A kernel or OS failure that prevents confirmed
exit still blocks unsafe replacement. An attempt that never received a Surface
or opened USB owns no camera resources and does not block package preparation.

## DEV.8: click-to-reveal floating controls

In the floating DeX window, hovering the pointer no longer reveals the
controls. Click once inside the window to show them; the first click only
reveals the controls and does not activate a hidden button. After the pointer
leaves the window, the controls hide after 1.5 seconds. Touch still reveals
the controls on the first tap.

## 0.1.0: Stable

Camera Viewer is promoted from DEV.8 to the Stable channel as `0.1.0`. The
Base 109 module update index publishes the signed split; Base, Core, and the
other Stable modules stay unchanged. Built-in cameras, UVC USB webcams, and
UVC HDMI capture cards are available without Experimental Mode.

For later Camera-only releases, target the accepted Base 109 Build ID and
keep its service declaration and published resource IDs. Add VI/EN notes to
`camera/module.json` as described in the [release notes guide](../docs/release-notes.md).

## Nghiệm thu trên Galaxy S24 Ultra / Samsung DeX

Các mục dưới đây chờ chủ dự án xác nhận trên thiết bị thật:

- [ ] Mở camera trước và sau; mở USB UVC; rút khi preview đang chạy. Cửa sổ giữ nguyên và hiện trạng thái chờ.
- [ ] Cắm lại cùng USB khi vẫn muốn xem; xác nhận preview tự tiếp tục và giữ độ phân giải, FPS, định dạng, xoay, lật, chế độ hiển thị. Lặp lại ít nhất 20 lần.
- [ ] Rút khi đang kết nối hoặc đang tạm dừng. Sau khi tạm dừng/đóng, cắm lại không tự mở.
- [ ] Trong lúc chờ USB, mở camera trước/sau. Cắm lại USB khi Camera2 đang hoạt động; USB không giành preview.
- [ ] Từ chối quyền USB, cấp lại và thử rút USB khi hộp thoại quyền đang mở. Nếu có hai camera cùng loại, xác nhận không tự chọn nhầm.
- [ ] Với HDMI Capture: ngắt và nối lại nguồn HDMI, rồi rút cáp USB của card. Phân biệt mất tín hiệu và ngắt thiết bị.
- [ ] Lặp lại trên cửa sổ nổi DeX ở Normal, Always-on-top và Full-screen; kiểm tra vị trí/kích thước giữ nguyên.
- [ ] Khi UVC lỗi, dùng `adb logcat -v threadtime -s DexCameraUsb` để đối chiếu
  PID, `teardown.timeout` hoặc `teardown.unconfirmed`, và phiên mở lại. Camera2
  và tiến trình chính phải tiếp tục hoạt động.
- [ ] Trên Base 109, gỡ Camera khi UVC gặp lỗi, sau đó cài lại bản DEV mới nhất. Giữ phiên
  Samsung DeX trong quá trình thử; kiểm tra cửa sổ và tài nguyên USB đã được dọn.

Phát hành và kiểm tra tương thích theo [hướng dẫn Module OTA](../docs/module-only-ota.md).
