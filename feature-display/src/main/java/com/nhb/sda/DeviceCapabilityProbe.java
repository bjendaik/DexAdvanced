package com.nhb.sda;

import android.os.Build;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runtime hardware, firmware, and display-API capability detector.
 * Evaluates actual binder/HAL/SurfaceFlinger capabilities without fixed device allowlists.
 */
final class DeviceCapabilityProbe {
    private DeviceCapabilityProbe() {}

    enum SupportLevel {
        FULL("FULL", "Hỗ trợ đầy đủ"),
        PARTIAL("PARTIAL", "Hỗ trợ một phần (tự chuyển phương thức tương thích)"),
        LIMITED("LIMITED", "Hỗ trợ giới hạn"),
        UNSUPPORTED("UNSUPPORTED", "Không hỗ trợ");

        final String code;
        final String label;

        SupportLevel(String code, String label) {
            this.code = code;
            this.label = label;
        }
    }

    enum SignalStrategy {
        NONE("Không khả dụng"),
        REQUEST_DISPLAY_MODES("DisplayManager.requestDisplayModes"),
        USER_PREFERRED_MODE("DisplayManager.setUserPreferredDisplayMode"),
        SURFACE_CONTROL_SPECS("SurfaceControl.setDesiredDisplayModeSpecs"),
        QUALCOMM_AIDL("Qualcomm IDisplayConfig AIDL"),
        QUALCOMM_HIDL("Qualcomm IDisplayConfig HIDL"),
        SAMSUNG_HIGH_REFRESH_ONLY("Samsung High Refresh API");

        final String label;

        SignalStrategy(String label) {
            this.label = label;
        }
    }

    enum PacingStrategy {
        NONE("Không khả dụng"),
        EXTERNAL_PACESETTER("Pacesetter màn hình ngoài (SurfaceFlinger)"),
        PHONE_DISPLAY_FALLBACK("Nhịp màn hình điện thoại (Fallback an toàn)");

        final String label;

        PacingStrategy(String label) {
            this.label = label;
        }
    }

    record DeviceIdentity(
            String manufacturer,
            String model,
            String device,
            String socModel,
            String hardware,
            String gpu,
            String androidRelease,
            int sdkInt,
            String oneUiVersion,
            String fingerprint
    ) {
        String shortSummary() {
            String oneUi = oneUiVersion.isEmpty() ? "N/A" : "One UI " + oneUiVersion;
            return manufacturer + " " + model + " (" + device + ") · SoC: " + socModel
                    + " · GPU: " + gpu + " · Android " + androidRelease + " (API " + sdkInt + ") · " + oneUi;
        }
    }

    record ProbeInput(
            DeviceIdentity identity,
            boolean samsungHighRefreshSupported,
            String samsungHighRefreshDetail,
            WiredDexController.Status dexStatus,
            SurfaceFlingerController.Ownership surfaceOwnership,
            boolean surfaceControlSpecsSupported,
            boolean externalPacesetterSupported,
            boolean phonePacingSupported,
            ExternalDisplayModeController.ProbeResult externalModeProbe,
            QualcommModeController.ProbeResult qualcommProbe
    ) {}

