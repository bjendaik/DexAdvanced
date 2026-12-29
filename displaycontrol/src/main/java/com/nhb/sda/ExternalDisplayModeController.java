package com.nhb.sda;

import android.view.Display;
import android.os.Binder;
import android.os.IBinder;
import static com.nhb.sda.DisplayDetectionManager.DMS;

final class ExternalDisplayModeController {
    private final DisplayDetectionManager displays;
    private final SurfaceFlingerController surface;
    private final IBinder requestToken = new Binder();
    private int requestedDisplay = -1;

    ExternalDisplayModeController(DisplayDetectionManager displays, SurfaceFlingerController surface) {
        this.displays = displays;
        this.surface = surface;
    }

    private Object manager() throws Exception {
        return HiddenApi.service("display", DMS);
    }

    private Display.Mode get(int id, String method) throws Exception {
        return (Display.Mode) HiddenApi.call(manager(), DMS, method, new Class<?>[]{int.class}, id);
    }

    ModeSpec preferred(int id) throws Exception {
        ModeSpec preferred = ModeSpec.of(get(id, "getUserPreferredDisplayMode"));
        return preferred != null && preferred.isDefaultSentinel() ? null : preferred;
    }

    String unavailableReason() {
        try {
            Class.forName(DMS).getMethod("requestDisplayModes", IBinder.class, int.class, int[].class);
        } catch (ReflectiveOperationException e) {
            return "Firmware không cung cấp API mode tạm thời theo Display ID";
        }
        try {
            String type = "android.content.pm.IPackageManager";
            Object packages = HiddenApi.service("package", type);
            int granted = (int) HiddenApi.call(packages, type, "checkUidPermission",
                    new Class<?>[]{String.class, int.class}, "android.permission.RESTRICT_DISPLAY_MODES",
                    android.os.Process.myUid());
            if (granted != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return "Firmware không cấp RESTRICT_DISPLAY_MODES cho Shizuku qua ADB";
            }
        } catch (Exception ignored) {
            // A no-op probe in preflight is the definitive check.
        }
        return "";
    }

    void preflight(DisplayDetectionManager.Screen screen, boolean managedSamsungSession) throws Exception {
        if (!managedSamsungSession && !WiredDexController.desktopActive()) throw new IllegalStateException("Chưa xác minh Samsung DeX ở chế độ hai màn hình");
        if (!screen.wired() && !WirelessDexController.canTarget(screen)) {
            throw new IllegalStateException("Không xác minh được màn hình đích");
        }
        if (screen.wired() && screen.physical.isEmpty()) {
            throw new IllegalStateException("Không xác minh được Physical Display ID");
        }
        if (!surface.idleForModeChange()) throw new IllegalStateException("Không xác minh được quyền quản lý SurfaceFlinger");
        if (preferred(screen.id) != null) throw new IllegalStateException("Đã có lựa chọn mode từ hệ thống hoặc ứng dụng khác");
        Display.Mode system = get(screen.id, "getSystemPreferredDisplayMode");
        if (!DisplayDetectionManager.same(system, screen.active)) {
            throw new IllegalStateException("Mode mặc định không khớp mode hiện tại; không thể bảo đảm rollback");
        }
        if (!verified(screen, ModeSpec.of(screen.active))) {
            throw new IllegalStateException("Không đối chiếu được active mode với SurfaceFlinger");
        }
        // Removing an unused token tests support and permission without changing stored settings.
        try { request(screen.id, null); }
        catch (ReflectiveOperationException | SecurityException e) {
            throw new IllegalStateException("Firmware không cấp API yêu cầu mode tạm thời theo màn hình cho Shizuku", e);
        }
    }

    void set(int id, String identity, ModeSpec desired) throws Exception {
        DisplayDetectionManager.Screen screen = displays.external(id, identity);
        if (screen == null) throw new IllegalStateException("Màn hình đích đã thay đổi");
        Display.Mode mode = screen.match(desired);
        if (desired != null && mode == null) throw new IllegalStateException("Mode không còn được hỗ trợ");
        if (mode == null) {
            clear();
        } else {
            if (requestedDisplay >= 0 && requestedDisplay != id) clear();
            requestedDisplay = id;
            request(id, new int[]{mode.getModeId()});
        }
    }

    void clear() throws Exception {
        if (requestedDisplay == -1) return;
        request(requestedDisplay, null);
        requestedDisplay = -1;
    }

    private void request(int id, int[] modes) throws Exception {
        HiddenApi.call(manager(), DMS, "requestDisplayModes",
                new Class<?>[]{IBinder.class, int.class, int[].class}, requestToken, id, modes);
    }

    enum VerifyStatus { VERIFIED, VERIFIED_WITH_METADATA_MISMATCH, MISMATCH, UNREADABLE }

    record ModeVerification(VerifyStatus status, boolean physicalMatch, boolean sfMatch,
                            boolean androidMatch, boolean pacingMatch, String reason) {
        boolean ok() {
            return status == VerifyStatus.VERIFIED || status == VerifyStatus.VERIFIED_WITH_METADATA_MISMATCH;
        }
    }

    static ModeVerification verifyQualcomm(ModeSpec expected, boolean wiredExternal, String physicalId,
                                           boolean qualcommConnected, ModeSpec qualcommTiming,
                                           ModeSpec sfTiming, ModeSpec androidTiming,
                                           boolean requireExternalPacing, String pacingSourcePhysical,
                                           String pacingForcedPhysical) {
        if (expected == null || !expected.isValid() || !wiredExternal
                || physicalId == null || physicalId.isEmpty()) {
            return new ModeVerification(VerifyStatus.UNREADABLE, false, false, false, false,
                    "Missing display identity or physical ID");
        }
        if (!qualcommConnected || qualcommTiming == null || sfTiming == null) {
            return new ModeVerification(VerifyStatus.UNREADABLE, false, false,
                    expected.near(androidTiming), false,
                    "Qualcomm or SurfaceFlinger timing unreadable");
        }
        boolean physicalMatch = expected.near(qualcommTiming);
        boolean sfMatch = expected.near(sfTiming);
        boolean androidMatch = expected.near(androidTiming);
        boolean pacingMatch = !requireExternalPacing
                || (physicalId.equals(pacingForcedPhysical) && physicalId.equals(pacingSourcePhysical));
        if (!physicalMatch) {
            return new ModeVerification(VerifyStatus.MISMATCH, false, sfMatch, androidMatch, pacingMatch,
                    "Qualcomm timing mismatch");
        }
        if (!sfMatch) {
            return new ModeVerification(VerifyStatus.MISMATCH, true, false, androidMatch, pacingMatch,
                    "SurfaceFlinger timing mismatch");
        }
        if (!pacingMatch) {
            return new ModeVerification(VerifyStatus.MISMATCH, true, true, androidMatch, false,
                    "External pacesetter mismatch");
        }
        if (!androidMatch) {
            return new ModeVerification(VerifyStatus.VERIFIED_WITH_METADATA_MISMATCH,
                    true, true, false, true, "Android DisplayManager metadata differs");
        }
        return new ModeVerification(VerifyStatus.VERIFIED, true, true, true, true, "");
    }

    boolean verified(DisplayDetectionManager.Screen screen, ModeSpec expected) {
        if (expected == null || !expected.near(ModeSpec.of(screen.active))) return false;
        return !screen.wired() || expected.near(surface.activeMode(screen.physical));
    }
}
