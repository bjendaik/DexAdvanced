package com.nhb.sda;

import android.content.Context;
import android.os.Bundle;
import com.dexadvanced.sdk.CoreServices;
import com.dexadvanced.sdk.RecoveryRegistry;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Single source of truth for Display Control recovery state across RecoveryJournal storage,
 * DisplayUserService (UID 2000), DisplayLifecycleManager, and CoreServices.recovery().
 */
final class DisplayRecoveryManager {
    private static final String PREF_RECOVERY = "lab_display_recovery";
    private static final String KEY_OWNED_CHANGES = "owned_changes";
    private static final String KEY_DISCONNECTED_SCALES = "disconnected_scales";
    private static final String KEY_DISCONNECTED_LIGHTS = "disconnected_lights";
    private static final String KEY_RECOVERY_SUMMARY = "recovery_summary";

    enum RecoveryFlow {
        MANUAL_RESTORE(true),
        OTA_UPDATE(true),
        MODULE_REMOVAL(false);

        final boolean allowDeferredDisconnected;

        RecoveryFlow(boolean allowDeferredDisconnected) {
            this.allowDeferredDisconnected = allowDeferredDisconnected;
        }
    }

    record RecoveryState(
            boolean hasOwnedChanges,
            boolean recovering,
            boolean pendingCleanup,
            int scaledDisplayCount,
            int connectedScaleCount,
            int disconnectedScaleCount,
            int lightCount,
            int disconnectedLightCount,
            String blockerMessage,
            String summary) {

        static RecoveryState empty() {
            return new RecoveryState(false, false, false, 0, 0, 0, 0, 0, "", "");
        }

        boolean hasAnyRecovery() {
            return hasOwnedChanges || recovering || pendingCleanup || scaledDisplayCount > 0 || lightCount > 0;
        }

        void writeToBundle(Bundle out) {
            if (out == null) return;
            out.putBoolean("ownedChanges", hasOwnedChanges);
            out.putBoolean("recoveryPending", hasAnyRecovery());
            out.putBoolean("recovering", recovering);
            out.putBoolean("pendingCleanup", pendingCleanup);
            out.putInt("scaledDisplayCount", scaledDisplayCount);
            out.putInt("connectedScaleCount", connectedScaleCount);
            out.putInt("disconnectedScaleCount", disconnectedScaleCount);
            out.putInt("lightCount", lightCount);
            out.putInt("disconnectedLightCount", disconnectedLightCount);
            out.putString("recoveryBlocker", blockerMessage == null ? "" : blockerMessage);
            out.putString("recoverySummary", summary == null ? "" : summary);
        }

        static RecoveryState fromBundle(Bundle b) {
            if (b == null) return empty();
            boolean owned = b.getBoolean("ownedChanges");
            boolean recovering = b.getBoolean("recovering");
            boolean pending = b.getBoolean("pendingCleanup");
            int scaled = b.getInt("scaledDisplayCount", 0);
            int connectedScale = b.getInt("connectedScaleCount", 0);
            int disconnectedScale = b.getInt("disconnectedScaleCount", 0);
            int lights = b.getInt("lightCount", 0);
            int disconnectedLights = b.getInt("disconnectedLightCount", 0);
            String blocker = b.getString("recoveryBlocker", "");
            String summary = b.getString("recoverySummary", "");
            return new RecoveryState(owned, recovering, pending, scaled, connectedScale,
                    disconnectedScale, lights, disconnectedLights, blocker, summary);
        }
    }

    record ClearOfflineScaleResult(
            int removedCount,
            int remainingCount,
            int skippedConnectedCount,
            int skippedAmbiguousCount,
            RecoveryState state) {}

    private volatile RecoveryState latestState = RecoveryState.empty();

    RecoveryState latestState() {
        return latestState;
    }

    // ---- Connected vs Offline topology classification (duplicate-identity safe) ----

    static Set<String> connectedExternalIdentities(List<DisplayDetectionManager.Screen> screens) {
        if (screens == null || screens.isEmpty()) return Set.of();
        Set<String> ids = new LinkedHashSet<>();
        for (var screen : screens) {
            if (screen != null && screen.external() && screen.identity != null && !screen.identity.isEmpty()) {
                ids.add(screen.identity);
            }
        }
        return Collections.unmodifiableSet(ids);
    }

