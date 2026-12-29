package com.nhb.sda;

import android.content.Context;
import java.util.Locale;

final class ServiceMessageLocalizer {
    private ServiceMessageLocalizer() {}

    static String localize(Context context, String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (context == null) return raw;
        Locale locale = com.dexadvanced.notifications.AppLocales.localizedContext(context)
                .getResources().getConfiguration().getLocales().get(0);
        if (locale != null && "vi".equalsIgnoreCase(locale.getLanguage())) {
            return raw;
        }
        return toEnglish(raw);
    }

    static String toEnglish(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String[] lines = raw.split("\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            lines[i] = translateLine(lines[i]);
        }
        return String.join("\n", lines);
    }

    private static String translateLine(String line) {
        if (line.isEmpty()) return line;
        return switch (line) {
            case "Đã giữ mode màn hình mới" -> "Kept the new display mode";
            case "Đã giữ cấu hình đang chạy" -> "Kept the current display configuration";
            case "Đã khôi phục Scale mặc định" -> "Restored default DeX Scale";
            case "Đã khôi phục Scale mặc định cho màn hình ngoài" -> "Restored default DeX Scale for external display";
            case "Đã tắt Samsung High Refresh" -> "Samsung High Refresh turned off";
            case "Đã tắt Phone Panel Pacing và khôi phục panel điện thoại" -> "Turned off Phone Panel Pacing and restored phone panel";
            case "High Refresh đã tắt" -> "High Refresh is off";
            case "High Refresh đã được tắt từ bên ngoài" -> "High Refresh was turned off externally";
            case "High Refresh đang được DexAdvanced quản lý" -> "High Refresh is managed by DexAdvanced";
            case "High Refresh đang được quản lý cho màn hình khác" -> "High Refresh is managed for another display";
            case "Đã trả quyền điều chỉnh nhịp vẽ về Android" -> "Restored app frame pacing to Android";
            case "Đã áp lại cấu hình đã lưu" -> "Reapplied saved display profile";
            case "Mode và nguồn nhịp đã được áp dụng" -> "Mode and pacing source applied";
            case "Đã xác minh mode sau khi khôi phục" -> "Verified display mode after restore";
            case "Đã gửi yêu cầu khôi phục; đang chờ Android xác minh mode" -> "Restore requested; waiting for Android to verify mode";
            case "Đã xác minh mode Qualcomm sau khi khôi phục" -> "Verified Qualcomm timing after restore";
            case "Đã yêu cầu khôi phục mode Qualcomm; đang chờ xác minh" -> "Qualcomm timing restore requested; waiting for verification";
            case "Chưa xác minh được mode cũ; High Refresh vẫn bật" -> "Could not verify previous mode; High Refresh remains on";
            case "Đang chờ xác minh khôi phục" -> "Waiting to verify restore";
            case "Đang có thay đổi màn hình hoặc quá trình khôi phục" -> "A display change or restore is in progress";
            case "Cần đúng một màn hình ngoài có dây đã xác minh" -> "Requires exactly one verified wired external display";
            case "Nguồn nhịp do bên khác điều khiển hoặc chưa xác minh được" -> "Pacing is controlled by another app or could not be verified";
            case "SurfaceFlinger đang bị phiên hoặc ứng dụng khác điều khiển nguồn nhịp" -> "SurfaceFlinger pacing is controlled by another session or app";
            case "Chưa xác minh phiên DeX hoặc đang đổi mode" -> "DeX session unverified or mode change in progress";
            case "Chưa đọc được timing màn hình ngoài" -> "Could not read external monitor timing";
            case "Chưa xác minh được panel điện thoại để tạo nhịp" -> "Could not verify phone panel for pacing";
            case "Thông số tần số không hợp lệ" -> "Invalid refresh rate setting";
            case "Màn hình ngoài không còn hỗ trợ mode đã chọn" -> "External display no longer supports the selected mode";
            case "Mode không còn khả dụng" -> "Display mode is no longer available";
            case "Không xác minh được mode màn hình ngoài" -> "Could not verify external display mode";
            case "Đang chờ xác nhận mode điện thoại" -> "Waiting for phone mode confirmation";
            case "Timing Qualcomm và SurfaceFlinger chưa khớp" -> "Qualcomm timing does not match SurfaceFlinger yet";
            case "Chưa kết nối Shizuku UserService" -> "Shizuku UserService not connected";
            case "Chưa đọc được tín hiệu màn hình ngoài" -> "Could not read external monitor signal";
            case "Chưa đọc được mode hiện tại của panel điện thoại" -> "Could not read current phone panel mode";
            case "Panel điện thoại chưa công bố mức Hz phù hợp" -> "Phone panel does not advertise a compatible refresh rate";
            case "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000; hãy bật trực tiếp trong Good Lock MultiStar" ->
                    "Legacy SettingsProvider is read-only under Shizuku UID 2000; enable it directly in Good Lock MultiStar";
            case "Firmware không có backend Samsung High Refresh khả dụng; hãy chọn trực tiếp Tần số nếu màn hình hỗ trợ" ->
                    "Firmware has no writable Samsung High Refresh backend; select Refresh rate directly if supported";
            case "Cần mode DeX chuẩn đã xác minh và SurfaceFlinger không bị ứng dụng khác điều khiển" ->
                    "Requires a verified standard DeX mode and idle SurfaceFlinger pacing";
            case "Cảnh báo: Màn hình điện thoại đang tắt; Phone Panel Pacing có thể giảm về 60 Hz." ->
                    "Warning: Phone screen is off; Phone Panel Pacing may drop to 60 Hz.";
            case "Áp lại cấu hình đã quá hạn. Đã yêu cầu khôi phục." ->
                    "Profile reapply timed out. Restore requested.";
            case "Đã trả mode điện thoại về Android" -> "Restored Android defaults for the phone display";
            case "Đã khôi phục cài đặt màn hình điện thoại" -> "Restored the previous phone display settings";
            case "Đã bật Samsung High Refresh và đồng bộ MultiStar" -> "Enabled Samsung High Refresh and synced MultiStar";
            case "Đã tắt Samsung High Refresh và đồng bộ MultiStar" -> "Disabled Samsung High Refresh and synced MultiStar";
            case "Đã bật Samsung High Refresh và lưu MultiStar (chưa đọc được runtime)" ->
                    "Enabled Samsung High Refresh and saved MultiStar (runtime unreadable)";
            case "Đã tắt Samsung High Refresh và lưu MultiStar (chưa đọc được runtime)" ->
                    "Disabled Samsung High Refresh and saved MultiStar (runtime unreadable)";
            case "Đã bật Samsung High Refresh runtime (chưa có repository MultiStar hợp lệ)" ->
                    "Enabled Samsung High Refresh runtime (no valid MultiStar repository)";
            case "Đã tắt Samsung High Refresh runtime (chưa có repository MultiStar hợp lệ)" ->
                    "Disabled Samsung High Refresh runtime (no valid MultiStar repository)";
            case "Đã gửi lệnh bật Samsung High Refresh (chưa xác minh được MultiStar và runtime)" ->
                    "Sent Samsung High Refresh enable command (MultiStar and runtime unverified)";
            case "Đã gửi lệnh tắt Samsung High Refresh (chưa xác minh được MultiStar và runtime)" ->
                    "Sent Samsung High Refresh disable command (MultiStar and runtime unverified)";
            case "Không thể cập nhật an toàn multistar_setting_json_repository" ->
                    "Could not safely update multistar_setting_json_repository";
            case "Không ghi được cấu hình MultiStar (Settings.Secure)" ->
                    "Could not write MultiStar setting (Settings.Secure)";
            case "MultiStar không xác nhận giá trị đã lưu sau khi cập nhật" ->
                    "MultiStar did not confirm the saved value after updating";
            case "Trạng thái runtime Samsung không khớp sau khi đổi công tắc; đã hoàn tác" ->
                    "Samsung runtime state did not match after toggling; rolled back";
            case "Trạng thái runtime Samsung không khớp sau khi đổi công tắc" ->
                    "Samsung runtime state did not match after toggling";
            case "Đã bật Samsung Resolution Unlock (runtime đã xác minh)" ->
                    "Samsung Resolution Unlock enabled (runtime verified)";
            case "Đã tắt Samsung Resolution Unlock (runtime đã xác minh)" ->
                    "Samsung Resolution Unlock disabled (runtime verified)";
            case "Đã gửi lệnh bật Samsung Resolution Unlock (chưa đọc được runtime)" ->
                    "Sent Samsung Resolution Unlock enable command (runtime unreadable)";
            case "Đã gửi lệnh tắt Samsung Resolution Unlock (chưa đọc được runtime)" ->
                    "Sent Samsung Resolution Unlock disable command (runtime unreadable)";
            case "Samsung Resolution Unlock đang bật sẵn. Bạn có thể chọn trực tiếp độ phân giải và tần số bên dưới." ->
                    "Samsung Resolution Unlock is already enabled. Select resolution and refresh rate directly below.";
            case "Samsung Resolution Unlock đã tắt" -> "Samsung Resolution Unlock is off";
            case "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000 trên firmware này" ->
                    "Legacy SettingsProvider is read-only under Shizuku UID 2000 on this firmware";
            case "Samsung Resolution Unlock API bị từ chối quyền trên firmware này" ->
                    "Samsung Resolution Unlock API permission denied on this firmware";
            case "Không thể tắt High Refresh: backend chỉ đọc hoặc bị từ chối quyền dưới Shizuku UID 2000" ->
                    "Cannot disable High Refresh: backend is read-only or denied under Shizuku UID 2000";
            case "Samsung Resolution Unlock API bị từ chối quyền trên firmware này; hãy bật trực tiếp trong Good Lock MultiStar" ->
                    "Samsung Resolution Unlock API permission denied on this firmware; enable it directly in Good Lock MultiStar";
            case "Firmware không có backend Samsung Resolution Unlock khả dụng" ->
                    "No Samsung Resolution Unlock backend is available on this firmware";
            case "Thiết bị không có Qualcomm HAL và firmware chưa cấp quyền DMS đổi mode" ->
                    "Qualcomm HAL is unavailable and DMS mode-control permission is not granted";
            case "Chưa đọc được mode DeX hiện tại để đảm bảo an toàn khôi phục" ->
                    "Could not read the current DeX mode for safe rollback";
            case "Không thể tắt High Refresh được bật từ bên ngoài: backend chỉ đọc hoặc bị từ chối quyền dưới Shizuku UID 2000" ->
                    "Cannot disable externally enabled High Refresh: backend is read-only or denied under Shizuku UID 2000";
            case "Mode xác nhận không hợp lệ" -> "Confirmed display mode is invalid";
            default -> translateParameterized(line);
        };
    }

