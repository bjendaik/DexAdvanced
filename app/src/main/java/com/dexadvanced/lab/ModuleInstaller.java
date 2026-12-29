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
        request(context, spec, ModulePackageChange.Action.INSTALL, null, false);
    }

    static void install(Context context, ModuleRegistry.Spec spec, String preferredVersion, boolean devChannel) {
        request(context, spec, ModulePackageChange.Action.INSTALL, preferredVersion, devChannel);
    }

    static void updateSplit(Context context, ModuleRegistry.Spec spec, String version) {
        request(context, spec, ModulePackageChange.Action.SPLIT_UPDATE, version, false);
    }

    static void updateSplit(Context context, ModuleRegistry.Spec spec, String version, boolean devChannel) {
        request(context, spec, ModulePackageChange.Action.SPLIT_UPDATE, version, devChannel);
    }

    static synchronized void installBatch(Context context, List<String> moduleIds) {
        Context c = context.getApplicationContext();
        if (busy(c) || moduleIds.isEmpty()) return;
        Set<String> alreadyInstalled = ModuleRegistry.installedIds(c);
        List<ModuleRegistry.Spec> targets = new ArrayList<>();
        for (String id : moduleIds) {
            if (alreadyInstalled.contains(id)) continue;
            ModuleRegistry.Spec spec = ModuleRegistry.find(c, id);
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
                var index = ModuleCatalog.fetchModuleIndex(c);
                Map<String, ModuleCatalog.InstallOffer> entries = new LinkedHashMap<>();
                long totalBytes = 0L;
                for (ModuleRegistry.Spec spec : missing) {
                    var offer = ModuleCatalog.chooseInstall(c, snapshot, index, signer, spec);
                    entries.put(spec.id, offer);
                    totalBytes += offer.entry().size;
                }
                Map<String, File> splitFiles = new LinkedHashMap<>();
                long completedBytes = 0L;
                for (ModuleRegistry.Spec spec : missing) {
                    ModulePackageChange.ensureRunning();
                    var offer = entries.get(spec.id);
                    File staged = File.createTempFile("dex-split-" + spec.id + "-", ".apk", c.getCacheDir());
                    stagedFiles.add(staged);
                    final long baseBytes = completedBytes;
                    final long sumBytes = Math.max(totalBytes, 1L);
                    ModuleCatalog.downloadOffer(c, offer, staged, percent -> {
                        long bytes = baseBytes + offer.entry().size * percent / 100L;
                        ModulePackageChange.downloadProgress((int) ((100L * bytes) / sumBytes));
                    });
                    completedBytes += offer.entry().size;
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
        request(context, spec, ModulePackageChange.Action.REMOVE, null, false);
    }

    private static synchronized void request(Context context, ModuleRegistry.Spec spec,
                                             ModulePackageChange.Action action, String version, boolean devChannel) {
        Context c = context.getApplicationContext();
        if (busy(c)) return;
        if (!ModulePackageChange.begin(action, spec.id, spec.title(c))) return;
        boolean remove = action == ModulePackageChange.Action.REMOVE;
        boolean update = action == ModulePackageChange.Action.SPLIT_UPDATE;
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
                Set<String> installed = ModuleRegistry.installedIds(c);
                if (installed.contains(spec.id) != (remove || update)) {
                    throw new IOException("Installed split state changed: " + spec.id);
                }
                if (!remove && !update) {
                    List<String> missingDeps = spec.missingDependencies(installed);
                    if (!missingDeps.isEmpty()) {
                        throw new IllegalStateException(c.getString(
                                R.string.z_module_missing_dependencies, String.join(", ", missingDeps)));
                    }
                }
                ModuleCatalog.InstallOffer offer = null;
                CatalogPolicy.ModuleRevision previous = null;
                ModuleRegistry.Spec effective = spec;
                if (!remove) {
                    if (devChannel && !ExperimentalMode.INSTANCE.enabled(c)) {
                        throw new IOException("Developer mode is disabled");
                    }
                    var dual = ModuleCatalog.fetchDualModuleIndex(c);
                    ModuleRegistry.Spec found = ModuleRegistry.find(c, spec.id);
                    if (found != null) effective = found;
                    if (update) {
                        previous = ModuleRegistry.installedRevision(c, effective.id);
                        if (previous == null) {
                            throw new IOException("Installed module version cannot be verified");
                        }
                        var cachedBaseline = ModuleCatalog.cachedCurrentBuildCatalog(c);
                        offer = devChannel
                                ? ModuleCatalog.devOffer(c, cachedBaseline, dual, effective, previous)
                                : ModuleCatalog.stableOffer(c, cachedBaseline, dual, effective, previous);
                        if (offer == null && !devChannel && ExperimentalMode.INSTANCE.enabled(c)) {
                            // Backward compatibility for callers passing a DEV version without explicit devChannel flag.
                            offer = ModuleCatalog.devOffer(c, cachedBaseline, dual, effective, previous);
                        }
                        if (offer == null || (version != null && !offer.entry().version.equals(version))) {
                            throw new IOException("The selected module update is no longer available");
                        }
                    } else {
                        var baseline = ModuleCatalog.fetchCurrentBuildCatalog(c);
                        String signer = ModuleCatalog.installedSigner(c);
                        if (devChannel || version != null) {
                            offer = ModuleCatalog.chooseInstallForChannel(c, baseline, dual, signer, effective, version, devChannel);
                        } else {
                            var stable = ModuleCatalog.stableOffer(c, baseline, dual, effective, null);
                            if (stable != null) {
                                offer = ModuleCatalog.chooseInstallForChannel(c, baseline, dual, signer, effective, stable.entry().version, false);
                            } else {
                                offer = ModuleCatalog.chooseInstall(c, baseline, dual.stable(), signer, effective);
                            }
                        }
                    }
                    staged = File.createTempFile("lab-split-", ".apk", c.getCacheDir());
                    ModuleCatalog.downloadOffer(c, offer, staged, ModulePackageChange::downloadProgress);
                    ModulePackageChange.downloadProgress(null);
                }
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_INHERIT_EXISTING);
                params.setAppPackageName(c.getPackageName());
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                if (!remove && !update && Build.VERSION.SDK_INT >= 34) params.setDontKillApp(true);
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
                    Intent callback = ModulePackageChange.callback(c, InstallStatusReceiver.MODULE_ACTION, installed);
                    PendingIntent status = PendingIntent.getBroadcast(c, sessionId, callback,
                             PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    if (!c.getPackageManager().canRequestPackageInstalls()) {
                        throw new SecurityException(c.getString(R.string.module_install_permission));
                    }
                    ModulePackageChange.startCommit();
                    // Android 14+ keeps the running process when adding a split in inherit mode.
                    // Removal and replacement can stop the whole process and still require cleanup.
                    if (remove) ModulePackageChange.prepareRemoval(c, spec.id);
                    else if (update) {
                        ModulePackageChange.prepareUpdate(c, spec.id);
                        boolean experimentalNow = ExperimentalMode.INSTANCE.enabled(c);
                        boolean isPreview = offer.entry().releaseState != ModuleReleaseState.STABLE;
                        if (!previous.equals(ModuleRegistry.installedRevision(c, spec.id)) ||
                                (isPreview && !experimentalNow) ||
                                !ModuleVersion.newer(offer.entry().version, previous.version()) ||
                                !ModuleVersion.permitsReplacement(previous.releaseState(), offer.entry().releaseState, experimentalNow)) {
                            throw new IOException("Module or release policy changed during update");
                        }
                        ModulePackageChange.expectSplit(offer.entry().version, offer.entry().sha256);
                    }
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