    record Report(
            DeviceIdentity identity,
            SupportLevel supportLevel,
            boolean samsungHighRefreshSupported,
            String samsungHighRefreshDetail,
            boolean wiredDexDual,
            SurfaceFlingerController.Ownership surfaceOwnership,
            boolean surfaceControlSpecsSupported,
            boolean externalPacesetterSupported,
            boolean phonePacingSupported,
            ExternalDisplayModeController.ProbeResult externalModeProbe,
            QualcommModeController.ProbeResult qualcommProbe,
            SignalStrategy signalStrategy,
            List<SignalStrategy> fallbackSignalChain,
            PacingStrategy pacingStrategy,
            boolean dexUnlockSupported,
            boolean externalSignalSupported,
            boolean appPacingSupported,
            String dexUnavailableReason,
            String signalUnavailableReason,
            String pacingUnavailableReason,
            String summaryText
    ) {
        void writeToBundle(Bundle out) {
            out.putString("supportLevel", supportLevel.code);
            out.putString("supportLevelLabel", supportLevel.label);
            out.putString("deviceSummary", identity.shortSummary());
            out.putString("socModel", identity.socModel());
            out.putString("gpuModel", identity.gpu());
            out.putString("androidRelease", identity.androidRelease() + " (API " + identity.sdkInt() + ")");
            out.putString("oneUiVersion", identity.oneUiVersion());
            out.putString("firmwareFingerprint", identity.fingerprint());

            out.putBoolean("capDexSupported", dexUnlockSupported);
            out.putBoolean("capSignalSupported", externalSignalSupported);
            out.putBoolean("capPacingSupported", appPacingSupported);
            out.putBoolean("capExternalPacesetter", externalPacesetterSupported);
            out.putBoolean("capPhonePacing", phonePacingSupported);
            out.putBoolean("capQualcommAidl", qualcommProbe.aidlAvailable());
            out.putBoolean("capQualcommHidl", qualcommProbe.hidlAvailable());
            out.putString("capQualcommTransport", qualcommProbe.activeTransport().name());
            out.putString("capQualcommVersion", qualcommProbe.hidlVersion());
            out.putString("capSfOwnership", surfaceOwnership.name());
            out.putBoolean("capSfFieldAbsent", surfaceOwnership == SurfaceFlingerController.Ownership.FIELD_ABSENT);
            out.putBoolean("capSurfaceControlSpecs", surfaceControlSpecsSupported);

            out.putString("signalStrategy", signalStrategy.name());
            out.putString("signalStrategyLabel", signalStrategy.label);
            out.putString("pacingStrategy", pacingStrategy.name());
            out.putString("pacingStrategyLabel", pacingStrategy.label);

            out.putString("dexUnavailableReason", dexUnavailableReason);
            out.putString("signalUnavailableReason", signalUnavailableReason);
            out.putString("pacingUnavailableReason", pacingUnavailableReason);
            out.putString("capabilityReport", summaryText);
        }
    }

    static Report runLive(
            DisplayDetectionManager displays,
            SurfaceFlingerController surface,
            ExternalDisplayModeController modeController,
            ExternalPacesetter.Codes pacingCodes,
            DisplayDetectionManager.Screen externalScreen
    ) {
        DeviceIdentity id = detectIdentity();
        boolean samsungOk = SamsungHighRefresh.available();
        String samsungDetail = SamsungHighRefresh.probe();
        WiredDexController.Status dexStatus = WiredDexController.status();
        SurfaceFlingerController.Ownership ownership = surface.ownership();
        boolean scSpecs = SurfaceFlingerController.surfaceControlModeSpecsSupported();
        boolean extPacesetter = pacingCodes != null;
        boolean phonePacing = probePhonePacing(displays);
        ExternalDisplayModeController.ProbeResult modeProbe = modeController.probe(externalScreen);
        QualcommModeController.ProbeResult qcomProbe = QualcommModeController.probe();

        return evaluate(new ProbeInput(
                id,
                samsungOk,
                samsungDetail,
                dexStatus,
                ownership,
                scSpecs,
                extPacesetter,
                phonePacing,
                modeProbe,
                qcomProbe
        ));
    }

