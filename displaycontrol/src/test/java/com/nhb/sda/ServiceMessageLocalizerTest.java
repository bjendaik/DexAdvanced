package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class ServiceMessageLocalizerTest {
    @Test public void translatesCommonDisplayServiceMessagesToEnglish() {
        assertEquals("Active mode · 2560 × 1440 · 120 Hz",
                ServiceMessageLocalizer.toEnglish("Mode đang chạy · 2560 × 1440 · 120 Hz"));
        assertEquals("SurfaceFlinger pacing from external monitor · 120 Hz",
                ServiceMessageLocalizer.toEnglish("SurfaceFlinger lấy nhịp từ màn hình ngoài · 120 Hz"));
        assertEquals("Display signal · 2560 × 1600 · 120 Hz · Phone panel · 120 Hz\n"
                        + "Warning: Phone screen is off; Phone Panel Pacing may drop to 60 Hz.",
                ServiceMessageLocalizer.toEnglish("Tín hiệu màn hình · 2560 × 1600 · 120 Hz · Panel ĐT · 120 Hz\n"
                        + "Cảnh báo: Màn hình điện thoại đang tắt; Phone Panel Pacing có thể giảm về 60 Hz."));
        assertEquals("Sent High Refresh enable command (SAMSUNG_BINDER). Reconnect or choose resolution and refresh rate to test.",
                ServiceMessageLocalizer.toEnglish("Đã gửi lệnh bật High Refresh (SAMSUNG_BINDER). Khi màn hình kết nối lại, chọn độ phân giải và Hz để thử."));
        assertEquals("Samsung High Refresh turned off",
                ServiceMessageLocalizer.toEnglish("Đã tắt Samsung High Refresh"));
        assertEquals("Applied DeX Scale · 1920 × 1080 · 213 DPI",
                ServiceMessageLocalizer.toEnglish("Đã đổi Scale DeX · 1920 × 1080 · 213 DPI"));
        assertEquals("Switched to Standard mode (Samsung default)",
                ServiceMessageLocalizer.toEnglish("Đã chuyển về chế độ Standard mặc định Samsung"));
        assertEquals("Adaptive enabled · Max 144 Hz (drops to 60 Hz after 3s idle)",
                ServiceMessageLocalizer.toEnglish("Adaptive đã bật · Tối đa 144 Hz (nghỉ 3 giây về 60 Hz)"));
        assertEquals("Custom applied 144 Hz (External Monitor)",
                ServiceMessageLocalizer.toEnglish("Custom đã áp dụng 144 Hz (External Monitor)"));
    }
}
