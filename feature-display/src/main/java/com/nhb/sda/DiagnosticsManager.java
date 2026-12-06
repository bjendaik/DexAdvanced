package com.nhb.sda;

import android.content.Context;
import android.os.Bundle;
import android.os.Build;
import java.util.ArrayDeque;

final class DiagnosticsManager {
    private final Context context;
    private final ArrayDeque<String> events = new ArrayDeque<>();

    DiagnosticsManager(Context context) { this.context = context; }

    synchronized void log(String line) {
        if (line == null || line.trim().isEmpty()) return;
        if (events.size() == 30) events.removeFirst();
        events.addLast(android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()) + " · " + line);
    }

    synchronized java.util.List<String> recentEvents() { return java.util.List.copyOf(events); }

    synchronized String report(Bundle state) {
        var app = DexApplication.from(context);
        StringBuilder out = new StringBuilder(context.getString(R.string.display_feature_name) + " · Chẩn đoán\n")
                .append("Android ").append(Build.VERSION.RELEASE).append(" · SDK ").append(Build.VERSION.SDK_INT)
                .append("\nModel ").append(Build.MODEL).append(" · SoC ").append(state.getString("socModel", Build.SOC_MODEL))
                .append("\nGPU ").append(state.getString("gpuModel", state.getString("gpu", "—")))
                .append("\nOne UI ").append(oneUi())
                .append("\nPhân loại tương thích ").append(state.getString("supportLevel", "—"))
                .append(" · ").append(state.getString("supportLevelLabel", "Chưa kiểm tra"))
                .append("\nChiến lược tín hiệu ngoài ").append(state.getString("signalStrategyLabel", "—"))
                .append("\nChiến lược nhịp vẽ ").append(state.getString("pacingStrategyLabel", "—"))
                .append("\nShizuku ").append(app.shizuku.label()).append("\nUID dịch vụ ")
                .append(state.getInt("uid", -1)).append("\nDeX hai màn hình ").append(state.getString("dexStatus", "Chưa có dữ liệu UserService"))
                .append("\nChế độ Hz điện thoại ").append(state.getString("phoneConfiguredShell", "").isEmpty()
                        ? PhoneRefreshController.configured(context) : state.getString("phoneConfiguredShell"))
                .append("\n").append(state.getString("message", ""))
                .append("\n").append(state.getString("modeUnavailable", "")).append("\n");
        for (Bundle screen : RefreshRateMonitor.screens(state)) {
            var active = RefreshRateMonitor.active(screen);
            var appDisplay = RefreshRateMonitor.display(context, screen.getInt("id"));
            String dexConfiguration = WiredDexController.displayConfiguration(context, screen.getInt("id"));
            out.append("\n").append(screen.getString("name")).append(" · ").append(screen.getString("transport"))
                    .append("\nDisplay ID ").append(screen.getInt("id")).append(" · Physical Display ID ")
                    .append(screen.getString("physical", "").isEmpty() ? "không có" : screen.getString("physical"))
                    .append(screen.getString("physicalSource", "").isEmpty() ? "" : " · " + screen.getString("physicalSource"))
                    .append(dexConfiguration.isEmpty() ? "" : "\nSamsung Configuration.dexMode · " + dexConfiguration)
                    .append("\nLogic ").append(screen.getInt("width")).append(" × ").append(screen.getInt("height"))
                    .append("\nDisplay.getRefreshRate · tiến trình Shizuku ")
                    .append(RefreshRateMonitor.hz(screen.getFloat("reported"))).append(" Hz")
                    .append("\nDisplay.getRefreshRate · tiến trình ứng dụng ")
                    .append(RefreshRateMonitor.hz(RefreshRateMonitor.reported(appDisplay))).append(" Hz")
                    .append("\nDisplayInfo.refreshRateOverride · ").append(rateField(screen, "overrideHz"))
                    .append("\nDisplayInfo.renderFrameRate · ").append(rateField(screen, "renderHz"))
                    .append("\nConfigured · ").append(screen.getString("preference", "—"))
                    .append("\nActive Display.Mode · ").append(RefreshRateMonitor.resolution(active))
                    .append(active == null ? "" : " @ " + active.getRefreshRate() + " Hz")
                    .append("\nTiming đang chạy · Qualcomm IDisplayConfig · ")
                    .append(screen.getString("composerTiming", "Không đọc được"))
                    .append("\nSurfaceControl · ").append(screen.getString("sfMode", "—"))
                    .append("\nDDC/CI / Độ sáng · ").append(screen.getString("ddc", "—"))
                    .append("\nSupported modes");
            for (var mode : RefreshRateMonitor.modes(screen)) {
                out.append("\n  #").append(mode.getModeId()).append(" · ").append(ModeSpec.of(mode).encode());
            }
            if (active != null && RefreshRateMonitor.external(screen)) {
                float highest = active.getRefreshRate();
                for (var mode : RefreshRateMonitor.modes(screen)) {
                    if (mode.getPhysicalWidth() == active.getPhysicalWidth()
                            && mode.getPhysicalHeight() == active.getPhysicalHeight()) {
                        highest = Math.max(highest, mode.getRefreshRate());
                    }
                }
                out.append("\nHz tối đa hệ thống công bố ở độ phân giải hiện tại · ")
                        .append(RefreshRateMonitor.hz(highest)).append(" Hz");
            }
            out.append("\n");
        }
        out.append("\nSurfaceFlinger Scheduler / Pacesetter\n")
                .append(state.getString("scheduler", "").isEmpty() ? "Không đọc được\n" : state.getString("scheduler"))
                .append("\n").append(state.getString("paceApi", "")).append("\n").append(state.getString("samsungApi", ""));
        String capReport = state.getString("capabilityReport", "");
        if (!capReport.isEmpty()) {
            out.append("\n\nNhận diện thiết bị & API thực tế\n").append(capReport);
        }
        out.append("\n\nNhật ký phiên\n");
        for (String event : events) out.append(event).append("\n");
        return out.toString();
    }

    private static String rateField(Bundle screen, String key) {
        float rate = screen.getFloat(key, Float.NaN);
        if (!Float.isFinite(rate)) return "Không đọc được";
        return rate > 0 ? RefreshRateMonitor.hz(rate) + " Hz" : "0 · trường không áp dụng";
    }

    private static String oneUi() {
        try {
            int version = Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null) - 90000;
            return version > 0 ? version / 10000 + "." + version / 100 % 100 : "Không đọc được";
        } catch (Exception ignored) { return "Không đọc được"; }
    }
}
