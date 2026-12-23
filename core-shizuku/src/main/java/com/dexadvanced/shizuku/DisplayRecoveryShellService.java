package com.dexadvanced.shizuku;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DeviceProductInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;
import android.util.AtomicFile;
import android.view.Display;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Lightweight UID 2000 Shizuku shell service bundled in Base (:core-shizuku) that inspects and
 * recovers Display Control's persistent RecoveryJournal files even after the split is uninstalled.
 */
public final class DisplayRecoveryShellService extends IDisplayRecoveryShell.Stub {
    private static final String WMS = "android.view.IWindowManager";
    private static final String DMS = "android.hardware.display.IDisplayManager";
    private static final String GLOBAL = "android.hardware.display.DisplayManagerGlobal";
    private static final String SF_DESCRIPTOR = "android.gui.ISurfaceComposer";
    private static final Pattern FORCED_PATTERN = Pattern.compile("(?m)^\\s*forcedPacesetterDisplayId\\s*=\\s*(\\S+)");
    private static final String[] JOURNAL_FILES = {
            "external-scale.json",
            "phone-scale.json",
            "mode.json",
            "brightness.json",
            "samsung.json",
            "app-pacing.json",
            "external-pacing.json",
            "external-policy.json",
            "system-refresh.json",
    };

    private final Context context;
    private final int ownerUid;
    private final File directory;

    public DisplayRecoveryShellService(Context context) {
        this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.ownerUid = context.getApplicationInfo().uid;
        this.directory = new File("/data/local/tmp", context.getPackageName() + "-display-recovery");
    }

