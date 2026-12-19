package com.nhb.sda;

import android.system.Os;
import android.util.AtomicFile;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import java.util.LinkedHashMap;
import java.util.Map;

final class RecoveryJournal {
    private final AtomicFile file;
    private final AtomicFile brightnessFile;
    private final AtomicFile samsungFile;
    private final AtomicFile pacingFile;
    private final AtomicFile externalPacingFile;
    private final AtomicFile externalPolicyFile;
    private final AtomicFile systemRefreshFile;
    private final AtomicFile phoneScaleFile;
    private final AtomicFile externalScaleFile;
    private final AtomicFile refreshModeFile;

    RecoveryJournal(String packageName) throws Exception {
        File directory = new File("/data/local/tmp", packageName + "-display-recovery");
        if (!directory.isDirectory() && !directory.mkdir()) throw new IllegalStateException("Không tạo được nhật ký phục hồi");
        if (!directory.getCanonicalFile().equals(directory)) throw new IllegalStateException("Đường dẫn phục hồi không hợp lệ");
        Os.chmod(directory.getPath(), 0700);
        file = new AtomicFile(new File(directory, "mode.json"));
        brightnessFile = new AtomicFile(new File(directory, "brightness.json"));
        samsungFile = new AtomicFile(new File(directory, "samsung.json"));
        pacingFile = new AtomicFile(new File(directory, "app-pacing.json"));
        externalPacingFile = new AtomicFile(new File(directory, "external-pacing.json"));
        externalPolicyFile = new AtomicFile(new File(directory, "external-policy.json"));
        systemRefreshFile = new AtomicFile(new File(directory, "system-refresh.json"));
        phoneScaleFile = new AtomicFile(new File(directory, "phone-scale.json"));
        externalScaleFile = new AtomicFile(new File(directory, "external-scale.json"));
        refreshModeFile = new AtomicFile(new File(directory, "refresh-mode.json"));
        new File(directory, "dex-session.json").delete();
    }

    record RefreshSession(String identity, RefreshMode mode, int targetHz, String timing) {}

    RefreshSession refreshSession() throws Exception {
        JSONObject data = read(refreshModeFile);
        if (data == null) return null;
        RefreshMode mode = RefreshMode.parseNullable(data.optString("mode", ""));
        if (mode == null || mode == RefreshMode.STANDARD) return null;
        return new RefreshSession(
                data.optString("identity", ""),
                mode,
                data.optInt("targetHz", 0),
                data.optString("timing", ""));
    }

    void saveRefreshSession(RefreshSession session) throws Exception {
        if (session == null || session.mode() == null || session.mode() == RefreshMode.STANDARD) {
            refreshModeFile.delete();
            return;
        }
        write(refreshModeFile, new JSONObject()
                .put("identity", session.identity() == null ? "" : session.identity())
                .put("mode", session.mode().name())
                .put("targetHz", session.targetHz())
                .put("timing", session.timing() == null ? "" : session.timing()));
    }

    record PhoneScale(String identity, int userId, PhoneScaleController.Config original) {}

    PhoneScale phoneScale() throws Exception {
        JSONObject data = read(phoneScaleFile);
        return data == null ? null : new PhoneScale(data.getString("display"), data.getInt("user"),
                new PhoneScaleController.Config(data.getInt("width"), data.getInt("height"), data.getInt("dpi")));
    }

    void clearPhoneScale() {
        phoneScaleFile.delete();
    }

    record Scale(int user, DexScaleController.Info original, DexScaleController.Info applied, DexScaleController.Info prior) {}

    Map<String, Scale> externalScales() throws Exception {
        var result = new LinkedHashMap<String, Scale>();
        var data = read(externalScaleFile);
        if (data == null) return result;
        for (var keys = data.keys(); keys.hasNext();) {
            var id = keys.next();
            var entry = data.getJSONObject(id);
            result.put(id, new Scale(entry.getInt("user"), readScale(entry.getJSONObject("original")),
                    readScale(entry.getJSONObject("applied")), readScale(entry.getJSONObject("prior"))));
        }
        return result;
    }

