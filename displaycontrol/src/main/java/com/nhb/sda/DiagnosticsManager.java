package com.nhb.sda;

import android.content.Context;
import android.os.Bundle;
import android.os.Build;
import java.util.ArrayDeque;

final class DiagnosticsManager {
    private final Context context;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private DisplayModule.Operation lastFailedOperation;
    private double lastMeasuredFps = Double.NaN;
    private int lastFpsDisplayId = -1;
    private String lastSelectedIdentity = "";
    private String lastMatchInfo = "";
    private String lastTxInfo = "";

    DiagnosticsManager(Context context) { this.context = context; }

    synchronized void recordFps(int displayId, double fps) {
        if (displayId >= 0 && Double.isFinite(fps) && fps > 0) {
            lastFpsDisplayId = displayId;
            lastMeasuredFps = fps;
        }
    }

    synchronized void clearFps() {
        lastFpsDisplayId = -1;
        lastMeasuredFps = Double.NaN;
    }

    synchronized void recordSelected(String identity) {
        lastSelectedIdentity = identity == null ? "" : identity;
    }

    synchronized void recordMatch(int reqLogW, int reqLogH, PhysicalModeMatcher.ResolutionMatch match) {
        if (match == null) {
            lastMatchInfo = "";
            return;
        }
        lastMatchInfo = "reqLogical=" + reqLogW + "x" + reqLogH
                + " matchedPhys=" + match.physicalWidth() + "x" + match.physicalHeight()
                + " kind=" + match.kind().name()
                + " reason=" + match.reason();
    }

    synchronized void recordTransaction(String detail) {
        lastTxInfo = detail == null ? "" : detail;
    }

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

    private static String clip(String value, int max) {
        if (value == null) return "";
        String clean = value.replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() <= max ? clean : clean.substring(0, max - 1) + "…";
    }

    private static String shortId(String id) {
        if (id == null || id.isEmpty()) return "none";
        return id.length() > 14 ? id.substring(0, 14) + "…" : id;
    }

