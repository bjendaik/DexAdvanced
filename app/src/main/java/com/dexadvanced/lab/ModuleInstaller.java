package com.dexadvanced.lab;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import com.dexadvanced.sdk.CoreServices;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ModuleInstaller {
    private static final long MAX_APK = CatalogPolicy.MAX_APK;
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static volatile boolean working;
    private static volatile int finishedSessionId = -1;

    private ModuleInstaller() {}

    static boolean busy(Context c) {
        if (working || CoreServices.packageChange().isActive()) return true;
        return ModulePackageChange.hasActiveCommittedSession(c, finishedSessionId);
    }

    static void sessionFinished(Context context, int sessionId) {
        finishedSessionId = sessionId;
        ModulePackageChange.finished(context, sessionId);
    }

    static void install(Context context, ModuleRegistry.Spec spec) {
        request(context, spec, false);
    }

    static synchronized void installBatch(Context context, List<String> moduleIds) {
        Context c = context.getApplicationContext();
        if (busy(c) || moduleIds.isEmpty()) return;
        Set<String> alreadyInstalled = ModuleRegistry.installedIds(c);
        List<ModuleRegistry.Spec> targets = new ArrayList<>();
        for (String id : moduleIds) {
            if (alreadyInstalled.contains(id)) continue;
            ModuleRegistry.Spec spec = ModuleRegistry.find(id);
            if (spec != null) targets.add(spec);
        }
        if (targets.isEmpty()) return;
        if (targets.size() == 1) {
            install(c, targets.get(0));
            return;
        }
        if (!ModulePackageChange.begin(
                ModulePackageChange.Action.INSTALL, null, c.getString(R.string.migration_batch_title))) return;
        working = true;
        WORK.execute(() -> {
            List<File> stagedFiles = new ArrayList<>();
            PackageInstaller pi = c.getPackageManager().getPackageInstaller();
            int sessionId = -1;
            boolean committed = false;
            Throwable failure = null;
            try {
                ModulePackageChange.ensureRunning();
                if (!c.getPackageManager().canRequestPackageInstalls())
                    throw new SecurityException("Package install permission is unavailable");
                if (!ModuleRegistry.HOST.equals(c.getPackageName()))
                    throw new SecurityException("Không phải DeX Advanced.");
                Set<String> currentInstalled = ModuleRegistry.installedIds(c);
                List<ModuleRegistry.Spec> missing = new ArrayList<>();
                for (ModuleRegistry.Spec spec : targets) {
                    if (!currentInstalled.contains(spec.id)) missing.add(spec);
                }
                if (missing.isEmpty()) {
                    ModulePackageChange.end();
                    return;
                }
                ModuleCatalog.CatalogSnapshot snapshot = ModuleCatalog.fetchCurrentBuildCatalog(c, true);
                String signer = ModuleCatalog.installedSigner(c);
                Map<String, ModuleCatalog.Entry> entries = new LinkedHashMap<>();
                long totalBytes = 0L;
                for (ModuleRegistry.Spec spec : missing) {
                    ModuleCatalog.Entry entry = ModuleCatalog.verifyInstallableEntry(c, snapshot, signer, spec);
                    entries.put(spec.id, entry);
                    totalBytes += entry.size;
                }
                Map<String, File> splitFiles = new LinkedHashMap<>();
                long completedBytes = 0L;
                for (ModuleRegistry.Spec spec : missing) {
                    ModulePackageChange.ensureRunning();
                    ModuleCatalog.Entry entry = entries.get(spec.id);
                    File staged = File.createTempFile("dex-split-" + spec.id + "-", ".apk", c.getCacheDir());
                    stagedFiles.add(staged);
                    final long baseBytes = completedBytes;
                    final long sumBytes = Math.max(totalBytes, 1L);
                    ModuleCatalog.downloadFromSnapshot(c, snapshot, signer, spec, staged, percent -> {
                        long bytes = baseBytes + entry.size * percent / 100L;
                        ModulePackageChange.downloadProgress((int) ((100L * bytes) / sumBytes));
                    });
                    completedBytes += entry.size;
                    splitFiles.put(spec.id, staged);
                }
                ModulePackageChange.downloadProgress(null);
                ModulePackageChange.ensureRunning();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_INHERIT_EXISTING);
                params.setAppPackageName(c.getPackageName());
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                if (Build.VERSION.SDK_INT >= 34) params.setDontKillApp(true);
                sessionId = pi.createSession(params);
                try (PackageInstaller.Session session = pi.openSession(sessionId)) {
                    for (Map.Entry<String, File> item : splitFiles.entrySet()) {
                        File staged = item.getValue();
                        try (InputStream in = new FileInputStream(staged);
                             OutputStream out = session.openWrite(item.getKey() + ".apk", 0, staged.length())) {
                            copy(in, out);
                            session.fsync(out);
                        }
                    }
                    Intent callback = ModulePackageChange.callback(c, InstallStatusReceiver.MODULE_ACTION, currentInstalled);
                    callback.putStringArrayListExtra(InstallStatusReceiver.EXTRA_PIN_MODULES, new ArrayList<>(splitFiles.keySet()));
                    PendingIntent status = PendingIntent.getBroadcast(c, sessionId, callback,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    if (!c.getPackageManager().canRequestPackageInstalls()) {
                        throw new SecurityException(c.getString(R.string.module_install_permission));
                    }
                    ModulePackageChange.startCommit();
                    if (Build.VERSION.SDK_INT < 34) ModulePackageChange.prepare(c);
                    ModulePackageChange.submitting(c, sessionId);
                    session.commit(status.getIntentSender());
                    committed = true;
                }
            } catch (Exception | LinkageError e) {
                failure = e;
            } finally {
                if (sessionId != -1 && !committed) {
                    try { pi.abandonSession(sessionId); } catch (RuntimeException ignored) {}
                }
                for (File f : stagedFiles) {
                    if (f != null) f.delete();
                }
                if (!committed) {
                    if (failure != null) ModulePackageChange.fail(c, failure);
                    if (sessionId != -1) ModulePackageChange.finished(c, sessionId);
                    ModulePackageChange.end();
                }
                working = false;
                InstallStatusReceiver.refresh();
            }
        });
    }

    static void remove(Context context, ModuleRegistry.Spec spec) {
        request(context, spec, true);
    }

    private static synchronized void request(Context context, ModuleRegistry.Spec spec, boolean remove) {
        Context c = context.getApplicationContext();
        if (busy(c)) return;
        if (!ModulePackageChange.begin(
                remove ? ModulePackageChange.Action.REMOVE : ModulePackageChange.Action.INSTALL,
                spec.id, c.getString(spec.titleRes))) return;
        working = true;
        WORK.execute(() -> {
            File staged = null;
            PackageInstaller pi = c.getPackageManager().getPackageInstaller();
            int sessionId = -1;
            boolean committed = false;
            Throwable failure = null;
            try {
                ModulePackageChange.ensureRunning();
                if (!c.getPackageManager().canRequestPackageInstalls())
                    throw new SecurityException("Package install permission is unavailable");
                if (!ModuleRegistry.HOST.equals(c.getPackageName()))
                    throw new SecurityException("Không phải DeX Advanced.");
                if (remove && !ModuleRegistry.installed(c, spec)) throw new IOException("Module chưa cài.");
                if (!remove && ModuleRegistry.installed(c, spec)) throw new IOException("Module đã cài.");
                if (!remove) {
                    staged = File.createTempFile("lab-split-", ".apk", c.getCacheDir());
                    ModuleCatalog.download(c, spec, staged, ModulePackageChange::downloadProgress);
                    ModulePackageChange.downloadProgress(null);
                }
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_INHERIT_EXISTING);
                params.setAppPackageName(c.getPackageName());
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                if (!remove && Build.VERSION.SDK_INT >= 34) params.setDontKillApp(true);
                sessionId = pi.createSession(params);
                try (PackageInstaller.Session session = pi.openSession(sessionId)) {
                    if (remove) {
                        session.removeSplit(spec.id);
                    } else {
                        try (InputStream in = new FileInputStream(staged);
                             OutputStream out = session.openWrite(spec.id + ".apk", 0, staged.length())) {
                            copy(in, out);
                            session.fsync(out);
                        }
                    }
                    Intent callback = ModulePackageChange.callback(c, InstallStatusReceiver.MODULE_ACTION);
                    PendingIntent status = PendingIntent.getBroadcast(c, sessionId, callback,
                             PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    if (!c.getPackageManager().canRequestPackageInstalls()) {
                        throw new SecurityException(c.getString(R.string.module_install_permission));
                    }
                    ModulePackageChange.startCommit();
                    // Android 14+ keeps the running process when adding a split in inherit mode.
                    // Removal and replacement can stop the whole process and still require cleanup.
                    if (remove) ModulePackageChange.prepareRemoval(c, spec.id);
                    else if (Build.VERSION.SDK_INT < 34) ModulePackageChange.prepare(c);
                    ModulePackageChange.submitting(c, sessionId);
                    session.commit(status.getIntentSender());
                    committed = true;
                }
            } catch (Exception | LinkageError e) {
                failure = e;
            } finally {
                if (sessionId != -1 && !committed) {
                    try { pi.abandonSession(sessionId); } catch (RuntimeException ignored) {}
                }
                if (staged != null) staged.delete();
                if (!committed) {
                    if (failure != null) ModulePackageChange.fail(c, failure);
                    if (sessionId != -1) ModulePackageChange.finished(c, sessionId);
                    ModulePackageChange.end();
                }
                working = false;
                InstallStatusReceiver.refresh();
            }
        });
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[32768];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > MAX_APK) throw new IOException("APK vượt giới hạn kích thước cho phép.");
            out.write(buffer, 0, n);
        }
    }
}