    void saveExternalScales(Map<String, Scale> scales) throws Exception {
        if (scales.isEmpty()) {
            externalScaleFile.delete();
            return;
        }
        var data = new JSONObject();
        for (var entry : scales.entrySet()) {
            var scale = entry.getValue();
            data.put(entry.getKey(), new JSONObject().put("user", scale.user())
                    .put("original", encodeScale(scale.original())).put("applied", encodeScale(scale.applied()))
                    .put("prior", encodeScale(scale.prior())));
        }
        write(externalScaleFile, data);
    }

    private static DexScaleController.Info readScale(JSONObject data) throws Exception {
        var info = new DexScaleController.Info(data.getInt("iw"), data.getInt("ih"), data.getInt("w"),
                data.getInt("h"), data.getInt("idpi"), data.getInt("dpi"));
        if (!info.valid()) throw new IllegalStateException("Invalid external display scale journal");
        return info;
    }

    private static JSONObject encodeScale(DexScaleController.Info info) throws Exception {
        return new JSONObject().put("iw", info.initWidth()).put("ih", info.initHeight()).put("w", info.baseWidth())
                .put("h", info.baseHeight()).put("idpi", info.initDpi()).put("dpi", info.baseDpi());
    }

    DisplaySafetyManager.State mode() throws Exception {
        JSONObject json = read(file);
        if (json == null) return null;
        return new DisplaySafetyManager.State(json.getString("display"), ModeSpec.parse(json.getString("baseline")),
                ModeSpec.parse(json.getString("confirmed")), ModeSpec.parse(json.getString("requested")),
                json.getString("token"), json.getLong("deadline"), json.getBoolean("rollback"),
                json.getBoolean("all"));
    }

    String qualcommSignature() throws Exception {
        JSONObject json = read(file);
        return json == null ? "" : json.optString("qualcommSignature", "");
    }

    void save(DisplaySafetyManager.State state, String qualcommSignature) throws Exception {
        if (state == null) {
            file.delete();
            return;
        }
        write(file, new JSONObject().put("display", state.identity()).put("baseline", encode(state.baseline()))
                .put("confirmed", encode(state.confirmed())).put("requested", encode(state.requested()))
                .put("token", state.token()).put("deadline", state.deadline())
                .put("rollback", state.rollback()).put("all", state.restoreAll())
                .put("qualcommSignature", qualcommSignature));
    }

    SamsungHighRefresh.Session samsung() throws Exception {
        JSONObject data = read(samsungFile);
        return data == null ? null : new SamsungHighRefresh.Session(data.getString("display"),
                ModeSpec.parse(data.getString("baseline")));
    }

    boolean samsungEnabled() throws Exception {
        JSONObject data = read(samsungFile);
        return data != null && data.optBoolean("enabled", true);
    }

    void saveSamsung(SamsungHighRefresh.Session trial, boolean enabled) throws Exception {
        if (trial == null) samsungFile.delete();
        else write(samsungFile, new JSONObject().put("display", trial.identity())
                .put("baseline", trial.baseline().encode()).put("enabled", enabled));
    }

    ExternalPacesetter.Backup externalPacing() throws Exception {
        JSONObject data = read(externalPacingFile);
        return data == null ? null : new ExternalPacesetter.Backup(data.getString("display"),
                data.getString("physical"), data.getInt("rate"));
    }

    void saveExternalPacing(ExternalPacesetter.Backup value) throws Exception {
        if (value == null) externalPacingFile.delete();
        else write(externalPacingFile, new JSONObject().put("display", value.identity())
                .put("physical", value.physical()).put("rate", value.rate()));
    }

    AppPacingController.Backup pacing() throws Exception {
        JSONObject data = read(pacingFile);
        if (data == null) return null;
        JSONObject previous = data.optJSONObject("beforeWired");
        return readPacing(data, previous == null ? null : readPacing(previous, null));
    }

    private static AppPacingController.Backup readPacing(JSONObject data, AppPacingController.Backup previous) throws Exception {
        return new AppPacingController.Backup(data.getString("display"), data.getString("panel"),
                AppPacingController.Policy.decode(data.getString("original")),
                AppPacingController.Policy.decode(data.getString("applied")), data.getInt("rate"),
                data.optString("wiredDisplay", ""), previous);
    }

