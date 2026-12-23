package com.dexadvanced.shizuku;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DeviceProductInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** One Base-resident shell owner for the logical size and density of a confirmed DeX display. */
public final class DexSessionScaleService extends IDexSessionScale.Stub {
    private final int ownerUid;
    private final Handler handler;
    private final File path;
    private final Context context;
    private IBinder shizuku;
    private long inactiveSince = -1;
    private static final String TAG = "LabDexSessionScale";
    private final IBinder.DeathRecipient serverDied = () -> handlerForDeath();
    private final Runnable tick = this::tick;

    public DexSessionScaleService(Context context) {
        this.context = context;
        ownerUid = context.getApplicationInfo().uid;
        path = new File("/data/local/tmp/" + context.getPackageName() + "-dex-session", "scale.json");
        HandlerThread thread = new HandlerThread("lab-dex-session");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    private void authorize() {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) throw new SecurityException();
    }

    @Override public Bundle applyScale(int id, String expectedDisplay, int width, int height, int density, IBinder server) {
        authorize();
        return run(() -> {
            observeServer(server);
            SamsungDexSession.State state = SamsungDexSession.state();
            Bundle result = new Bundle();
            result.putBoolean("handled", state != SamsungDexSession.State.ENDED);
            if (state == SamsungDexSession.State.ENDED) return result;
            if (state != SamsungDexSession.State.ACTIVE) return result;
            Target target = Target.read(id);
            if (!target.isDesktop() || !target.key().equals(expectedDisplay)) return result;
            ScaleAccess window = new ScaleAccess();
            int user = ScaleAccess.userId();
            JSONObject journal = read();
            if (journal != null && bootChanged(journal)) requestRestore(journal);
            if ((width == 0) != (height == 0) || width < 0 || height < 0 || density < 0) {
                throw new IllegalArgumentException("Invalid display scale");
            }
            if (journal != null && (!journal.getString("display").equals(target.key()) || journal.getInt("user") != user)) {
                throw new IllegalStateException("An earlier display scale is still awaiting recovery");
            }
            if (journal != null && (journal.getBoolean("restore") || width == 0 && height == 0 && density == 0)) {
                restore(journal);
                if (read() != null) return result;
                if (width != 0 || height != 0 || density != 0) return result;
            } else {
                Metrics original = window.read(id, true);
                Metrics current = window.read(id, false);
                Metrics applied = new Metrics(width == 0 ? original.width : clamp(width, 640, 7680),
                        height == 0 ? original.height : clamp(height, 480, 4320),
                        density == 0 ? original.density : clamp(density, 96, 640));
                Metrics baseline = journal == null ? current : Metrics.read(journal.getJSONObject("baseline"));
                if (journal != null) {
                    Metrics previous = Metrics.read(journal.getJSONObject("applied"));
                    baseline = new Metrics(current.sameSize(previous) ? baseline.width : current.width,
                            current.sameSize(previous) ? baseline.height : current.height,
                            current.density == previous.density ? baseline.density : current.density);
                }
                JSONObject pending = new JSONObject().put("display", target.key()).put("user", user)
                        .put("baseline", baseline.json()).put("applied", applied.json())
                        .put("prior", current.json()).put("verified", false)
                        .put("restore", false).put("boot", bootCount());
                if (journal == null && width == 0 && height == 0 && density == 0) {
                    result.putBoolean("ok", true);
                    return result;
                }
                write(pending);
                try {
                    window.set(id, user, applied, original, true, true);
                    if (!window.read(id, false).equals(applied)) throw new IllegalStateException("Unverified scale change");
                    write(pending.put("verified", true));
                } catch (Exception error) {
                    requestRestore(pending);
                    throw error;
                }
            }
            result.putBoolean("ok", true);
            return result;
        });
    }

    @Override public boolean reconcile(IBinder server, boolean restoreNow) {
        authorize();
        return run(() -> {
            observeServer(server);
            JSONObject journal = read();
            if (restoreNow && journal != null) requestRestore(journal);
            reconcile();
            return read() != null;
        });
    }

    @Override public boolean discardDisconnected(IBinder server) {
        authorize();
        return run(() -> {
            observeServer(server);
            JSONObject journal = read();
            if (journal == null) return false;
            requestRestore(journal);
            reconcile();
            journal = read();
            if (journal == null) return false;
            int user = journal.getInt("user");
            boolean targetConnected = user == ScaleAccess.userId() && Target.find(journal.getString("display")) >= 0;
            if (DisplayRecoveryPolicy.canDiscardDisconnectedEntry(targetConnected, user == ScaleAccess.userId())) {
                journalFile().delete();
                File parent = path.getParentFile();
                if (parent != null && parent.isDirectory()) {
                    String[] files = parent.list();
                    if (files != null && files.length == 0) parent.delete();
                }
                return false;
            }
            return true;
        });
    }