    private void authorize() {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("Display recovery requires Shizuku ADB shell (UID 2000) and owner UID.");
        }
    }

    @Override
    public synchronized Bundle inspect() {
        authorize();
        return inspectInternal();
    }

    @Override
    public synchronized Bundle recover() {
        authorize();
        return recoverInternal();
    }

    @Override
    public synchronized Bundle discardDisconnected() {
        authorize();
        return discardDisconnectedInternal();
    }

    @Override
    public synchronized Bundle clearStaleOnFreshInstall() {
        authorize();
        return clearStaleOnFreshInstallInternal();
    }

    @Override
    public void destroy() {
        int caller = Binder.getCallingUid();
        if (Process.myUid() != 2000 || (caller != ownerUid && caller != 2000)) {
            throw new SecurityException();
        }
        Process.killProcess(Process.myPid());
    }

    private Bundle inspectInternal() {
        Bundle out = new Bundle();
        if (!directory.exists()) {
            out.putBoolean("ok", true);
            out.putBoolean("pending", false);
            out.putBoolean("corrupted", false);
            out.putBoolean("recoverableNow", false);
            out.putBoolean("hasDisconnected", false);
            out.putString("summary", "");
            return out;
        }
        List<String> pendingParts = new ArrayList<>();
        List<String> corruptParts = new ArrayList<>();
        boolean recoverableNow = false;
        boolean needsReconnect = false;
        boolean hasBrightness = false;

        try {
            ensureSafeDir();
            List<ScreenInfo> screens = listDisplays();
            int currentUser = currentUserId();

            for (String name : JOURNAL_FILES) {
                JSONObject data = readJson(name);
                if (data == null) continue;
                try {
                    switch (name) {
                        case "external-scale.json" -> {
                            int count = 0;
                            for (Iterator<String> it = data.keys(); it.hasNext(); ) {
                                String id = it.next();
                                JSONObject entry = data.getJSONObject(id);
                                int user = entry.getInt("user");
                                DisplayRecoveryPolicy.ScaleMetrics orig = readScale(entry.getJSONObject("original"));
                                DisplayRecoveryPolicy.ScaleMetrics app = readScale(entry.getJSONObject("applied"));
                                DisplayRecoveryPolicy.ScaleMetrics prior = readScale(entry.getJSONObject("prior"));
                                if (!orig.valid() || !app.valid() || !prior.valid()) {
                                    throw new IllegalStateException("Invalid external scale entry");
                                }
                                count++;
                                if (user == currentUser && findUniqueExternal(screens, id) != null) {
                                    recoverableNow = true;
                                } else {
                                    needsReconnect = true;
                                }
                            }
                            if (count > 0) pendingParts.add(count + " external scale entry(s)");
                        }
                        case "phone-scale.json" -> {
                            String display = data.getString("display");
                            int user = data.getInt("user");
                            if (data.getInt("width") <= 0 || data.getInt("height") <= 0 || data.getInt("dpi") <= 0) {
                                throw new IllegalStateException("Invalid phone scale entry");
                            }
                            pendingParts.add("phone scale");
                            ScreenInfo phone = phoneScreen(screens);
                            if (user == currentUser && phone != null && ("phone:" + phone.physical).equals(display)) {
                                recoverableNow = true;
                            } else {
                                needsReconnect = true;
                            }
                        }
                        case "system-refresh.json" -> {
                            data.optString("minRate", "");
                            pendingParts.add("system refresh policy");
                            recoverableNow = true;
                        }
                        case "external-pacing.json" -> {
                            if (data.getString("physical").isEmpty()) {
                                throw new IllegalStateException("Invalid external pacing entry");
                            }
                            pendingParts.add("external pacesetter");
                            recoverableNow = true;
                        }
                        case "app-pacing.json" -> {
                            validatePacingEntry(data);
                            pendingParts.add("app pacing policy");
                            recoverableNow = true;
                        }
                        case "external-policy.json" -> {
                            validatePacingEntry(data);
                            pendingParts.add("external pacing policy");
                            recoverableNow = true;
                        }
                        case "mode.json" -> {
                            if (data.getString("display").isEmpty()) {
                                throw new IllegalStateException("Invalid mode entry");
                            }
                            pendingParts.add("display mode");
                            recoverableNow = true;
                        }
                        case "samsung.json" -> {
                            if (data.getString("display").isEmpty()) {
                                throw new IllegalStateException("Invalid samsung high refresh entry");
                            }
                            pendingParts.add("Samsung High Refresh session");
                            recoverableNow = true;
                        }
                        case "brightness.json" -> {
                            validateBrightness(data);
                            hasBrightness = true;
                            pendingParts.add("monitor brightness");
                            needsReconnect = true;
                        }
                    }
                } catch (Exception bad) {
                    corruptParts.add(name + " (" + describe(bad) + ")");
                }
            }
        } catch (Exception dirErr) {
            corruptParts.add("directory (" + describe(dirErr) + ")");
        }

        boolean corrupted = !corruptParts.isEmpty();
        boolean pending = !pendingParts.isEmpty() || corrupted;
        out.putBoolean("ok", !corrupted);
        out.putBoolean("pending", pending);
        out.putBoolean("corrupted", corrupted);
        out.putBoolean("recoverableNow", recoverableNow && !corrupted);
        out.putBoolean("hasDisconnected", needsReconnect && !corrupted);
        if (corrupted) {
            out.putString("summary", "Corrupted display recovery journal: " + String.join(", ", corruptParts));
            out.putString("manualHint", "Check monitor resolution/scale and reinstall Display Control if needed. Corrupted journals are preserved.");
        } else if (pending) {
            out.putString("summary", "Pending display recovery: " + String.join(", ", pendingParts));
            if (hasBrightness) {
                out.putString("manualHint", "Monitor brightness journal is preserved. Restore brightness via monitor OSD or reinstall Display Control when the monitor reconnects.");
            } else if (needsReconnect) {
                out.putString("manualHint", "Reconnect the original external display with Shizuku active to finish restoring display settings.");
            } else {
                out.putString("manualHint", "Connect Shizuku ADB shell to restore display settings.");
            }
        } else {
            out.putString("summary", "");
        }
        return out;
    }

    private Bundle recoverInternal() {
        List<String> notes = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (!directory.exists()) {
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putBoolean("pending", false);
            out.putBoolean("corrupted", false);
            out.putString("message", "No pending display recovery.");
            return out;
        }
        try {
            ensureSafeDir();
            List<ScreenInfo> screens = listDisplays();
            int currentUser = currentUserId();

            recoverExternalScales(screens, currentUser, notes, errors);
            recoverPhoneScale(screens, currentUser, notes, errors);
            recoverExternalPacing(notes, errors);
            recoverSystemRefresh(notes, errors);
            recoverModeMarker(screens, notes, errors);
            recoverExternalPolicy(notes, errors);
            recoverAppPacing(notes, errors);
            recoverSamsungMarker(notes, errors);
        } catch (Exception error) {
            errors.add(describe(error));
        }

        Bundle status = inspectInternal();
        String msg;
        if (!notes.isEmpty() && errors.isEmpty()) {
            msg = String.join(" · ", notes);
        } else if (!errors.isEmpty()) {
            msg = String.join(" · ", errors);
        } else {
            msg = status.getString("summary", "");
        }
        status.putString("message", msg);
        status.putBoolean("ok", errors.isEmpty() && !status.getBoolean("corrupted"));
        return status;
    }

    private Bundle discardDisconnectedInternal() {
        List<String> notes = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (!directory.exists()) {
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putBoolean("pending", false);
            out.putBoolean("corrupted", false);
            out.putBoolean("hasDisconnected", false);
            out.putString("message", "No pending display recovery.");
            return out;
        }
        try {
            // First restore everything that IS currently connected or system-global.
            recoverInternal();
            ensureSafeDir();
            List<ScreenInfo> screens = listDisplays();
            int currentUser = currentUserId();

            // external-scale.json: drop ONLY disconnected/other-user entries.
            try {
                JSONObject data = readJson("external-scale.json");
                if (data != null) {
                    Map<String, JSONObject> keep = new LinkedHashMap<>();
                    int dropped = 0;
                    for (Iterator<String> it = data.keys(); it.hasNext(); ) {
                        String identity = it.next();
                        JSONObject entry = data.getJSONObject(identity);
                        int user = entry.getInt("user");
                        boolean connected = findUniqueExternal(screens, identity) != null;
                        if (DisplayRecoveryPolicy.canDiscardDisconnectedEntry(connected, user == currentUser)) {
                            dropped++;
                        } else {
                            keep.put(identity, entry);
                        }
                    }
                    if (keep.isEmpty()) {
                        deleteJson("external-scale.json");
                    } else {
                        JSONObject next = new JSONObject();
                        for (var e : keep.entrySet()) next.put(e.getKey(), e.getValue());
                        writeJson("external-scale.json", next);
                    }
                    if (dropped > 0) notes.add("Dropped " + dropped + " disconnected external scale record(s)");
                }
            } catch (Exception e) {
                errors.add("external-scale.json: " + describe(e));
            }

            // brightness.json: DDC/CI monitor brightness cannot be restored without reconnecting the monitor.
            try {
                JSONObject data = readJson("brightness.json");
                if (data != null) {
                    validateBrightness(data);
                    deleteJson("brightness.json");
                    notes.add("Dropped monitor brightness record");
                }
            } catch (Exception e) {
                errors.add("brightness.json: " + describe(e));
            }

            // mode.json: drop only if target display is disconnected.
            try {
                JSONObject data = readJson("mode.json");
                if (data != null) {
                    String identity = data.getString("display");
                    if (findUniqueExternal(screens, identity) == null) {
                        deleteJson("mode.json");
                        notes.add("Dropped disconnected mode marker");
                    }
                }
            } catch (Exception e) {
                errors.add("mode.json: " + describe(e));
            }

            // samsung.json: drop only if target display is disconnected or already disabled.
            try {
                JSONObject data = readJson("samsung.json");
                if (data != null) {
                    String identity = data.getString("display");
                    if (!data.optBoolean("enabled", true) || findUniqueExternal(screens, identity) == null) {
                        deleteJson("samsung.json");
                        notes.add("Dropped disconnected Samsung High Refresh marker");
                    }
                }
            } catch (Exception e) {
                errors.add("samsung.json: " + describe(e));
            }

            // Clean up empty directory once nothing remains.
            deleteIfEmptyDir(directory);
        } catch (Exception error) {
            errors.add(describe(error));
        }
        Bundle status = inspectInternal();
        String msg;
        if (!notes.isEmpty() && errors.isEmpty()) {
            msg = String.join(" · ", notes);
        } else if (!errors.isEmpty()) {
            msg = String.join(" · ", errors);
        } else {
            msg = status.getString("summary", "");
        }
        status.putString("message", msg);
        status.putBoolean("ok", errors.isEmpty() && !status.getBoolean("corrupted"));
        return status;
    }

    private Bundle clearStaleOnFreshInstallInternal() {
        List<String> notes = new ArrayList<>();
        // Attempt safe restoration of any still-connected settings before removing stale tmp directories.
        try {
            if (directory.exists()) {
                recoverInternal();
            }
        } catch (Exception ignored) { }

        String pkg = context.getPackageName();
        String[] dirs = {
                pkg + "-display-recovery",
                pkg + "-dex-session",
                pkg + "-multimonitor-recovery",
        };
        File tmpRoot = new File("/data/local/tmp");
        for (String name : dirs) {
            File target = new File(tmpRoot, name);
            if (target.exists() && deleteRecursiveIfSafe(tmpRoot, target, name)) {
                notes.add("Cleared " + name);
            }
        }
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putBoolean("pending", false);
        out.putBoolean("corrupted", false);
        out.putBoolean("hasDisconnected", false);
        out.putString("message", notes.isEmpty() ? "No stale data found." : String.join(" · ", notes));
        return out;
    }

    private static boolean deleteRecursiveIfSafe(File tmpRoot, File target, String expectedName) {
        try {
            File canonicalRoot = tmpRoot.getCanonicalFile();
            File canonicalTarget = target.getCanonicalFile();
            if (!expectedName.equals(canonicalTarget.getName())) return false;
            if (!Objects.equals(canonicalTarget.getParentFile(), canonicalRoot)) return false;
            return deleteTree(canonicalTarget);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean deleteTree(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        return file.delete();
    }

    private static void deleteIfEmptyDir(File dir) {
        if (!dir.isDirectory()) return;
        String[] files = dir.list();
        if (files != null && files.length == 0) {
            dir.delete();
        }
    }

    private void recoverExternalScales(List<ScreenInfo> screens, int currentUser,
                                       List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("external-scale.json");
            if (data == null) return;
            Map<String, JSONObject> remaining = new LinkedHashMap<>();
            int restoredCount = 0;
            for (Iterator<String> it = data.keys(); it.hasNext(); ) {
                String identity = it.next();
                JSONObject entry = data.getJSONObject(identity);
                int user = entry.getInt("user");
                DisplayRecoveryPolicy.ScaleMetrics orig = readScale(entry.getJSONObject("original"));
                DisplayRecoveryPolicy.ScaleMetrics app = readScale(entry.getJSONObject("applied"));
                DisplayRecoveryPolicy.ScaleMetrics prior = readScale(entry.getJSONObject("prior"));
                if (!orig.valid() || !app.valid() || !prior.valid()) {
                    throw new IllegalStateException("Invalid external scale journal entry");
                }
                ScreenInfo screen = findUniqueExternal(screens, identity);
                if (user != currentUser || screen == null) {
                    remaining.put(identity, entry);
                    continue;
                }
                try {
                    Object wm = wmService();
                    DisplayRecoveryPolicy.ScaleMetrics current = readWmScale(wm, screen.id);
                    if (current == null || !current.valid()) {
                        remaining.put(identity, entry);
                        continue;
                    }
                    boolean sizeOwned = DisplayRecoveryPolicy.isSizeOwned(current, app, prior);
                    boolean dpiOwned = DisplayRecoveryPolicy.isDensityOwned(current, app, prior);
                    applyWmScale(wm, screen.id, user, orig, sizeOwned, dpiOwned);
                    DisplayRecoveryPolicy.ScaleMetrics verified = waitWmScale(wm, screen.id, orig, sizeOwned, dpiOwned);
                    if (verified == null
                            || (sizeOwned && !verified.sameSize(orig))
                            || (dpiOwned && verified.baseDpi() != orig.baseDpi())) {
                        remaining.put(identity, entry);
                        errors.add("Could not verify restored scale for display " + shortId(identity));
                        continue;
                    }
                    restoredCount++;
                } catch (Exception e) {
                    remaining.put(identity, entry);
                    errors.add("Scale restore deferred: " + describe(e));
                }
            }
            if (remaining.isEmpty()) {
                deleteJson("external-scale.json");
            } else {
                JSONObject next = new JSONObject();
                for (var e : remaining.entrySet()) next.put(e.getKey(), e.getValue());
                writeJson("external-scale.json", next);
            }
            if (restoredCount > 0) notes.add("Restored scale for " + restoredCount + " display(s)");
        } catch (Exception e) {
            errors.add("external-scale.json: " + describe(e));
        }
    }

    private void recoverPhoneScale(List<ScreenInfo> screens, int currentUser,
                                   List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("phone-scale.json");
            if (data == null) return;
            String display = data.getString("display");
            int user = data.getInt("user");
            int width = data.getInt("width");
            int height = data.getInt("height");
            int dpi = data.getInt("dpi");
            if (width <= 0 || height <= 0 || dpi <= 0) throw new IllegalStateException("Invalid phone scale journal");
            ScreenInfo phone = phoneScreen(screens);
            if (user != currentUser || phone == null || !("phone:" + phone.physical).equals(display)) return;
            Object wm = wmService();
            wm.getClass().getMethod("setForcedDisplaySize", int.class, int.class, int.class)
                    .invoke(wm, Display.DEFAULT_DISPLAY, width, height);
            wm.getClass().getMethod("setForcedDisplayDensityForUser", int.class, int.class, int.class)
                    .invoke(wm, Display.DEFAULT_DISPLAY, dpi, user);
            deleteJson("phone-scale.json");
            notes.add("Restored phone scale");
        } catch (Exception e) {
            errors.add("phone-scale.json: " + describe(e));
        }
    }

    private void recoverExternalPacing(List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("external-pacing.json");
            if (data == null) return;
            String physical = data.getString("physical");
            if (physical.isEmpty()) throw new IllegalStateException("Missing physical ID");
            String forced = readForcedPacesetter();
            if (forced == null) {
                errors.add("Could not read SurfaceFlinger scheduler");
                return;
            }
            if (physical.equals(forced)) {
                int resetCode = discoverResetPacesetterCode();
                if (resetCode <= 0) {
                    errors.add("Firmware resetForcedPacesetter API unavailable");
                    return;
                }
                sendResetPacesetter(resetCode);
                String after = readForcedPacesetter();
                if (after == null || physical.equals(after)) {
                    errors.add("SurfaceFlinger did not confirm pacesetter reset");
                    return;
                }
            }
            deleteJson("external-pacing.json");
            notes.add("Reset external pacesetter");
        } catch (Exception e) {
            errors.add("external-pacing.json: " + describe(e));
        }
    }

    private void recoverSystemRefresh(List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("system-refresh.json");
            if (data == null) return;
            int appliedHz = data.optInt("appliedHz", 0);
            String appliedMode = data.optString("appliedSamsungMode", "");
            String minOrig = data.optString("minRate", "__unset__");
            String peakOrig = data.optString("peakRate", "__unset__");
            String modeOrig = data.optString("samsungMode", "__unset__");
            if (appliedHz > 0) {
                String expected = String.valueOf(appliedHz);
                if (DisplayRecoveryPolicy.isSystemSettingOwned(readSystemSetting("min_refresh_rate"), expected)) {
                    writeSystemSetting("min_refresh_rate", minOrig);
                }
                if (DisplayRecoveryPolicy.isSystemSettingOwned(readSystemSetting("peak_refresh_rate"), expected)) {
                    writeSystemSetting("peak_refresh_rate", peakOrig);
                }
            }
            if (!appliedMode.isEmpty()
                    && DisplayRecoveryPolicy.isSystemSettingOwned(readSystemSetting("refresh_rate_mode"), appliedMode)) {
                writeSystemSetting("refresh_rate_mode", modeOrig);
            }
            deleteJson("system-refresh.json");
            notes.add("Restored system refresh policy");
        } catch (Exception e) {
            errors.add("system-refresh.json: " + describe(e));
        }
    }

    private void recoverModeMarker(List<ScreenInfo> screens, List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("mode.json");
            if (data == null) return;
            String identity = data.getString("display");
            if (identity.isEmpty()) throw new IllegalStateException("Missing display identity");
            // DisplayUserService's Binder token for requestDisplayModes is automatically released by Android
            // when the service exits. Keep only if a disconnected monitor still has an unresolved Qualcomm switch.
            String qualcommSig = data.optString("qualcommSignature", "");
            if (!qualcommSig.isEmpty() && findUniqueExternal(screens, identity) == null) {
                return;
            }
            deleteJson("mode.json");
            notes.add("Cleared display mode recovery marker");
        } catch (Exception e) {
            errors.add("mode.json: " + describe(e));
        }
    }

    private void recoverExternalPolicy(List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("external-policy.json");
            if (data == null) return;
            validatePacingEntry(data);
            // Only remove automatically if no SurfaceFlinger mismatch remains; keep untouched on error.
            if (restoreDesiredSpecsIfOwned(data)) {
                deleteJson("external-policy.json");
                notes.add("Restored external display pacing policy");
            }
        } catch (Exception e) {
            errors.add("external-policy.json: " + describe(e));
        }
    }

    private void recoverAppPacing(List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("app-pacing.json");
            if (data == null) return;
            validatePacingEntry(data);
            if (restoreDesiredSpecsIfOwned(data)) {
                if (data.has("beforeWired")) {
                    writeJson("app-pacing.json", data.getJSONObject("beforeWired"));
                } else {
                    deleteJson("app-pacing.json");
                }
                notes.add("Restored panel pacing policy");
            }
        } catch (Exception e) {
            errors.add("app-pacing.json: " + describe(e));
        }
    }

    private void recoverSamsungMarker(List<String> notes, List<String> errors) {
        try {
            JSONObject data = readJson("samsung.json");
            if (data == null) return;
            if (data.getString("display").isEmpty()) throw new IllegalStateException("Missing samsung display identity");
            if (!data.optBoolean("enabled", true)) {
                deleteJson("samsung.json");
                notes.add("Cleared disabled Samsung High Refresh marker");
            }
        } catch (Exception e) {
            errors.add("samsung.json: " + describe(e));
        }
    }

    private boolean restoreDesiredSpecsIfOwned(JSONObject data) throws Exception {
        String physicalStr = data.getString("panel");
        if (physicalStr.isEmpty()) return false;
        long physicalId = Long.parseUnsignedLong(physicalStr);
        IBinder token = physicalDisplayToken(physicalId);
        if (token == null) return false;
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Object current = sc.getMethod("getDesiredDisplayModeSpecs", IBinder.class).invoke(null, token);
        String appliedEncoded = data.getString("applied");
        if (current != null && !encodeDesiredSpecs(current).equals(appliedEncoded)) {
            // Current policy no longer matches what Display Control wrote; do not overwrite user/system changes.
            return true;
        }
        String targetEncoded = data.has("beforeWired")
                ? data.getJSONObject("beforeWired").getString("applied")
                : data.getString("original");
        Object target = decodeDesiredSpecs(targetEncoded);
        sc.getMethod("setDesiredDisplayModeSpecs", IBinder.class, target.getClass()).invoke(null, token, target);
        Object after = sc.getMethod("getDesiredDisplayModeSpecs", IBinder.class).invoke(null, token);
        return after != null && encodeDesiredSpecs(after).equals(targetEncoded);
    }

    private static String encodeDesiredSpecs(Object specs) throws Exception {
        Class<?> type = specs.getClass();
        int mode = type.getField("defaultMode").getInt(specs);
        boolean group = type.getField("allowGroupSwitching").getBoolean(specs);
        Object primary = type.getField("primaryRanges").get(specs);
        Object app = type.getField("appRequestRanges").get(specs);
        return mode + "|" + (group ? 1 : 0) + "|" + encodeRanges(primary) + "|" + encodeRanges(app);
    }

    private static String encodeRanges(Object ranges) throws Exception {
        Object phys = ranges.getClass().getField("physical").get(ranges);
        Object rend = ranges.getClass().getField("render").get(ranges);
        return phys.getClass().getField("min").getFloat(phys) + "," + phys.getClass().getField("max").getFloat(phys)
                + "," + rend.getClass().getField("min").getFloat(rend) + "," + rend.getClass().getField("max").getFloat(rend);
    }

    private static Object decodeDesiredSpecs(String encoded) throws Exception {
        String[] parts = encoded.split("\\|");
        if (parts.length != 4) throw new IllegalStateException("Invalid pacing policy format");
        Class<?> specsCls = Class.forName("android.view.SurfaceControl$DesiredDisplayModeSpecs");
        Class<?> rangesCls = Class.forName("android.view.SurfaceControl$RefreshRateRanges");
        Class<?> rangeCls = Class.forName("android.view.SurfaceControl$RefreshRateRange");
        Object primary = decodeRanges(parts[2], rangesCls, rangeCls);
        Object app = decodeRanges(parts[3], rangesCls, rangeCls);
        return specsCls.getConstructor(int.class, boolean.class, rangesCls, rangesCls)
                .newInstance(Integer.parseInt(parts[0]), "1".equals(parts[1]), primary, app);
    }

    private static Object decodeRanges(String value, Class<?> rangesCls, Class<?> rangeCls) throws Exception {
        String[] p = value.split(",");
        if (p.length != 4) throw new IllegalStateException("Invalid refresh rate range");
        Object phys = rangeCls.getConstructor(float.class, float.class)
                .newInstance(Float.parseFloat(p[0]), Float.parseFloat(p[1]));
        Object rend = rangeCls.getConstructor(float.class, float.class)
                .newInstance(Float.parseFloat(p[2]), Float.parseFloat(p[3]));
        return rangesCls.getConstructor(rangeCls, rangeCls).newInstance(phys, rend);
    }

    private String readSystemSetting(String key) {
        try {
            return Settings.System.getString(context.getContentResolver(), key);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void writeSystemSetting(String key, String value) throws Exception {
        String cmd = ("__unset__".equals(value) || value == null || value.isEmpty())
                ? "delete" : "put";
        List<String> args = new ArrayList<>();
        args.add("/system/bin/settings");
        args.add("--user");
        args.add("0");
        args.add(cmd);
        args.add("system");
        args.add(key);
        if ("put".equals(cmd)) args.add(value);
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        java.lang.Process p = pb.start();
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("settings " + cmd + " " + key + " exited " + code);
    }

    private static IBinder physicalDisplayToken(long physicalId) {
        try {
            Method m;
            try {
                m = Class.forName("android.view.DisplayControl").getMethod("getPhysicalDisplayToken", long.class);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                m = Class.forName("android.view.SurfaceControl").getMethod("getPhysicalDisplayToken", long.class);
            }
            return (IBinder) m.invoke(null, physicalId);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static String readForcedPacesetter() {
        try {
            java.lang.Process p = new ProcessBuilder("/system/bin/dumpsys", "SurfaceFlinger", "--scheduler")
                    .redirectErrorStream(true).start();
            String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            var m = FORCED_PATTERN.matcher(text);
            if (!m.find()) return null;
            String owner = m.group(1);
            if ("nullopt".equals(owner) || "none".equals(owner)) return "";
            Long.parseUnsignedLong(owner);
            return owner;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int discoverResetPacesetterCode() {
        try (var file = FileChannel.open(Paths.get("/system/lib64/libgui.so"), StandardOpenOption.READ)) {
            if (file.size() < 64 || file.size() > 32 * 1024 * 1024) return 0;
            var elf = file.map(FileChannel.MapMode.READ_ONLY, 0, file.size()).order(ByteOrder.LITTLE_ENDIAN);
            if (elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1 || elf.getShort(18) != 183) return 0;
            long sectionTable = elf.getLong(40);
            int entrySize = Short.toUnsignedInt(elf.getShort(58));
            int entryCount = Short.toUnsignedInt(elf.getShort(60));
            for (int section = 0; section < entryCount; section++) {
                int header = (int) (sectionTable + (long) section * entrySize);
                if (elf.getInt(header + 4) != 11) continue;
                int linked = elf.getInt(header + 40);
                int names = (int) (sectionTable + (long) linked * entrySize);
                long stringSize = elf.getLong(names + 32);
                int strings = (int) elf.getLong(names + 24);
                long size = elf.getLong(header + 32);
                int syms = (int) elf.getLong(header + 24);
                byte[] target = "_ZN7android3gui17BpSurfaceComposer21resetForcedPacesetterEv".getBytes(StandardCharsets.US_ASCII);
                for (int k = 0; k + 24 <= size; k += 24) {
                    int symbol = syms + k;
                    long nameOffset = Integer.toUnsignedLong(elf.getInt(symbol));
                    if (nameOffset >= stringSize || (elf.get(symbol + 4) & 15) != 2) continue;
                    int at = strings + (int) nameOffset;
                    if (target.length >= (int) stringSize - (int) nameOffset) continue;
                    boolean match = true;
                    for (int i = 0; i < target.length; i++) {
                        if (elf.get(at + i) != target[i]) { match = false; break; }
                    }
                    if (!match || elf.get(at + target.length) != 0) continue;
                    int codeSection = Short.toUnsignedInt(elf.getShort(symbol + 6));
                    int codeHeader = (int) (sectionTable + (long) codeSection * entrySize);
                    long delta = elf.getLong(symbol + 8) - elf.getLong(codeHeader + 16);
                    int length = (int) elf.getLong(symbol + 16);
                    int start = (int) (elf.getLong(codeHeader + 24) + delta);
                    int answer = 0;
                    for (int pos = start; pos + 4 <= start + length; pos += 4) {
                        int op = elf.getInt(pos);
                        if ((op & 0xff80001f) != 0x52800001) continue;
                        if (((op >>> 21) & 3) != 0) return 0;
                        int candidate = (op >>> 5) & 0xffff;
                        if (candidate == 0 || (answer != 0 && answer != candidate)) return 0;
                        answer = candidate;
                    }
                    return answer;
                }
            }
        } catch (Exception ignored) { }
        return 0;
    }

    private static void sendResetPacesetter(int code) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class).invoke(null, "SurfaceFlingerAIDL");
        if (binder == null || !SF_DESCRIPTOR.equals(binder.getInterfaceDescriptor())) {
            throw new IllegalStateException("SurfaceFlingerAIDL unavailable");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SF_DESCRIPTOR);
            if (!binder.transact(code, data, reply, 0)) {
                throw new IllegalStateException("SurfaceFlinger rejected resetForcedPacesetter");
            }
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void validatePacingEntry(JSONObject data) throws Exception {
        if (data.getString("panel").isEmpty() || data.getString("original").isEmpty() || data.getString("applied").isEmpty()) {
            throw new IllegalStateException("Missing pacing policy fields");
        }
        decodeDesiredSpecs(data.getString("original"));
        decodeDesiredSpecs(data.getString("applied"));
        if (data.has("beforeWired")) validatePacingEntry(data.getJSONObject("beforeWired"));
    }

    private static void validateBrightness(JSONObject data) throws Exception {
        if (data.has("display")) {
            data.getString("display");
            data.getDouble("value");
            data.getString("source");
        } else {
            for (Iterator<String> it = data.keys(); it.hasNext(); ) {
                JSONObject entry = data.getJSONObject(it.next());
                entry.getDouble("value");
                entry.getString("source");
            }
        }
    }

    private static DisplayRecoveryPolicy.ScaleMetrics readScale(JSONObject obj) throws Exception {
        return new DisplayRecoveryPolicy.ScaleMetrics(
                obj.getInt("iw"), obj.getInt("ih"),
                obj.getInt("w"), obj.getInt("h"),
                obj.getInt("idpi"), obj.getInt("dpi"));
    }

    private static Object wmService() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "window");
        if (binder == null) throw new IllegalStateException("WindowManagerService unavailable");
        return Class.forName(WMS + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static int currentUserId() {
        try {
            Object id = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            if (id instanceof Integer u && u >= 0) return u;
        } catch (Exception ignored) { }
        return 0;
    }

    private static DisplayRecoveryPolicy.ScaleMetrics readWmScale(Object wm, int displayId) {
        try {
            Point initSize = new Point();
            Point baseSize = new Point();
            wm.getClass().getMethod("getInitialDisplaySize", int.class, Point.class).invoke(wm, displayId, initSize);
            wm.getClass().getMethod("getBaseDisplaySize", int.class, Point.class).invoke(wm, displayId, baseSize);
            int initDpi = (int) wm.getClass().getMethod("getInitialDisplayDensity", int.class).invoke(wm, displayId);
            int baseDpi = (int) wm.getClass().getMethod("getBaseDisplayDensity", int.class).invoke(wm, displayId);
            if (initSize.x <= 0 || initSize.y <= 0 || initDpi <= 0 || baseDpi <= 0) return null;
            return new DisplayRecoveryPolicy.ScaleMetrics(
                    initSize.x, initSize.y,
                    baseSize.x > 0 ? baseSize.x : initSize.x,
                    baseSize.y > 0 ? baseSize.y : initSize.y,
                    initDpi, baseDpi);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void applyWmScale(Object wm, int displayId, int user,
                                     DisplayRecoveryPolicy.ScaleMetrics original,
                                     boolean sizeOwned, boolean dpiOwned) throws Exception {
        if (sizeOwned) {
            if (original.customSize()) {
                wm.getClass().getMethod("setForcedDisplaySize", int.class, int.class, int.class)
                        .invoke(wm, displayId, original.baseWidth(), original.baseHeight());
            } else {
                wm.getClass().getMethod("clearForcedDisplaySize", int.class).invoke(wm, displayId);
            }
        }
        if (dpiOwned) {
            if (original.customDpi()) {
                wm.getClass().getMethod("setForcedDisplayDensityForUser", int.class, int.class, int.class)
                        .invoke(wm, displayId, original.baseDpi(), user);
            } else {
                wm.getClass().getMethod("clearForcedDisplayDensityForUser", int.class, int.class)
                        .invoke(wm, displayId, user);
            }
        }
    }

    private static DisplayRecoveryPolicy.ScaleMetrics waitWmScale(Object wm, int displayId,
                                                                  DisplayRecoveryPolicy.ScaleMetrics original,
                                                                  boolean sizeOwned, boolean dpiOwned) {
        long deadline = SystemClock.elapsedRealtime() + 2_000L;
        do {
            DisplayRecoveryPolicy.ScaleMetrics after = readWmScale(wm, displayId);
            if (after != null && (!sizeOwned || after.sameSize(original))
                    && (!dpiOwned || after.baseDpi() == original.baseDpi())) {
                return after;
            }
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        return readWmScale(wm, displayId);
    }

    private record ScreenInfo(int id, int type, String identity, String physical) {
        boolean external() { return id > Display.DEFAULT_DISPLAY && (type == 2 || type == 3); }
    }

    private static List<ScreenInfo> listDisplays() {
        List<ScreenInfo> result = new ArrayList<>();
        try {
            Class<?> global = Class.forName(GLOBAL);
            Object instance = global.getMethod("getInstance").invoke(null);
            int[] ids = (int[]) global.getMethod("getDisplayIds", boolean.class).invoke(instance, false);
            for (int id : ids) {
                try {
                    Object info = global.getMethod("getDisplayInfo", int.class).invoke(instance, id);
                    if (info == null) continue;
                    int type = info.getClass().getField("type").getInt(info);
                    String unique = (String) info.getClass().getField("uniqueId").get(info);
                    Display display = (Display) global.getMethod("getRealDisplay", int.class).invoke(instance, id);
                    DeviceProductInfo product = display == null ? null : display.getDeviceProductInfo();
                    String pnp = product == null ? "" : Objects.toString(product.getManufacturerPnpId(), "");
                    String prod = product == null ? "" : Objects.toString(product.getProductId(), "");
                    String physical = "";
                    try {
                        Object address = info.getClass().getField("address").get(info);
                        if (address != null) {
                            String cls = address.getClass().getName();
                            if ("android.view.DisplayAddress$Physical".equals(cls)
                                    || "android.view.DisplayAddress$StablePhysical".equals(cls)) {
                                physical = Long.toUnsignedString((long) address.getClass()
                                        .getMethod("getPhysicalDisplayId").invoke(address));
                            }
                        }
                    } catch (Exception ignored) { }
                    if (physical.isEmpty() && unique != null && unique.startsWith("local:")) {
                        String val = unique.substring("local:".length());
                        if (val.matches("-?[0-9]{1,20}")) {
                            physical = Long.toUnsignedString(val.startsWith("-")
                                    ? Long.parseLong(val) : Long.parseUnsignedLong(val));
                        }
                    }
                    String identity = "";
                    if (unique != null && !unique.trim().isEmpty() && !unique.startsWith("virtual:")
                            && (type != 2 || (!pnp.isEmpty() && !prod.isEmpty()))) {
                        byte[] bytes = (unique + "|" + pnp + "|" + prod).getBytes(StandardCharsets.UTF_8);
                        StringBuilder hex = new StringBuilder(64);
                        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                            hex.append(Character.forDigit((b >>> 4) & 15, 16))
                                    .append(Character.forDigit(b & 15, 16));
                        }
                        identity = hex.toString();
                    }
                    result.add(new ScreenInfo(id, type, identity, physical));
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        return result;
    }

    private static ScreenInfo findUniqueExternal(List<ScreenInfo> screens, String identity) {
        if (identity == null || identity.isEmpty()) return null;
        ScreenInfo match = null;
        for (ScreenInfo s : screens) {
            if (s.external() && identity.equals(s.identity)) {
                if (match != null) return null;
                match = s;
            }
        }
        return match;
    }

    private static ScreenInfo phoneScreen(List<ScreenInfo> screens) {
        for (ScreenInfo s : screens) {
            if (s.id == Display.DEFAULT_DISPLAY && s.type == 1 && !s.physical.isEmpty()) return s;
        }
        return null;
    }

    private void ensureSafeDir() throws Exception {
        if (!directory.isDirectory()) throw new IllegalStateException("Invalid display recovery directory");
        if (!directory.getCanonicalFile().equals(directory)) throw new SecurityException("Unsafe recovery directory path");
        Os.chmod(directory.getPath(), 0700);
    }

    private JSONObject readJson(String name) throws Exception {
        File file = new File(directory, name);
        AtomicFile af = new AtomicFile(file);
        try {
            return new JSONObject(new String(af.readFully(), StandardCharsets.UTF_8));
        } catch (FileNotFoundException missing) {
            if (file.exists()) throw missing;
            return null;
        }
    }

    private void writeJson(String name, JSONObject data) throws Exception {
        AtomicFile af = new AtomicFile(new File(directory, name));
        var stream = af.startWrite();
        try {
            stream.write(data.toString().getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
            af.finishWrite(stream);
        } catch (Exception e) {
            af.failWrite(stream);
            throw e;
        }
    }

    private void deleteJson(String name) {
        new AtomicFile(new File(directory, name)).delete();
    }

    private static String shortId(String id) {
        return id == null || id.length() <= 8 ? String.valueOf(id) : id.substring(0, 8);
    }

    private static String describe(Exception e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : ": " + msg);
    }
}
