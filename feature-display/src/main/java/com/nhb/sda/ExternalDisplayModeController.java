package com.nhb.sda;

import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.view.Display;

import java.util.ArrayList;
import java.util.List;

import static com.nhb.sda.DisplayDetectionManager.DMS;

final class ExternalDisplayModeController {
    enum Method {
        NONE,
        REQUEST_DISPLAY_MODES,
        USER_PREFERRED_MODE,
        SURFACE_CONTROL_SPECS
    }

    record ProbeResult(
            boolean requestDisplayModes,
            boolean userPreferredMode,
            boolean surfaceControlSpecs,
            Method preferredMethod,
            String reason
    ) {
        boolean anyAvailable() {
            return requestDisplayModes || userPreferredMode || surfaceControlSpecs;
        }

        String summary() {
            var parts = new ArrayList<String>();
            if (requestDisplayModes) parts.add("requestDisplayModes");
            if (userPreferredMode) parts.add("setUserPreferredDisplayMode");
            if (surfaceControlSpecs) parts.add("SurfaceControlSpecs");
            return parts.isEmpty() ? "Không có API mode ngoài khả dụng"
                    : "Khả dụng: " + String.join(", ", parts) + " (ưu tiên: " + preferredMethod.name() + ")";
        }
    }

    private final DisplayDetectionManager displays;
    private final SurfaceFlingerController surface;
    private final IBinder requestToken = new Binder();

