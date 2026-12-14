package com.dexadvanced.multimonitor;

import android.os.Process;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/** ADB-only helper for the pointer journal left by Lab RC5/RC6. Never installed in the app. */
public final class MultiMonitorLegacyRecovery {
    private static final String PACKAGE = "com.dexadvanced.app.lab";
    private static final String DAEMON = PACKAGE + ":multi_monitor";
    private static final File DIRECTORY = new File("/data/local/tmp", PACKAGE + "-multimonitor-recovery");

    public static void main(String[] args) throws Exception {
        if (Process.myUid() != 2000 || args.length != 1 || !("inspect".equals(args[0]) || "apply".equals(args[0]))) {
            throw new IllegalStateException("Expected the ADB shell and inspect or apply");
        }
        if (!DIRECTORY.getCanonicalFile().equals(DIRECTORY)) {
            throw new IllegalStateException("Unexpected Multi Monitor recovery directory");
        }
        var pointer = new File(DIRECTORY, "pointer-recovery.json");
        var wireless = new File(DIRECTORY, "wireless-display");
        if ("inspect".equals(args[0])) {
            System.out.println("Pointer journal: " + PointerLayoutStore.atomicFilePresent(pointer)
                    + "; Wireless Display journal: " + PointerLayoutStore.atomicFilePresent(wireless)
                    + "; Multi Monitor daemon running: " + (daemonPid() != 0));
            return;
        }
        var store = new PointerLayoutStore(PACKAGE);
        var lockPath = new File(DIRECTORY, "legacy-recovery.lock").toPath();
        try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IllegalStateException("Another Lab pointer recovery is running");
            recover(store, pointer, wireless);
        }
    }

    private static void recover(PointerLayoutStore store, File pointer, File wireless) throws Exception {
        if (PointerLayoutStore.atomicFilePresent(wireless)) {
            throw new IllegalStateException("Wireless Display recovery is still pending; finish it in Lab first");
        }
        int pid = daemonPid();
        MiracastPlatform platform = null;
        if (PointerLayoutStore.atomicFilePresent(pointer) || pid != 0) {
            platform = new MiracastPlatform();
            requireIdleWireless(platform);
        }
        // Both installed versions honor this marker before applying saved profiles.
        store.pauseRestore();
        if (!store.isRestorePaused()) throw new IllegalStateException("Could not pause old saved-profile work");
        if (pid != 0) {
            requireIdleWireless(platform);
            if (pid != daemonPid() || PointerLayoutStore.atomicFilePresent(wireless)) {
                throw new IllegalStateException("Multi Monitor work changed; close its controls and retry");
            }
            Os.kill(pid, OsConstants.SIGTERM);
            for (int retry = 0; retry < 10 && daemonPid() == pid; retry++) Thread.sleep(100);
        }
        requireQuiescent(store, wireless);
        var ownership = store.ownership();
        if (ownership != null) {
            if (platform == null) throw new IllegalStateException("The pointer journal changed during preparation");
            var result = PointerLayout.recoverOwned(platform, ownership);
            if (!result.complete()) throw new IllegalStateException(result.detail());
            requireQuiescent(store, wireless);
            store.saveOwnership(null);
            System.out.println(result.state() + ": " + result.detail());
        }
        requireQuiescent(store, wireless);
        if (PointerLayoutStore.atomicFilePresent(pointer)) throw new IllegalStateException("Pointer recovery files are still present");
        System.out.println("No pointer journal remains. Saved profiles were preserved. Retry the normal OTA in Lab.");
    }

    private static void requireQuiescent(PointerLayoutStore store, File wireless) throws Exception {
        if (daemonPid() != 0 || PointerLayoutStore.atomicFilePresent(wireless) || !store.isRestorePaused()) {
            throw new IllegalStateException("Multi Monitor restarted or started Wireless Display work; stop and retry");
        }
    }

    private static void requireIdleWireless(MiracastPlatform platform) throws Exception {
        var status = platform.status();
        if (status.scan() != 0 || status.activeState() != MiracastPlatform.WFD_IDLE || status.active() != null
                || platform.screens().stream().anyMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI)) {
            throw new IllegalStateException("Wireless Display is active; end that work normally before pointer recovery");
        }
    }

    private static int daemonPid() throws Exception {
        var listing = new ProcessBuilder("/system/bin/ps", "-A", "-o", "UID,PID,NAME").start();
        byte[] output;
        try (var stream = listing.getInputStream()) {
            output = stream.readNBytes(128 * 1024);
        }
        if (!listing.waitFor(3, TimeUnit.SECONDS) || listing.exitValue() != 0 || output.length == 128 * 1024) {
            listing.destroyForcibly();
            throw new IllegalStateException("Could not verify the Multi Monitor daemon");
        }
        int found = 0;
        for (String row : new String(output, StandardCharsets.UTF_8).split("\n")) {
            String[] columns = row.trim().split("\\s+", 3);
            if (columns.length != 3 || !DAEMON.equals(columns[2])) continue;
            if (!"2000".equals(columns[0]) || found != 0) {
                throw new IllegalStateException("Unexpected or duplicate Multi Monitor daemon");
            }
            found = Integer.parseInt(columns[1]);
            if (found <= 1) throw new IllegalStateException("Invalid Multi Monitor daemon PID");
        }
        return found;
    }
}