    static Map<String, Integer> externalIdentityCounts(List<DisplayDetectionManager.Screen> screens) {
        if (screens == null || screens.isEmpty()) return Map.of();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (var screen : screens) {
            if (screen != null && screen.external() && screen.identity != null && !screen.identity.isEmpty()) {
                counts.put(screen.identity, counts.getOrDefault(screen.identity, 0) + 1);
            }
        }
        return counts;
    }

    static boolean hasConnectedExternal(List<DisplayDetectionManager.Screen> screens, String identity) {
        if (identity == null || identity.isEmpty() || screens == null) return false;
        for (var screen : screens) {
            if (screen != null && screen.external() && identity.equals(screen.identity)) return true;
        }
        return false;
    }

    static DisplayDetectionManager.Screen uniqueConnectedExternal(
            List<DisplayDetectionManager.Screen> screens, String identity) {
        if (identity == null || identity.isEmpty() || screens == null) return null;
        DisplayDetectionManager.Screen match = null;
        for (var screen : screens) {
            if (screen != null && screen.external() && identity.equals(screen.identity)) {
                if (match != null) return null;
                match = screen;
            }
        }
        return match;
    }

    interface ScaleStore {
        Map<String, RecoveryJournal.Scale> read() throws Exception;
        void write(Map<String, RecoveryJournal.Scale> scales) throws Exception;
        boolean hasFile();
    }

    static ScaleStore storeFor(RecoveryJournal journal) {
        if (journal == null) return null;
        return new ScaleStore() {
            @Override public Map<String, RecoveryJournal.Scale> read() throws Exception {
                return journal.externalScales();
            }
            @Override public void write(Map<String, RecoveryJournal.Scale> scales) throws Exception {
                journal.saveExternalScales(scales);
            }
            @Override public boolean hasFile() {
                return journal.hasExternalScaleFile();
            }
        };
    }

    static ClearOfflineScaleResult clearDisconnectedScalesInService(
            RecoveryJournal journal,
            Map<String, RecoveryJournal.Scale> scaledDisplays,
            List<DisplayDetectionManager.Screen> screens,
            DisplayRestoreOwnership.Snapshot ownership,
            boolean recoveringNow,
            boolean pendingCleanupNow,
            Map<String, RecoveryJournal.Light> lights,
            String lastBlocker) throws Exception {
        return clearDisconnectedScalesInStore(
                storeFor(journal), scaledDisplays, screens, ownership,
                recoveringNow, pendingCleanupNow, lights, lastBlocker);
    }

    static ClearOfflineScaleResult clearDisconnectedScalesInStore(
            ScaleStore store,
            Map<String, RecoveryJournal.Scale> scaledDisplays,
            List<DisplayDetectionManager.Screen> screens,
            DisplayRestoreOwnership.Snapshot ownership,
            boolean recoveringNow,
            boolean pendingCleanupNow,
            Map<String, RecoveryJournal.Light> lights,
            String lastBlocker) throws Exception {
        if (store == null) {
            throw new IllegalStateException("Không có nhật ký phục hồi khả dụng");
        }
        Map<String, Integer> counts = externalIdentityCounts(screens);
        var updated = new LinkedHashMap<String, RecoveryJournal.Scale>();
        int removed = 0;
        int skippedConnected = 0;
        int skippedAmbiguous = 0;
        for (var entry : scaledDisplays.entrySet()) {
            String id = entry.getKey();
            int matches = counts.getOrDefault(id, 0);
            if (matches == 1) {
                skippedConnected++;
                updated.put(id, entry.getValue());
            } else if (matches > 1) {
                skippedAmbiguous++;
                updated.put(id, entry.getValue());
            } else {
                removed++;
            }
        }
        if (removed > 0) {
            store.write(updated);
            Map<String, RecoveryJournal.Scale> verified = store.read();
            if (!verified.keySet().equals(updated.keySet())) {
                throw new IllegalStateException("Xác minh bộ nhớ thất bại: nhật ký Scale chưa được xóa khỏi ổ đĩa");
            }
            if (updated.isEmpty() && store.hasFile()) {
                throw new IllegalStateException("Xác minh bộ nhớ thất bại: tệp external-scale.json vẫn tồn tại");
            }
            scaledDisplays.clear();
            scaledDisplays.putAll(verified);
        } else {
            // Re-read storage so stale memory cannot outlive an external deletion.
            Map<String, RecoveryJournal.Scale> verified = store.read();
            if (verified.size() != scaledDisplays.size()) {
                scaledDisplays.clear();
                scaledDisplays.putAll(verified);
            }
        }
        var updatedOwnership = new DisplayRestoreOwnership.Snapshot(
                ownership.state(), ownership.samsung(), ownership.samsungRestore(), ownership.pacing(),
                ownership.externalPacing(), ownership.externalPacingRestore(), ownership.liveForcedPhysical(),
                ownership.externalPolicy(), ownership.systemRefresh(), ownership.phoneScaleBackup(),
                ownership.phoneTrial(), ownership.lights(), !scaledDisplays.isEmpty(),
                ownership.nonStandardRefreshMode(), ownership.adaptiveEnabled());
        RecoveryState state = inspectServiceState(
                screens, scaledDisplays, lights, updatedOwnership, recoveringNow, pendingCleanupNow, lastBlocker);
        return new ClearOfflineScaleResult(removed, scaledDisplays.size(), skippedConnected, skippedAmbiguous, state);
    }