    private <T> T run(Callable<T> operation) {
        var task = new FutureTask<T>(() -> {
            try { return operation.call(); }
            finally { schedule(); }
        });
        handler.post(task);
        try {
            return task.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted DeX scale operation", error);
        } catch (Exception error) {
            throw new IllegalStateException("DeX scale operation did not complete", error);
        }
    }

    private void observeServer(IBinder server) throws Exception {
        if (server == null || !server.isBinderAlive()) throw new IllegalStateException("Shizuku unavailable");
        if (Objects.equals(shizuku, server)) return;
        if (shizuku != null) shizuku.unlinkToDeath(serverDied, 0);
        server.linkToDeath(serverDied, 0);
        shizuku = server;
    }

    private void handlerForDeath() {
        handler.post(() -> {
            try {
                JSONObject journal = read();
                if (journal != null) requestRestore(journal);
            } catch (Exception error) {
                Log.w(TAG, "Could not mark DeX scale for recovery", error);
            }
            tick();
        });
    }

    private void tick() {
        try { reconcile(); }
        catch (Exception | LinkageError error) { Log.w(TAG, "DeX scale still needs recovery", error); }
        finally { schedule(); }
    }

    private void schedule() {
        handler.removeCallbacks(tick);
        if (path.exists()) handler.postDelayed(tick, 2500);
    }

    private void reconcile() throws Exception {
        JSONObject journal = read();
        if (journal == null) return;
        if (bootChanged(journal) || !journal.optBoolean("verified")) requestRestore(journal);
        if (SamsungDexSession.state() != SamsungDexSession.State.ENDED) inactiveSince = -1;
        else if (inactiveSince < 0) inactiveSince = SystemClock.elapsedRealtime();
        if (inactiveSince >= 0 && SystemClock.elapsedRealtime() - inactiveSince >= 3000) {
            requestRestore(journal);
        }
        if (journal.getBoolean("restore")) restore(journal);
    }

