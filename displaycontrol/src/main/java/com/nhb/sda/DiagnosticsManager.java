package com.nhb.sda;

import android.content.Context;
import android.os.Bundle;
import android.os.Build;
import java.util.ArrayDeque;

final class DiagnosticsManager {
    private final Context context;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private DisplayModule.Operation lastFailedOperation;

    DiagnosticsManager(Context context) { this.context = context; }

    synchronized void log(String line) {
        if (line == null || line.trim().isEmpty()) return;
        if (events.size() == 30) events.removeFirst();
        events.addLast(android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()) + " · " + line);
    }

    synchronized java.util.List<String> recentEvents() { return java.util.List.copyOf(events); }

    synchronized void recordResult(DisplayModule.Operation operation, Bundle result) {
        log(result.getString("message"));
        if (result.containsKey("ok")) lastFailedOperation = result.getBoolean("ok") ? null : operation;
    }

    synchronized DisplayModule.Operation lastFailedOperation() { return lastFailedOperation; }

    synchronized String report(Bundle state) {
        var app = DexApplication.from(context);
        StringBuilder out = new StringBuilder(context.getString(R.string.display_feature_name) + " · Chẩn đoán\n")
                .append("Android ").append(Build.VERSION.RELEASE).append(" · SDK ").append(Build.VERSION.SDK_INT)
                .append("\nModel ").append(Build.MODEL).append("\nOne UI ").append(oneUi())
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
        out.append("\nHigh Refresh Hệ thống\n")
                .append("High Refresh System State · ").append(state.getString("highRefreshSystemState", "UNKNOWN"))
                .append("\nHigh Refresh Ownership · ").append(state.getString("highRefreshOwnership", "UNKNOWN"))
                .append("\nMultiStar Action Source · ").append(state.getString("multiStarActionSource", "NONE"))
                .append(" (seq=").append(state.getLong("multiStarEventSeq", 0L))
                .append(", needsVerification=").append(state.getBoolean("highRefreshNeedsVerification")).append(")")
                .append("\nBackend đang sử dụng · ").append(state.getString("highRefreshBackend", "UNKNOWN"))
                .append(" (").append(state.getString("highRefreshCapability", "UNKNOWN")).append(")")
                .append("\nhigh_resolutions_for_external · ").append(state.getString("highResForExternalValue", "UNKNOWN"))
                .append("\nKết quả getter Samsung · ").append(state.getString("samsungGetterResult", "UNKNOWN"))
                .append("\nSamsung Session · ").append(state.getString("samsungSessionSummary",
                        state.getBoolean("samsungSession") ? "ON" : "NONE"))
                .append("\nDisplayPort State · ").append(valueOrDash(state.getString("displayPortState", "")))
                .append("\nCapability · ").append(state.getString("capability", "UNKNOWN"))
                .append("\nPacesetter Source · ").append(state.getString("pacesetterSource",
                        state.getString("pacingSource", "NONE")))
                .append("\nPacesetter Ownership · ").append(state.getString("pacingOwnership", "NONE"))
                .append(" (forced=").append(valueOrDash(state.getString("pacingForcedId", "")))
                .append(", active=").append(valueOrDash(state.getString("pacingActiveSourceId", ""))).append(")")
                .append("\nNguyên nhân không thể xác minh trạng thái · ")
                .append(valueOrDash(state.getString("highRefreshUnverifiedReason", "")))
                .append("\n\nAutomatic DeX Session Recovery\n")
                .append("Incident ID · ").append(valueOrDash(state.getString("workspaceRecoveryIncidentId", "")))
                .append("\nRecovery Stage · ").append(state.getString("workspaceRecoveryState", "IDLE"))
                .append("\nWorkspace Fault Reason · ").append(valueOrDash(state.getString("workspaceRecoveryFaultReason", "")))
                .append("\nOriginal Physical Mode · ").append(valueOrDash(state.getString("workspaceRecoveryOriginalMode", "")))
                .append("\nIntermediate Physical Mode · ").append(valueOrDash(state.getString("workspaceRecoveryIntermediateMode", "")))
                .append("\nCurrent Physical Mode · ").append(valueOrDash(state.getString("workspaceRecoveryCurrentMode", "")))
                .append("\nRecovery Attempt Count · ").append(state.getInt("workspaceRecoveryCount", 0))
                .append("\nWorkspace Recovered · ").append(state.getBoolean("workspaceRecoveryWorkspaceRecovered"))
                .append("\nApplication Tasks Recovered · ").append(state.getBoolean("workspaceRecoveryAppTasksRecovered"))
                .append(" (").append(state.getString("workspaceRecoveryAppStatus", "UNVERIFIED"))
                .append(" ").append(state.getInt("workspaceRecoveryRecoveredApps", 0))
                .append("/").append(state.getInt("workspaceRecoveryBaselineApps", 0)).append(")")
                .append("\nOriginal Mode Restored · ").append(state.getBoolean("workspaceRecoveryOriginalRestored"))
                .append("\nPacesetter Restored · ").append(state.getBoolean("workspaceRecoveryPacesetterRestored"))
                .append("\nCooldown Remaining · ").append(state.getLong("workspaceRecoveryCooldownRemainingMs", 0L)).append(" ms")
                .append("\nStatus Detail · ").append(valueOrDash(state.getString("workspaceRecoveryReason", "")))
                .append("\nFailure Reason · ").append(valueOrDash(state.getString("workspaceRecoveryFailureReason", "")))
                .append("\n\nSurfaceFlinger Scheduler / Pacesetter\n")
                .append(state.getString("scheduler", "").isEmpty() ? "Không đọc được\n" : state.getString("scheduler"))
                .append("\n").append(state.getString("paceApi", "")).append("\n").append(state.getString("samsungApi", ""))
                .append("\n\nNhật ký phiên\n");
        for (String event : events) out.append(event).append("\n");
        return out.toString();
    }

    private static String valueOrDash(String value) {
        return value == null || value.trim().isEmpty() ? "—" : value;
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