    static RecoveryState inspectServiceState(
            List<DisplayDetectionManager.Screen> screens,
            Map<String, RecoveryJournal.Scale> scaledDisplays,
            Map<String, RecoveryJournal.Light> lights,
            DisplayRestoreOwnership.Snapshot ownership,
            boolean recoveringNow,
            boolean pendingCleanupNow,
            String blockerMessage) {
        Set<String> connected = connectedExternalIdentities(screens);
        int connectedScales = 0;
        int disconnectedScales = 0;
        if (scaledDisplays != null) {
            for (String id : scaledDisplays.keySet()) {
                if (connected.contains(id)) connectedScales++;
                else disconnectedScales++;
            }
        }
        int disconnectedLights = 0;
        if (lights != null) {
            for (String id : lights.keySet()) {
                if (!connected.contains(id)) disconnectedLights++;
            }
        }
        int scaledTotal = scaledDisplays == null ? 0 : scaledDisplays.size();
        int lightTotal = lights == null ? 0 : lights.size();
        boolean hasOwned = ownership.ownsChanges() || scaledTotal > 0 || lightTotal > 0;
        String summary = buildSummary(scaledTotal, disconnectedScales, lightTotal, disconnectedLights,
                recoveringNow, pendingCleanupNow, hasOwned);
        return new RecoveryState(
                hasOwned,
                recoveringNow,
                pendingCleanupNow,
                scaledTotal,
                connectedScales,
                disconnectedScales,
                lightTotal,
                disconnectedLights,
                blockerMessage == null ? "" : blockerMessage,
                summary);
    }

    private static String buildSummary(
            int scaledTotal,
            int disconnectedScales,
            int lightTotal,
            int disconnectedLights,
            boolean recoveringNow,
            boolean pendingCleanupNow,
            boolean hasOwned) {
        if (!hasOwned && !recoveringNow && !pendingCleanupNow && scaledTotal == 0 && lightTotal == 0) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        if (recoveringNow || pendingCleanupNow) parts.add("đang khôi phục thay đổi hệ thống");
        if (disconnectedScales > 0) parts.add(disconnectedScales + " nhật ký Scale màn hình ngoại tuyến");
        int connectedScales = scaledTotal - disconnectedScales;
        if (connectedScales > 0) parts.add(connectedScales + " Scale màn hình đang kết nối");
        if (disconnectedLights > 0) parts.add(disconnectedLights + " độ sáng màn hình ngoại tuyến");
        int connectedLights = lightTotal - disconnectedLights;
        if (connectedLights > 0) parts.add(connectedLights + " độ sáng màn hình đang kết nối");
        if (parts.isEmpty() && hasOwned) parts.add("đang quản lý cấu hình hiển thị tạm thời");
        return String.join(", ", parts);
    }

    // ---- App-side unified state projection & RecoveryRegistry bridge ----

    synchronized void updateFromUserServiceBundle(Context context, Bundle bundle, boolean allowOwnedMarkerWrite) {
        if (bundle == null) return;
        RecoveryState parsed = RecoveryState.fromBundle(bundle);
        latestState = parsed;
        if (allowOwnedMarkerWrite && context != null && bundle.containsKey("ownedChanges")) {
            persistMarker(context, parsed);
        }
    }

    synchronized void syncSnapshot(Context context, Bundle snapshot, boolean allowOwnedMarkerWrite) {
        if (snapshot == null || snapshot.isEmpty()) {
            latestState = RecoveryState.empty();
            return;
        }
        RecoveryState parsed = RecoveryState.fromBundle(snapshot);
        latestState = parsed;
        if (allowOwnedMarkerWrite && context != null && snapshot.containsKey("ownedChanges")) {
            persistMarker(context, parsed);
        }
    }