    static Report evaluate(ProbeInput input) {
        boolean sfBlockedByOther = input.surfaceOwnership() == SurfaceFlingerController.Ownership.OWNED_BY_OTHER;

        boolean dexOk = input.samsungHighRefreshSupported() && !sfBlockedByOther;
        String dexReason = "";
        if (!input.samsungHighRefreshSupported()) {
            dexReason = input.samsungHighRefreshDetail() == null || input.samsungHighRefreshDetail().isEmpty()
                    ? "Firmware không cung cấp Samsung High Resolution API"
                    : input.samsungHighRefreshDetail();
        } else if (sfBlockedByOther) {
            dexReason = "SurfaceFlinger đang được điều khiển bởi tác vụ khác (forcedPacesetterDisplayId khác rỗng)";
        }

        List<SignalStrategy> chain = new ArrayList<>();
        if (!sfBlockedByOther) {
            if (input.externalModeProbe().requestDisplayModes()) chain.add(SignalStrategy.REQUEST_DISPLAY_MODES);
            if (input.externalModeProbe().userPreferredMode()) chain.add(SignalStrategy.USER_PREFERRED_MODE);
            if (input.externalModeProbe().surfaceControlSpecs()) chain.add(SignalStrategy.SURFACE_CONTROL_SPECS);
            if (input.qualcommProbe().aidlAvailable()) chain.add(SignalStrategy.QUALCOMM_AIDL);
            if (input.qualcommProbe().hidlAvailable()) chain.add(SignalStrategy.QUALCOMM_HIDL);
        }
        SignalStrategy primarySignal = chain.isEmpty()
                ? (dexOk ? SignalStrategy.SAMSUNG_HIGH_REFRESH_ONLY : SignalStrategy.NONE)
                : chain.get(0);
        boolean signalOk = !chain.isEmpty();
        String signalReason = "";
        if (!signalOk) {
            if (sfBlockedByOther) {
                signalReason = "SurfaceFlinger đang bị ứng dụng khác khóa pacesetter";
            } else if (!input.externalModeProbe().reason().isEmpty()) {
                signalReason = input.externalModeProbe().reason();
            } else {
                signalReason = "Thiết bị không có API DisplayManager, SurfaceControl hoặc Qualcomm HAL tương thích";
            }
        }

        PacingStrategy pacingStrategy;
        boolean pacingOk;
        String pacingReason = "";
        if (input.externalPacesetterSupported() && !sfBlockedByOther) {
            pacingStrategy = PacingStrategy.EXTERNAL_PACESETTER;
            pacingOk = true;
        } else if (input.phonePacingSupported()) {
            pacingStrategy = PacingStrategy.PHONE_DISPLAY_FALLBACK;
            pacingOk = true;
            if (!input.externalPacesetterSupported()) {
                pacingReason = "Không hỗ trợ pacesetter màn hình ngoài; đã tự chuyển sang nhịp màn hình điện thoại an toàn và có thể khôi phục";
            } else {
                pacingReason = "Pacesetter ngoài đang bận; tự chuyển sang nhịp màn hình điện thoại";
            }
        } else {
            pacingStrategy = PacingStrategy.NONE;
            pacingOk = false;
            pacingReason = "Không có API điều chỉnh nhịp vẽ khả dụng trên cả màn hình ngoài và màn hình điện thoại";
        }

        SupportLevel level;
        boolean fullSignalAndDex = dexOk && input.externalModeProbe().anyAvailable();
        if (fullSignalAndDex && input.externalPacesetterSupported()) {
            level = SupportLevel.FULL;
        } else if ((signalOk || dexOk) && (signalOk || pacingOk)) {
            level = SupportLevel.PARTIAL;
        } else if (dexOk || pacingOk) {
            level = SupportLevel.LIMITED;
        } else {
            level = SupportLevel.UNSUPPORTED;
        }

        StringBuilder summary = new StringBuilder();
        summary.append("Phân loại tương thích: ").append(level.code).append(" (").append(level.label).append(")\n");
        summary.append("Thiết bị: ").append(input.identity().shortSummary()).append('\n');
        summary.append("Samsung High Refresh API: ")
                .append(input.samsungHighRefreshSupported() ? "Khả dụng" : "Không khả dụng")
                .append(" (").append(input.samsungHighRefreshDetail()).append(")\n");
        summary.append("SurfaceFlinger pacesetter: ").append(formatOwnership(input.surfaceOwnership())).append('\n');
        summary.append("SurfaceControl DesiredDisplayModeSpecs: ")
                .append(input.surfaceControlSpecsSupported() ? "Khả dụng" : "Không khả dụng").append('\n');
        summary.append("DisplayManager API ngoài: ").append(input.externalModeProbe().summary()).append('\n');
        summary.append("Qualcomm HAL: ")
                .append("AIDL=").append(input.qualcommProbe().aidlAvailable() ? "Có" : "Không")
                .append(", HIDL=").append(input.qualcommProbe().hidlAvailable()
                        ? ("Có (" + input.qualcommProbe().hidlVersion() + ")") : "Không")
                .append('\n');
        summary.append("Điều khiển tín hiệu ngoài: ").append(primarySignal.label);
        if (!chain.isEmpty()) {
            summary.append(" [chuỗi dự phòng: ");
            for (int i = 0; i < chain.size(); i++) {
                if (i > 0) summary.append(" -> ");
                summary.append(chain.get(i).label);
            }
            summary.append(']');
        }
        summary.append('\n');
        summary.append("Điều chỉnh nhịp vẽ: ").append(pacingStrategy.label);
        if (!pacingReason.isEmpty()) summary.append(" (").append(pacingReason).append(')');

        return new Report(
                input.identity(),
                level,
                input.samsungHighRefreshSupported(),
                input.samsungHighRefreshDetail(),
                input.dexStatus().dual(),
                input.surfaceOwnership(),
                input.surfaceControlSpecsSupported(),
                input.externalPacesetterSupported(),
                input.phonePacingSupported(),
                input.externalModeProbe(),
                input.qualcommProbe(),
                primarySignal,
                chain,
                pacingStrategy,
                dexOk,
                signalOk,
                pacingOk,
                dexReason,
                signalReason,
                pacingReason,
                summary.toString()
        );
    }