    private int bootCount() {
        try { return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1); }
        catch (RuntimeException error) { return -1; }
    }

    private boolean bootChanged(JSONObject journal) {
        int boot = bootCount();
        int recorded = journal.optInt("boot", -1);
        return boot >= 0 && recorded >= 0 && boot != recorded;
    }

    private void requestRestore(JSONObject journal) throws Exception {
        if (!journal.getBoolean("restore")) write(journal.put("restore", true));
    }

    private void restore(JSONObject journal) throws Exception {
        int user = journal.getInt("user");
        if (user != ScaleAccess.userId()) return;
        int id = Target.find(journal.getString("display"));
        if (id < 0) return; // WMS may retain overrides against an unplugged display's stable identity.
        ScaleAccess window = new ScaleAccess();
        Metrics baseline = Metrics.read(journal.getJSONObject("baseline"));
        Metrics applied = Metrics.read(journal.getJSONObject("applied"));
        Metrics current = window.read(id, false);
        Metrics prior = journal.optBoolean("verified") ? applied : Metrics.read(journal.getJSONObject("prior"));
        boolean sizeOwned = current.sameSize(applied) || current.sameSize(prior);
        boolean densityOwned = current.density == applied.density || current.density == prior.density;
        window.set(id, user, baseline, window.read(id, true), sizeOwned, densityOwned);
        Metrics restored = window.read(id, false);
        if ((sizeOwned && !restored.sameSize(baseline)) || (densityOwned && restored.density != baseline.density)) {
            throw new IllegalStateException("Original display scale could not be verified");
        }
        journalFile().delete();
    }

    private AtomicFile journalFile() throws Exception {
        File directory = path.getParentFile();
        if (!directory.isDirectory() && !directory.mkdir()) throw new IllegalStateException("Missing journal directory");
        if (!directory.equals(directory.getCanonicalFile()) || !path.equals(path.getCanonicalFile())) {
            throw new SecurityException("Invalid scale journal path");
        }
        Os.chmod(directory.getPath(), 0700);
        return new AtomicFile(path);
    }

    private JSONObject read() throws Exception {
        try { return new JSONObject(new String(journalFile().readFully(), StandardCharsets.UTF_8)); }
        catch (FileNotFoundException error) {
            if (path.exists()) throw error;
            return null;
        }
    }

    private void write(JSONObject state) throws Exception {
        AtomicFile file = journalFile();
        var stream = file.startWrite();
        try {
            stream.write(state.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (Exception error) {
            file.failWrite(stream);
            throw error;
        }
    }

    @Override public void destroy() {
        int caller = Binder.getCallingUid();
        if (Process.myUid() != 2000 || (caller != ownerUid && caller != 2000)) throw new SecurityException();
        handlerForDeath();
        handler.post(() -> Process.killProcess(Process.myPid()));
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }

    private record Metrics(int width, int height, int density) {
        boolean sameSize(Metrics other) { return width == other.width && height == other.height; }
        JSONObject json() throws Exception { return new JSONObject().put("w", width).put("h", height).put("dpi", density); }
        static Metrics read(JSONObject data) throws Exception {
            return new Metrics(data.getInt("w"), data.getInt("h"), data.getInt("dpi"));
        }
    }

    private record Target(int type, int stack, int defaultStack, String key) {
        private static final Class<?>[] INT = {int.class};

        boolean isDesktop() {
            return (type == 2 || type == 3) && stack != defaultStack && !key.isBlank();
        }

        static Target read(int id) throws Exception {
            if (id <= 0) throw new IllegalArgumentException("Expected a secondary display");
            Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object manager = global.getMethod("getInstance").invoke(null);
            Method read = global.getMethod("getDisplayInfo", INT);
            Object info = read.invoke(manager, id);
            Object primary = read.invoke(manager, 0);
            if (info == null || primary == null) throw new IllegalStateException("Display is not available");
            Class<?> type = info.getClass();
            int transport = type.getField("type").getInt(info);
            int stack = type.getField("layerStack").getInt(info);
            int defaultStack = type.getField("layerStack").getInt(primary);
            String unique = (String) type.getField("uniqueId").get(info);
            android.view.Display display = (android.view.Display) global.getMethod("getRealDisplay", INT)
                    .invoke(manager, id);
            DeviceProductInfo product = display == null ? null : display.getDeviceProductInfo();
            String pnp = product == null ? "" : Objects.toString(product.getManufacturerPnpId(), "");
            String productId = product == null ? "" : Objects.toString(product.getProductId(), "");
            String key = "";
            if (unique != null && !unique.isBlank() && !unique.startsWith("virtual:")
                    && (transport == 3 || transport == 2 && !pnp.isEmpty() && !productId.isEmpty())) {
                byte[] bytes = (unique + "|" + pnp + "|" + productId).getBytes(StandardCharsets.UTF_8);
                var hex = new StringBuilder(64);
                for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                    hex.append(Character.forDigit((value >>> 4) & 15, 16))
                            .append(Character.forDigit(value & 15, 16));
                }
                key = hex.toString();
            }
            return new Target(transport, stack, defaultStack, key);
        }

        static int find(String key) throws Exception {
            Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object manager = global.getMethod("getInstance").invoke(null);
            int[] ids = (int[]) global.getMethod("getDisplayIds", boolean.class).invoke(manager, false);
            int match = -1;
            for (int id : ids) {
                if (id <= 0) continue;
                try {
                    if (!read(id).key.equals(key)) continue;
                    if (match != -1) return -1;
                    match = id;
                }
                catch (Exception ignored) { /* A display may disappear between enumeration and inspection. */ }
            }
            return match;
        }
    }

    private static final class ScaleAccess {
        private final Class<?> api = Class.forName("android.view.IWindowManager");
        private final Object window;
        private static final Class<?> INT = int.class;

        ScaleAccess() throws Exception {
            IBinder service = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            window = Class.forName(api.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, service);
        }

        static int userId() throws Exception {
            return (int) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
        }

        Metrics read(int id, boolean initial) throws Exception {
            String kind = initial ? "Initial" : "Base";
            var size = new Point();
            api.getMethod("get" + kind + "DisplaySize", INT, Point.class).invoke(window, id, size);
            int density = (int) api.getMethod("get" + kind + "DisplayDensity", INT).invoke(window, id);
            if (size.x <= 0 || size.y <= 0 || density <= 0) throw new IllegalStateException("Unknown display metrics");
            return new Metrics(size.x, size.y, density);
        }

        void set(int id, int user, Metrics metrics, Metrics defaults, boolean size, boolean density) throws Exception {
            if (size) {
                if (metrics.sameSize(defaults)) api.getMethod("clearForcedDisplaySize", INT).invoke(window, id);
                else api.getMethod("setForcedDisplaySize", INT, INT, INT).invoke(window, id, metrics.width, metrics.height);
            }
            if (density) {
                if (metrics.density == defaults.density) {
                    api.getMethod("clearForcedDisplayDensityForUser", INT, INT).invoke(window, id, user);
                } else {
                    api.getMethod("setForcedDisplayDensityForUser", INT, INT, INT).invoke(window, id, metrics.density, user);
                }
            }
        }
    }
}