    synchronized java.util.List<String> bugReportLines(Bundle state, DisplayProfileManager profiles) {
        var lines = new java.util.ArrayList<String>();
        var app = DexApplication.from(context);
        Bundle s = state == null ? new Bundle() : state;
        String failName = lastFailedOperation == null ? "none" : lastFailedOperation.name();
        String fpsText = Double.isFinite(lastMeasuredFps) && lastMeasuredFps > 0
                ? String.format(java.util.Locale.US, "%.2f (display #%d)", lastMeasuredFps, lastFpsDisplayId)
                : "none";
        lines.add(clip("env Android=" + Build.VERSION.RELEASE + "/SDK" + Build.VERSION.SDK_INT
                + " model=" + Build.MODEL + " oneUi=" + oneUi()
                + " shizuku=" + app.shizuku.label() + " uid=" + s.getInt("uid", -1)
                + " dex=" + s.getBoolean("dex") + " lastFail=" + failName
                + " modeUnavailable=" + valueOrDash(s.getString("modeUnavailable", "")), 480));

        String token = s.getString("token", "");
        lines.add(clip("trial active=" + (!token.isEmpty())
                + " recovering=" + s.getBoolean("recovering")
                + " verified=" + s.getBoolean("verified")
                + " verifiedMode=" + valueOrDash(s.getString("verifiedMode", ""))
                + " requested=" + valueOrDash(s.getString("requested", ""))
                + " target=" + shortId(s.getString("target", ""))
                + " samsungSession=" + s.getBoolean("samsungSession")
                + " fps=" + fpsText + " sel=" + shortId(lastSelectedIdentity)
                + " samsungUiSync=unsupported-no-verified-api", 480));

        lines.add(clip("highRefresh state=" + s.getString("highRefreshSystemState", "UNKNOWN")
                + " owner=" + s.getString("highRefreshOwnership", "UNKNOWN")
                + " backend=" + s.getString("highRefreshBackend", "UNKNOWN")
                + " cap=" + s.getString("highRefreshCapability", "UNKNOWN")
                + " runtime=" + s.getString("highRefreshRuntimeState", "UNKNOWN")
                + " requested=" + s.getString("samsungRequestedState", "UNKNOWN")
                + " getter=" + s.getString("samsungGetterResult", "UNKNOWN")
                + " dp=" + valueOrDash(s.getString("displayPortState", ""))
                + " reason=" + valueOrDash(s.getString("highRefreshUnverifiedReason", "")), 480));

        lines.add(clip("sf qualcommApi=" + s.getBoolean("qualcommApiSupported")
                + " dmsApi=" + s.getBoolean("dmsApiSupported")
                + " cap=" + s.getString("capability", "UNKNOWN")
                + " pacingSource=" + s.getString("pacingSource", "NONE")
                + " pacingOwner=" + s.getString("pacingOwnership", "NONE")
                + " forced=" + valueOrDash(s.getString("pacingForcedId", ""))
                + " active=" + valueOrDash(s.getString("pacingActiveSourceId", ""))
                + " pacingRate=" + s.getInt("pacingRate", 0)
                + " rev=" + app.shizuku.snapshotRevision()
                + " ageMs=" + app.shizuku.snapshotAgeMs(), 480));

        if (!lastMatchInfo.isEmpty() || !lastTxInfo.isEmpty()) {
            lines.add(clip("sync " + lastMatchInfo + (lastTxInfo.isEmpty() ? "" : " | tx=" + lastTxInfo), 480));
        }

        var shizukuIds = s.getIntegerArrayList("shizukuDisplayIds");
        lines.add(clip("ids shizuku=" + (shizukuIds == null ? "[]" : shizukuIds.toString())
                + " msg=" + valueOrDash(s.getString("message", ""))
                + " err=" + valueOrDash(app.shizuku.lastRefreshError()), 480));

        var screens = RefreshRateMonitor.screens(s);
        int maxScreens = Math.min(screens.size(), 2);
        for (int i = 0; i < maxScreens; i++) {
            Bundle sc = screens.get(i);
            var active = RefreshRateMonitor.active(sc);
            String physTiming = sc.getString("composerTiming", sc.getString("pacingTiming", "—"));
            int initW = sc.getInt("initWidth", 0), initH = sc.getInt("initHeight", 0);
            int baseW = sc.getInt("baseWidth", sc.getInt("width", 0)), baseH = sc.getInt("baseHeight", sc.getInt("height", 0));
            String logRatio = DexScaleController.simplifiedRatio(baseW, baseH);
            String physRatio = active == null ? "" : DexScaleController.simplifiedRatio(active.getPhysicalWidth(), active.getPhysicalHeight());
            lines.add(clip("display #" + sc.getInt("id") + " " + sc.getString("typeName", "?")
                    + " id=" + shortId(sc.getString("identity", ""))
                    + " phys=" + valueOrDash(sc.getString("physical", ""))
                    + " name=" + valueOrDash(sc.getString("name", ""))
                    + " logic=" + baseW + "x" + baseH + "(" + logRatio + ")"
                    + " init=" + initW + "x" + initH + "(" + physRatio + ")"
                    + " dpi=" + sc.getInt("baseDpi", sc.getInt("dpi", 0))
                    + "/" + sc.getInt("initDpi", 0)
                    + " active=" + RefreshRateMonitor.resolution(active)
                    + " physTiming=" + valueOrDash(physTiming)
                    + " androidHz=" + RefreshRateMonitor.hz(sc.getFloat("reported"))
                    + " ddc=" + valueOrDash(sc.getString("ddc", "")), 480));
            var modes = new java.util.ArrayList<String>();
            for (var m : RefreshRateMonitor.modes(sc)) {
                ModeSpec spec = ModeSpec.of(m);
                if (spec != null) modes.add(spec.width() + "x" + spec.height() + "@" + RefreshRateMonitor.hz(spec.hz()));
                if (modes.size() >= 18) break;
            }
            if (!modes.isEmpty()) {
                lines.add(clip("modes #" + sc.getInt("id") + ": " + String.join(", ", modes), 480));
            }
        }

        if (profiles != null) {
            lines.add(clip("savedProfiles: " + profiles.diagnosticSummary(), 480));
        }
        if (!events.isEmpty()) {
            var tail = new java.util.ArrayList<String>();
            int skip = Math.max(0, events.size() - 5);
            int idx = 0;
            for (String e : events) {
                if (idx++ >= skip) tail.add(e);
            }
            lines.add(clip("events: " + String.join(" | ", tail), 480));
        }
        if (lines.size() > 12) {
            return java.util.List.copyOf(lines.subList(lines.size() - 12, lines.size()));
        }
        return lines;
    }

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