    private static String formatOwnership(SurfaceFlingerController.Ownership ownership) {
        return switch (ownership) {
            case IDLE -> "IDLE (trống, sẵn sàng)";
            case FIELD_ABSENT -> "Không có trường forcedPacesetterDisplayId (firmware không công bố; không khóa mặc định)";
            case OWNED_BY_OTHER -> "Đang có forcedPacesetterDisplayId hoạt động";
            case UNREADABLE -> "Không đọc được dumpsys SurfaceFlingerScheduler";
        };
    }

    private static boolean probePhonePacing(DisplayDetectionManager displays) {
        try {
            DisplayDetectionManager.Screen info = null;
            for (var s : displays.list()) {
                if (s.id == android.view.Display.DEFAULT_DISPLAY
                        && s.type == DisplayDetectionManager.INTERNAL
                        && s.physical != null && !s.physical.isEmpty()) {
                    info = s;
                    break;
                }
            }
            if (info == null) return false;
            var policy = AppPacingController.read(info.physical);
            var modes = AppPacingController.panelModes(info.physical);
            return policy != null && !modes.isEmpty();
        } catch (Throwable e) {
            return false;
        }
    }

    static DeviceIdentity detectIdentity() {
        String soc = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()
                && !Build.UNKNOWN.equalsIgnoreCase(Build.SOC_MODEL)
                ? Build.SOC_MODEL
                : firstNonEmpty(prop("ro.soc.model"), prop("ro.hardware.chipname"), prop("ro.board.platform"), Build.HARDWARE);
        String gpu = "";
        try {
            Bundle metrics = DeviceMetrics.read();
            gpu = metrics.getString("gpu", "");
        } catch (Throwable ignored) {}
        String oneUi = semPlatformOneUi();
        if (oneUi.isEmpty()) oneUi = formatOneUiVersion(prop("ro.build.version.sep"));
        return new DeviceIdentity(
                safeStr(Build.MANUFACTURER),
                safeStr(Build.MODEL),
                safeStr(Build.DEVICE),
                safeStr(soc),
                safeStr(Build.HARDWARE),
                safeStr(gpu),
                safeStr(Build.VERSION.RELEASE),
                Build.VERSION.SDK_INT,
                oneUi,
                safeStr(Build.FINGERPRINT)
        );
    }

    private static String semPlatformOneUi() {
        try {
            int version = Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null);
            return formatOneUiVersion(Integer.toString(version));
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String formatOneUiVersion(String rawSep) {
        if (rawSep == null || rawSep.trim().isEmpty()) return "";
        try {
            int sep = Integer.parseInt(rawSep.trim());
            if (sep < 90000) return "";
            int base = sep - 90000;
            int major = base / 10000;
            int minor = (base % 10000) / 100;
            return String.format(Locale.ROOT, "%d.%d", major, minor);
        } catch (NumberFormatException ignored) {
            return "";
        }
    }

    private static String prop(String key) {
        try {
            Object val = HiddenApi.call(null, "android.os.SystemProperties", "get",
                    new Class<?>[]{String.class, String.class}, key, "");
            return val == null ? "" : val.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String firstNonEmpty(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isEmpty() && !"unknown".equalsIgnoreCase(c)) return c;
        }
        return "unknown";
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }
}