    void savePacing(AppPacingController.Backup backup) throws Exception {
        if (backup == null) pacingFile.delete();
        else write(pacingFile, encodePacing(backup));
    }

    AppPacingController.Backup externalPolicy() throws Exception {
        JSONObject data = read(externalPolicyFile);
        return data == null ? null : readPacing(data, null);
    }

    void saveExternalPolicy(AppPacingController.Backup backup) throws Exception {
        if (backup == null) externalPolicyFile.delete();
        else write(externalPolicyFile, encodePacing(backup));
    }

    SystemRefreshPolicy.Backup systemRefresh() throws Exception {
        JSONObject data = read(systemRefreshFile);
        if (data == null) return null;
        return new SystemRefreshPolicy.Backup(
                data.optString("minRate", SystemRefreshPolicy.UNSET),
                data.optString("peakRate", SystemRefreshPolicy.UNSET),
                data.optString("samsungMode", SystemRefreshPolicy.UNSET),
                data.optInt("appliedHz", 0),
                data.optString("appliedSamsungMode", ""));
    }

    void saveSystemRefresh(SystemRefreshPolicy.Backup backup) throws Exception {
        if (backup == null) {
            systemRefreshFile.delete();
            return;
        }
        write(systemRefreshFile, new JSONObject()
                .put("minRate", backup.minRate())
                .put("peakRate", backup.peakRate())
                .put("samsungMode", backup.samsungMode())
                .put("appliedHz", backup.appliedHz())
                .put("appliedSamsungMode", backup.appliedSamsungMode()));
    }

    private static JSONObject encodePacing(AppPacingController.Backup backup) throws Exception {
        var data = new JSONObject().put("display", backup.externalIdentity())
                .put("panel", backup.panelPhysical()).put("original", backup.original().encode())
                .put("applied", backup.applied().encode()).put("rate", backup.appHz())
                .put("wiredDisplay", backup.wiredDisplay());
        if (backup.beforeWired() != null) data.put("beforeWired", encodePacing(backup.beforeWired()));
        return data;
    }

    record Light(String identity, float value, String source, Float applied, Float prior) {
        boolean owns(float current) {
            return applied != null && (same(current, applied) || prior != null && same(current, prior));
        }
        static boolean same(float a, float b) { return Math.abs(a - b) <= 0.001f; }
    }

    Map<String, Light> brightness() throws Exception {
        Map<String, Light> result = new LinkedHashMap<>();
        JSONObject json = read(brightnessFile);
        if (json == null) return result;
        if (json.has("display")) {
            var light = fromJson(json.getString("display"), json);
            result.put(light.identity(), light);
        } else {
            for (var keys = json.keys(); keys.hasNext();) {
                String id = keys.next();
                result.put(id, fromJson(id, json.getJSONObject(id)));
            }
        }
        return result;
    }

    private static Light fromJson(String id, JSONObject json) throws Exception {
        return new Light(id, (float) json.getDouble("value"), json.getString("source"),
                json.has("applied") ? (float) json.getDouble("applied") : null,
                json.has("prior") ? (float) json.getDouble("prior") : null);
    }

    void saveBrightness(Map<String, Light> states) throws Exception {
        if (states.isEmpty()) {
            brightnessFile.delete();
            return;
        }
        JSONObject json = new JSONObject();
        for (Light state : states.values()) json.put(state.identity(), new JSONObject()
                .put("value", state.value()).put("source", state.source())
                .put("applied", state.applied()).put("prior", state.prior()));
        write(brightnessFile, json);
    }

    private static String encode(ModeSpec mode) { return mode == null ? "" : mode.encode(); }

    private static JSONObject read(AtomicFile path) throws Exception {
        try {
            return new JSONObject(new String(path.readFully(), StandardCharsets.UTF_8));
        } catch (java.io.FileNotFoundException missing) {
            if (path.getBaseFile().exists()) throw missing;
            return null;
        }
    }

    private static void write(AtomicFile path, JSONObject data) throws Exception {
        var stream = path.startWrite();
        try {
            stream.write(data.toString().getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
            path.finishWrite(stream);
        } catch (Exception error) {
            path.failWrite(stream);
            throw error;
        }
    }
}