    private static String translateParameterized(String line) {
        if (line.startsWith("Mode đang chạy · ")) {
            return "Active mode · " + line.substring("Mode đang chạy · ".length());
        }
        if (line.startsWith("SurfaceFlinger lấy nhịp từ màn hình ngoài · ")) {
            return "SurfaceFlinger pacing from external monitor · "
                    + line.substring("SurfaceFlinger lấy nhịp từ màn hình ngoài · ".length());
        }
        if (line.startsWith("Tín hiệu màn hình · ")) {
            return ("Display signal · " + line.substring("Tín hiệu màn hình · ".length()))
                    .replace(" · Panel ĐT · ", " · Phone panel · ");
        }
        if (line.startsWith("Đã đổi Scale DeX · ")) {
            return "Applied DeX Scale · " + line.substring("Đã đổi Scale DeX · ".length());
        }
        if (line.startsWith("Đã áp dụng Scale DeX · ")) {
            return ("Applied DeX Scale · " + line.substring("Đã áp dụng Scale DeX · ".length()))
                    .replace("Mặc định", "Default");
        }
        if (line.startsWith("Đã tắt High Refresh (được bật từ bên ngoài) qua ")) {
            return "Turned off external High Refresh via "
                    + line.substring("Đã tắt High Refresh (được bật từ bên ngoài) qua ".length());
        }
        if (line.startsWith("Đã gửi lệnh bật High Refresh (")) {
            return line.replace("Đã gửi lệnh bật High Refresh (", "Sent High Refresh enable command (")
                    .replace("). Khi màn hình kết nối lại, chọn độ phân giải và Hz để thử.",
                            "). Reconnect or choose resolution and refresh rate to test.");
        }
        if (line.startsWith("High Refresh đã được bật từ bên ngoài")) {
            return line.replace("High Refresh đã được bật từ bên ngoài", "High Refresh is already enabled externally")
                    .replace(". Bạn có thể chọn trực tiếp độ phân giải và tần số bên dưới.",
                            ". Select resolution and refresh rate directly below.");
        }
        if (line.startsWith("Màn hình ngoài đang chạy sẵn trên 60 Hz")) {
            return line.replace("Màn hình ngoài đang chạy sẵn trên 60 Hz", "External display is already running above 60 Hz")
                    .replace(". Có thể chọn trực tiếp tần số bên dưới mà không cần bật lại API Samsung.",
                            ". Select refresh rate directly below without toggling Samsung API.");
        }
        if (line.startsWith("Đã đổi mode và nguồn nhịp. Chọn Giữ thay đổi trong ")) {
            return line.replace("Đã đổi mode và nguồn nhịp. Chọn Giữ thay đổi trong ", "Mode and pacing switched. Select Keep changes within ")
                    .replace(" giây.", " seconds.");
        }
        if (line.startsWith("Đã xác minh Phone Panel Pacing (")) {
            return "Verified Phone Panel Pacing (" + line.substring("Đã xác minh Phone Panel Pacing (".length());
        }
        if (line.startsWith("Điện thoại · ")) {
            return "Phone · " + line.substring("Điện thoại · ".length());
        }
        if (line.startsWith("Không áp lại được mode điện thoại · ")) {
            return "Could not reapply phone mode · " + line.substring("Không áp lại được mode điện thoại · ".length());
        }
        if (line.startsWith("Không hoàn thành yêu cầu · ")) {
            return "Request failed · " + line.substring("Không hoàn thành yêu cầu · ".length());
        }
        if (line.startsWith("Tín hiệu màn hình ngoài (")) {
            return line.replace("Tín hiệu màn hình ngoài (", "External signal (")
                    .replace(") hoặc panel điện thoại không có mức Hz cao hơn 60 Hz",
                            ") and phone panel have no refresh rate above 60 Hz");
        }
        if (line.startsWith("Không có mode trung gian cùng độ phân giải hợp lệ cho ")) {
            return "No valid same-resolution intermediate mode for "
                    + line.substring("Không có mode trung gian cùng độ phân giải hợp lệ cho ".length());
        }
        if (line.startsWith("Chưa xác minh được tín hiệu trung gian ")) {
            return "Could not verify intermediate physical signal "
                    + line.substring("Chưa xác minh được tín hiệu trung gian ".length());
        }
        if (line.startsWith("Workspace chưa phục hồi ở mode trung gian ")) {
            return line.replace("Workspace chưa phục hồi ở mode trung gian ", "Workspace did not recover at intermediate mode ")
                    .replace("; đã khôi phục timing gốc ", "; restored original timing ")
                    .replace("; chưa xác minh lại timing gốc", "; original timing not yet re-verified");
        }
        if (line.startsWith("Workspace đã phục hồi ở ")) {
            return line.replace("Workspace đã phục hồi ở ", "Workspace recovered at ")
                    .replace(" nhưng chưa khôi phục được timing gốc ", " but failed to restore original timing ");
        }
        if (line.equals("Đã khôi phục timing gốc nhưng workspace DeX vẫn chưa ổn định")) {
            return "Original timing restored, but DeX workspace is still unhealthy";
        }
        if (line.equals("Đã phục hồi workspace và timing gốc nhưng chưa khôi phục nguồn nhịp ngoài")) {
            return "Workspace and original timing restored, but external pacing source could not be restored";
        }
        if (line.startsWith("Đã tự động phục hồi phiên DeX có dây (")) {
            return "Automatically recovered wired DeX session ("
                    + line.substring("Đã tự động phục hồi phiên DeX có dây (".length());
        }
        if (line.equals("Chưa xác minh lại timing sau khi phục hồi phiên DeX tự động")) {
            return "Could not re-verify physical timing after automatic DeX recovery";
        }
        if (line.startsWith("Đã tự động phục hồi phiên DeX có dây bằng timing hiện tại (")) {
            return "Automatically recovered wired DeX session using current timing ("
                    + line.substring("Đã tự động phục hồi phiên DeX có dây bằng timing hiện tại (".length());
        }
        if (line.startsWith("Đã phục hồi tín hiệu DeX nhưng chưa khôi phục nguồn nhịp: ")) {
            return "Recovered DeX signal but could not restore pacing source: "
                    + line.substring("Đã phục hồi tín hiệu DeX nhưng chưa khôi phục nguồn nhịp: ".length());
        }
        if (line.startsWith("Firmware không chấp nhận ") || line.startsWith("Firmware từ chối cấu hình Scale ")) {
            return line
                    .replace("Firmware từ chối cấu hình Scale ", "Firmware rejected Scale configuration ")
                    .replace("Firmware không chấp nhận kích thước ", "Firmware rejected size ")
                    .replace("Firmware không chấp nhận ", "Firmware rejected ")
                    .replace(" (thực tế: ", " (actual: ")
                    .replace("; đã khôi phục cấu hình trước đó", "; restored previous configuration")
                    .replace("; chưa xác minh được khôi phục", "; rollback could not be verified");
        }
        if (line.startsWith("Không thể tự động phục hồi phiên DeX · ")) {
            return "Automatic DeX recovery failed · "
                    + line.substring("Không thể tự động phục hồi phiên DeX · ".length());
        }
        if (line.startsWith("Chế độ này không dùng cho ")) {
            return "This mode is not available for " + line.substring("Chế độ này không dùng cho ".length());
        }
        return line;
    }
}