    synchronized void clearMarkersSync(Context context) {
        latestState = RecoveryState.empty();
        if (context == null) return;
        context.getSharedPreferences(PREF_RECOVERY, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_OWNED_CHANGES, false)
                .putInt(KEY_DISCONNECTED_SCALES, 0)
                .putInt(KEY_DISCONNECTED_LIGHTS, 0)
                .putString(KEY_RECOVERY_SUMMARY, "")
                .commit();
    }

    private static void persistMarker(Context context, RecoveryState state) {
        context.getSharedPreferences(PREF_RECOVERY, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_OWNED_CHANGES, state.hasAnyRecovery())
                .putInt(KEY_DISCONNECTED_SCALES, state.disconnectedScaleCount())
                .putInt(KEY_DISCONNECTED_LIGHTS, state.disconnectedLightCount())
                .putString(KEY_RECOVERY_SUMMARY, state.summary())
                .commit();
    }

    synchronized boolean hasPendingRecovery(Context context, ShizukuManager shizuku) {
        if (shizuku != null && shizuku.connected()) {
            Bundle snap = shizuku.snapshot();
            if (!snap.isEmpty()) {
                RecoveryState current = RecoveryState.fromBundle(snap);
                if (current.hasAnyRecovery()) return true;
                if (snap.containsKey("ownedChanges") && !current.hasAnyRecovery()) {
                    return hasReadableJournalFiles(context);
                }
            }
        }
        if (latestState.hasAnyRecovery()) return true;
        var prefs = context.getSharedPreferences(PREF_RECOVERY, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_OWNED_CHANGES, false)) return true;
        return hasReadableJournalFiles(context);
    }

    List<RecoveryRegistry.Item> buildRecoveryItems(Context context, ShizukuManager shizuku) {
        if (context == null) return List.of();
        Bundle snap = shizuku != null ? shizuku.snapshot() : Bundle.EMPTY;
        boolean shizukuConnected = shizuku != null && shizuku.connected();
        RecoveryState snapState = snap.isEmpty() ? RecoveryState.empty() : RecoveryState.fromBundle(snap);
        RecoveryState effective = !snap.isEmpty() ? snapState : latestState;
        var prefs = context.getSharedPreferences(PREF_RECOVERY, Context.MODE_PRIVATE);
        boolean ownedMarker = shizukuConnected && snap.containsKey("ownedChanges")
                ? effective.hasAnyRecovery()
                : (effective.hasAnyRecovery() || prefs.getBoolean(KEY_OWNED_CHANGES, false));
        boolean hasFiles = hasReadableJournalFiles(context);
        if (!effective.hasAnyRecovery() && !ownedMarker && !hasFiles) {
            return List.of();
        }
        String detail;
        String hint;
        if (effective.disconnectedScaleCount() > 0) {
            detail = "Còn " + effective.disconnectedScaleCount()
                    + " nhật ký Scale của màn hình chưa kết nối (" + effective.summary() + ").";
            hint = "Cắm lại màn hình gốc để khôi phục Scale, hoặc mở Màn hình để xóa nhật ký Scale ngoại tuyến.";
        } else if (!effective.summary().isEmpty()) {
            detail = "Đang có cấu hình chờ khôi phục: " + effective.summary() + ".";
            hint = "Bấm Phục hồi tất cả hoặc mở Màn hình để khôi phục cấu hình gốc.";
        } else if (prefs.getString(KEY_RECOVERY_SUMMARY, "") != null
                && !prefs.getString(KEY_RECOVERY_SUMMARY, "").isEmpty()) {
            detail = "Cấu hình từ phiên trước: " + prefs.getString(KEY_RECOVERY_SUMMARY, "") + ".";
            hint = "Mở Màn hình hoặc kết nối lại Shizuku để xác minh và khôi phục cấu hình.";
        } else {
            detail = "Display recovery entries are active on device.";
            hint = "Open Display Control or reconnect Shizuku to restore display mode, scale, and brightness.";
        }
        return List.of(new RecoveryRegistry.Item(
                "displaycontrol.journal",
                "displaycontrol",
                "Display Control Configuration",
                detail,
                true,
                ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY,
                false,
                hint));
    }

    private static boolean hasReadableJournalFiles(Context context) {
        if (context == null) return false;
        File dir = new File("/data/local/tmp", context.getPackageName() + "-display-recovery");
        File[] files = dir.isDirectory() ? dir.listFiles() : null;
        return files != null && files.length > 0;
    }
}