    private Method activeMethod = Method.NONE;
    private int requestedDisplay = -1;
    private int userPreferredDisplay = -1;
    private Display.Mode previousUserPreferred;
    private String scPhysical = "";
    private AppPacingController.Policy scBackup;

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
        if (!hasDisplayManagerMethod("getUserPreferredDisplayMode", int.class)) return null;
        ModeSpec preferred = ModeSpec.of(get(id, "getUserPreferredDisplayMode"));
        return preferred != null && preferred.isDefaultSentinel() ? null : preferred;
    }

    ProbeResult probe(DisplayDetectionManager.Screen screen) {
        boolean hasReq = hasRequestDisplayModesMethod() && hasPermission("android.permission.RESTRICT_DISPLAY_MODES");
        boolean hasPrefMethod = hasDisplayManagerMethod("setUserPreferredDisplayMode", int.class, Display.Mode.class);
        boolean hasPref = hasPrefMethod && hasPermission("android.permission.MODIFY_USER_PREFERRED_DISPLAY_MODE");
        if (!hasPref && hasPrefMethod && screen != null && hasDisplayManagerMethod("clearUserPreferredDisplayMode", int.class)) {
            try {
                if (preferred(screen.id) == null) {
                    HiddenApi.call(manager(), DMS, "clearUserPreferredDisplayMode",
                            new Class<?>[]{int.class}, screen.id);
                    hasPref = true;
                }
            } catch (Throwable ignored) {
                hasPref = false;
            }
        }
        boolean hasSc = SurfaceFlingerController.surfaceControlModeSpecsSupported();
        if (screen != null && screen.wired() && !screen.physical.isEmpty()) {
            try {
                AppPacingController.read(screen.physical);
            } catch (Throwable e) {
                hasSc = false;
            }
        }
        Method best = hasReq ? Method.REQUEST_DISPLAY_MODES
                : (hasPref ? Method.USER_PREFERRED_MODE
                : (hasSc ? Method.SURFACE_CONTROL_SPECS : Method.NONE));
        String reason = "";
        if (best == Method.NONE) {
            reason = hasRequestDisplayModesMethod()
                    ? "Firmware không cấp quyền điều chỉnh mode màn hình ngoài cho Shizuku"
                    : "Firmware không cung cấp API điều chỉnh mode màn hình ngoài tương thích";
        }
        return new ProbeResult(hasReq, hasPref, hasSc, best, reason);
    }

    String unavailableReason() {
        return probe(null).reason();
    }

    Method activeMethod() {
        return activeMethod;
    }

    void preflight(DisplayDetectionManager.Screen screen, boolean managedSamsungSession) throws Exception {
        if (screen == null) throw new IllegalStateException("Chưa có màn hình ngoài");
        if (!screen.wired() && !WirelessDexController.canTarget(screen)) {
            throw new IllegalStateException("Không xác minh được màn hình đích");
        }
        if (screen.wired() && screen.physical.isEmpty()) {
            throw new IllegalStateException("Không xác minh được Physical Display ID");
        }
        if (!surface.idleForModeChange()) {
            throw new IllegalStateException("SurfaceFlinger đang bị ứng dụng khác chiếm quyền điều khiển");
        }
        ModeSpec existingPreferred = preferred(screen.id);
        if (existingPreferred != null) {
            throw new IllegalStateException("Đã có lựa chọn mode từ hệ thống hoặc ứng dụng khác");
        }
        if (hasDisplayManagerMethod("getSystemPreferredDisplayMode", int.class)) {
            Display.Mode system = get(screen.id, "getSystemPreferredDisplayMode");
            if (system != null && !DisplayDetectionManager.same(system, screen.active)) {
                throw new IllegalStateException("Mode mặc định không khớp mode hiện tại; không thể bảo đảm rollback");
            }
        }
        if (!verified(screen, ModeSpec.of(screen.active))) {
            throw new IllegalStateException("Không đối chiếu được active mode với SurfaceFlinger");
        }
        ProbeResult result = probe(screen);
        if (!result.anyAvailable()) {
            throw new IllegalStateException(result.reason().isEmpty()
                    ? "Thiết bị không hỗ trợ API chuyển mode màn hình ngoài" : result.reason());
        }
    }

    List<Method> availableMethods(DisplayDetectionManager.Screen screen) {
        ProbeResult available = probe(screen);
        List<Method> chain = new ArrayList<>();
        if (available.requestDisplayModes()) chain.add(Method.REQUEST_DISPLAY_MODES);
        if (available.userPreferredMode()) chain.add(Method.USER_PREFERRED_MODE);
        if (available.surfaceControlSpecs() && screen != null && screen.wired() && !screen.physical.isEmpty()) {
            chain.add(Method.SURFACE_CONTROL_SPECS);
        }
        return chain;
    }

    void setWithMethod(int id, String identity, ModeSpec desired, Method method) throws Exception {
        if (desired == null || method == Method.NONE) {
            clear();
            return;
        }
        DisplayDetectionManager.Screen screen = displays.external(id, identity);
        if (screen == null) throw new IllegalStateException("Màn hình đích đã thay đổi");
        Display.Mode mode = screen.match(desired);
        if (mode == null) throw new IllegalStateException("Mode không còn được hỗ trợ");
        switch (method) {
            case REQUEST_DISPLAY_MODES -> applyRequestDisplayModes(id, mode);
            case USER_PREFERRED_MODE -> applyUserPreferredMode(screen, mode);
            case SURFACE_CONTROL_SPECS -> applySurfaceControlSpecs(screen, desired);
            default -> throw new IllegalStateException("Phương thức không hợp lệ: " + method);
        }
    }

    Method set(int id, String identity, ModeSpec desired) throws Exception {
        if (desired == null) {
            clear();
            return Method.NONE;
        }
        DisplayDetectionManager.Screen screen = displays.external(id, identity);
        if (screen == null) throw new IllegalStateException("Màn hình đích đã thay đổi");
        Display.Mode mode = screen.match(desired);
        if (mode == null) throw new IllegalStateException("Mode không còn được hỗ trợ");

        List<Method> chain = availableMethods(screen);
        List<String> errors = new ArrayList<>();
        for (Method candidate : chain) {
            try {
                setWithMethod(id, identity, desired, candidate);
                return candidate;
            } catch (Exception e) {
                errors.add(candidate.name() + ": " + e.getMessage());
            }
        }
        throw new IllegalStateException(errors.isEmpty()
                ? "Không có phương thức điều khiển tín hiệu màn hình ngoài khả dụng"
                : String.join(" | ", errors));
    }

    private void applyRequestDisplayModes(int id, Display.Mode mode) throws Exception {
        if (activeMethod != Method.NONE && (activeMethod != Method.REQUEST_DISPLAY_MODES || requestedDisplay != id)) {
            clear();
        }
        requestedDisplay = id;
        activeMethod = Method.REQUEST_DISPLAY_MODES;
        try {
            request(id, new int[]{mode.getModeId()});
        } catch (Exception e) {
            requestedDisplay = -1;
            activeMethod = Method.NONE;
            throw e;
        }
    }

    private void applyUserPreferredMode(DisplayDetectionManager.Screen screen, Display.Mode mode) throws Exception {
        if (activeMethod != Method.NONE && (activeMethod != Method.USER_PREFERRED_MODE || userPreferredDisplay != screen.id)) {
            clear();
        }
        Display.Mode saved = hasDisplayManagerMethod("getUserPreferredDisplayMode", int.class)
                ? get(screen.id, "getUserPreferredDisplayMode") : null;
        if (userPreferredDisplay != screen.id) {
            previousUserPreferred = (saved != null && ModeSpec.of(saved) != null && !ModeSpec.of(saved).isDefaultSentinel())
                    ? saved : null;
        }
        userPreferredDisplay = screen.id;
        activeMethod = Method.USER_PREFERRED_MODE;
        try {
            HiddenApi.call(manager(), DMS, "setUserPreferredDisplayMode",
                    new Class<?>[]{int.class, Display.Mode.class}, screen.id, mode);
        } catch (Exception e) {
            userPreferredDisplay = -1;
            previousUserPreferred = null;
            activeMethod = Method.NONE;
            throw e;
        }
    }

    private void applySurfaceControlSpecs(DisplayDetectionManager.Screen screen, ModeSpec desired) throws Exception {
        if (activeMethod != Method.NONE && (activeMethod != Method.SURFACE_CONTROL_SPECS || !screen.physical.equals(scPhysical))) {
            clear();
        }
        AppPacingController.Policy before = AppPacingController.read(screen.physical);
        List<AppPacingController.PanelMode> panelModes = AppPacingController.panelModes(screen.physical);
        AppPacingController.PanelMode target = null;
        for (var candidate : panelModes) {
            if (desired.near(candidate.timing())) {
                target = candidate;
                break;
            }
        }
        if (target == null) {
            throw new IllegalStateException("SurfaceControl không tìm thấy timing khớp " + desired.encode());
        }
        if (scPhysical.isEmpty()) {
            scBackup = before;
            scPhysical = screen.physical;
        }
        activeMethod = Method.SURFACE_CONTROL_SPECS;
        try {
            AppPacingController.write(screen.physical, AppPacingController.forPanelMode(target));
        } catch (Exception e) {
            scBackup = null;
            scPhysical = "";
            activeMethod = Method.NONE;
            throw e;
        }
    }

    void clear() throws Exception {
        Exception firstError = null;
        if (requestedDisplay != -1) {
            int id = requestedDisplay;
            requestedDisplay = -1;
            try { request(id, null); } catch (Exception e) { firstError = e; }
        }
        if (userPreferredDisplay != -1) {
            int id = userPreferredDisplay;
            Display.Mode restore = previousUserPreferred;
            userPreferredDisplay = -1;
            previousUserPreferred = null;
            try {
                if (restore != null) {
                    HiddenApi.call(manager(), DMS, "setUserPreferredDisplayMode",
                            new Class<?>[]{int.class, Display.Mode.class}, id, restore);
                } else if (hasDisplayManagerMethod("clearUserPreferredDisplayMode", int.class)) {
                    HiddenApi.call(manager(), DMS, "clearUserPreferredDisplayMode",
                            new Class<?>[]{int.class}, id);
                } else if (hasDisplayManagerMethod("setUserPreferredDisplayMode", int.class, Display.Mode.class)) {
                    HiddenApi.call(manager(), DMS, "setUserPreferredDisplayMode",
                            new Class<?>[]{int.class, Display.Mode.class}, id, null);
                }
            } catch (Exception e) {
                if (firstError == null) firstError = e;
            }
        }
        if (!scPhysical.isEmpty() && scBackup != null) {
            String phys = scPhysical;
            AppPacingController.Policy policy = scBackup;
            scPhysical = "";
            scBackup = null;
            try { AppPacingController.write(phys, policy); } catch (Exception e) { if (firstError == null) firstError = e; }
        }
        activeMethod = Method.NONE;
        if (firstError != null) throw firstError;
    }

    private void request(int id, int[] modes) throws Exception {
        HiddenApi.call(manager(), DMS, "requestDisplayModes",
                new Class<?>[]{IBinder.class, int.class, int[].class}, requestToken, id, modes);
    }

    private static boolean hasRequestDisplayModesMethod() {
        return hasDisplayManagerMethod("requestDisplayModes", IBinder.class, int.class, int[].class);
    }

    private static boolean hasDisplayManagerMethod(String name, Class<?>... params) {
        try {
            Class.forName(DMS).getMethod(name, params);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private static boolean hasPermission(String permission) {
        try {
            String type = "android.content.pm.IPackageManager";
            Object packages = HiddenApi.service("package", type);
            int granted = (int) HiddenApi.call(packages, type, "checkUidPermission",
                    new Class<?>[]{String.class, int.class}, permission, Process.myUid());
            return granted == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    boolean verified(DisplayDetectionManager.Screen screen, ModeSpec expected) {
        if (expected == null || !expected.near(ModeSpec.of(screen.active))) return false;
        return !screen.wired() || expected.near(surface.activeMode(screen.physical));
    }
}
