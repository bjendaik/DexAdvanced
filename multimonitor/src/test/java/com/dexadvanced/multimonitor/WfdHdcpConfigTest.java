package com.dexadvanced.multimonitor;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

public class WfdHdcpConfigTest {
    private static final String TARGET = "/sdcard/Documents/wfd/wfdconfig.txt";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeStorage implements WfdHdcpConfig.Storage {
        boolean dirExists;
        boolean dirDeletedIfEmpty;
        boolean hasOtherFileInDir;
        byte[] content;
        boolean failNextWrite;
        boolean failRead;
        boolean failDelete;
        int writeCount;
        int deleteCount;
        Runnable beforeWrite;

        @Override public boolean dirExists() { return dirExists; }
        @Override public void ensureDir() { dirExists = true; }
        @Override public void deleteDirIfEmpty() {
            if (dirExists && content == null && !hasOtherFileInDir) {
                dirExists = false;
                dirDeletedIfEmpty = true;
            }
        }
        @Override public byte[] readTargetOrNull() throws IOException {
            if (failRead) throw new IOException("storage offline");
            return content == null ? null : Arrays.copyOf(content, content.length);
        }
        @Override public void writeTarget(byte[] bytes) throws IOException {
            if (beforeWrite != null) {
                Runnable hook = beforeWrite;
                beforeWrite = null;
                hook.run();
            }
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("simulated write failure");
            }
            writeCount++;
            content = Arrays.copyOf(bytes, bytes.length);
        }
        @Override public void deleteTarget() throws IOException {
            if (failDelete) throw new IOException("simulated delete failure");
            deleteCount++;
            content = null;
        }
        @Override public void cleanupTemp() {}
    }

    private static class FakeJournal implements WfdHdcpConfig.JournalStore {
        String data;
        int writeCount;

        @Override public boolean exists() { return data != null; }
        @Override public String read() throws IOException {
            if (data == null) throw new IOException("missing");
            return data;
        }
        @Override public void write(String content) {
            writeCount++;
            data = content;
        }
        @Override public void delete() { data = null; }
    }

    private WfdHdcpConfig config(FakeStorage storage, FakeJournal journal) {
        return new WfdHdcpConfig(TARGET, storage, journal, () -> 1_735_000_000_000L);
    }

    @Test public void createsAbsentFileAndDirThenRestoresAndRemovesEmptyDir() throws Exception {
        var storage = new FakeStorage();
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        assertTrue(storage.dirExists);
        assertEquals("hdcp off\n", new String(storage.content, StandardCharsets.UTF_8));
        assertTrue(cfg.hasBackup());

        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertNull(storage.content);
        assertFalse(storage.dirExists);
        assertTrue(storage.dirDeletedIfEmpty);
        assertFalse(cfg.hasBackup());
    }

    @Test public void preservesPreexistingDirWhenFileWasAbsent() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertNull(storage.content);
        assertTrue(storage.dirExists);
        assertFalse(cfg.hasBackup());
    }

    @Test public void preservesUnrelatedKeysCommentsAndExactOriginalBytes() throws Exception {
        String original = "# Samsung WFD config\r\n"
                + "framerate 60\r\n"
                + "hdcp_version 2.2\r\n"
                + "# hdcp on\r\n"
                + "hdcp on\r\n"
                + "bitrate 10000000\r\n";
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = original.getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        String expectedApplied = "# Samsung WFD config\r\n"
                + "framerate 60\r\n"
                + "hdcp_version 2.2\r\n"
                + "# hdcp on\r\n"
                + "hdcp off\r\n"
                + "bitrate 10000000\r\n";
        assertEquals(expectedApplied, new String(storage.content, StandardCharsets.UTF_8));

        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertEquals(original, new String(storage.content, StandardCharsets.UTF_8));
        assertFalse(cfg.hasBackup());
    }

    @Test public void appendsHdcpOffWithoutLosingMissingTrailingNewlineOnRestore() throws Exception {
        String original = "framerate 30";
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = original.getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        assertEquals("framerate 30\nhdcp off\n", new String(storage.content, StandardCharsets.UTF_8));

        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertEquals(original, new String(storage.content, StandardCharsets.UTF_8));
    }

    @Test public void collapsesDuplicateHdcpLinesAndRestoresExactOriginal() throws Exception {
        String original = "hdcp on\nresolution 1920 1080\nhdcp auto\n";
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = original.getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        assertEquals("hdcp off\nresolution 1920 1080\n", new String(storage.content, StandardCharsets.UTF_8));

        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertEquals(original, new String(storage.content, StandardCharsets.UTF_8));
    }

    @Test public void leavesAlreadyOffFileUntouchedWithoutJournal() throws Exception {
        String original = "framerate 60\nhdcp off\n";
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = original.getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.ALREADY_OFF, cfg.applyTemporaryHdcpOff());
        assertFalse(cfg.hasBackup());
        assertEquals(0, storage.writeCount);
        assertEquals(0, journal.writeCount);
        assertEquals(WfdHdcpConfig.RestoreResult.NO_JOURNAL, cfg.restore());
    }

    @Test public void preservesExternalModificationInsteadOfOverwriting() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\n".getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        String external = "hdcp on\nuser_key 42\n";
        storage.content = external.getBytes(StandardCharsets.UTF_8);

        assertEquals(WfdHdcpConfig.RestoreResult.EXTERNAL_MODIFIED_PRESERVED, cfg.restore());
        assertEquals(external, new String(storage.content, StandardCharsets.UTF_8));
        assertFalse(cfg.hasBackup());
    }

    @Test public void preservesExternalDeletionOfModifiedFile() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\n".getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        storage.content = null;

        assertEquals(WfdHdcpConfig.RestoreResult.EXTERNAL_MODIFIED_PRESERVED, cfg.restore());
        assertNull(storage.content);
        assertFalse(cfg.hasBackup());
    }

    @Test public void doesNotDeleteExternallyReplacedFileWhenOriginalWasAbsent() throws Exception {
        var storage = new FakeStorage();
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        String external = "custom_key 1\n";
        storage.content = external.getBytes(StandardCharsets.UTF_8);

        assertEquals(WfdHdcpConfig.RestoreResult.EXTERNAL_MODIFIED_PRESERVED, cfg.restore());
        assertEquals(external, new String(storage.content, StandardCharsets.UTF_8));
        assertFalse(cfg.hasBackup());
    }

    @Test public void abortsIfTargetChangesExternallyBeforeWrite() {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\n".getBytes(StandardCharsets.UTF_8);
        storage.beforeWrite = () -> storage.content = "external 1\n".getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        // First check runs before writeTarget; simulate race via journal write verification by swapping content during read:
        storage.beforeWrite = null;
        try {
            var raceJournal = new FakeJournal() {
                @Override public void write(String content) {
                    super.write(content);
                    storage.content = "external 1\n".getBytes(StandardCharsets.UTF_8);
                }
            };
            config(storage, raceJournal).applyTemporaryHdcpOff();
            fail("Expected IOException on concurrent external edit");
        } catch (IOException expected) {
            assertEquals("external 1\n", new String(storage.content, StandardCharsets.UTF_8));
            assertEquals(0, storage.writeCount);
        }
    }

    @Test public void recoversAfterProcessDeathOrRebootFromPersistedJournal() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\nfoo bar\n".getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();

        var beforeCrash = config(storage, journal);
        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, beforeCrash.applyTemporaryHdcpOff());
        assertEquals("hdcp off\nfoo bar\n", new String(storage.content, StandardCharsets.UTF_8));

        // Simulate new service instance after process death / reboot reading the same journal.
        var afterReboot = config(storage, journal);
        assertTrue(afterReboot.hasBackup());
        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, afterReboot.restore());
        assertEquals("hdcp on\nfoo bar\n", new String(storage.content, StandardCharsets.UTF_8));
        assertFalse(afterReboot.hasBackup());
    }

    @Test public void recoversStaleJournalAutomaticallyBeforeReconnect() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\n".getBytes(StandardCharsets.UTF_8);
        var journal = new FakeJournal();

        var cfg = config(storage, journal);
        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());

        // Simulate reconnect starting while an old journal was still pending.
        var reconnectCfg = config(storage, journal);
        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, reconnectCfg.applyTemporaryHdcpOff());
        assertEquals("hdcp off\n", new String(storage.content, StandardCharsets.UTF_8));

        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, reconnectCfg.restore());
        assertEquals("hdcp on\n", new String(storage.content, StandardCharsets.UTF_8));
    }

    @Test public void keepsJournalWhenStorageOfflineDuringRecoveryThenSucceedsLater() throws Exception {
        var storage = new FakeStorage();
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        storage.failRead = true;
        try {
            cfg.restore();
            fail("Expected IOException while storage offline");
        } catch (IOException expected) {
            assertTrue(cfg.hasBackup());
        }

        storage.failRead = false;
        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertNull(storage.content);
        assertFalse(cfg.hasBackup());
    }

    @Test public void clearsJournalWhenCrashOccurredBeforeWrite() throws Exception {
        var storage = new FakeStorage();
        var journal = new FakeJournal();
        var cfg = config(storage, journal);
        String original = "";
        byte[] applied = WfdHdcpConfig.transformHdcpOff(original.getBytes(StandardCharsets.UTF_8));
        var stale = new WfdHdcpConfig.Journal(1, TARGET, false, true, new byte[0],
                WfdHdcpConfig.sha256Hex(new byte[0]), WfdHdcpConfig.sha256Hex(applied), 1L);
        journal.write(stale.encode());

        assertEquals(WfdHdcpConfig.RestoreResult.ALREADY_ORIGINAL, cfg.restore());
        assertFalse(cfg.hasBackup());
    }

    @Test public void rollsBackWhenApplyWriteFails() throws Exception {
        var storage = new FakeStorage();
        storage.dirExists = true;
        storage.content = "hdcp on\n".getBytes(StandardCharsets.UTF_8);
        storage.failNextWrite = true;
        var journal = new FakeJournal();
        var cfg = config(storage, journal);

        try {
            cfg.applyTemporaryHdcpOff();
            fail("Expected IOException");
        } catch (IOException expected) {
            assertEquals("hdcp on\n", new String(storage.content, StandardCharsets.UTF_8));
            assertFalse(cfg.hasBackup());
        }
    }

    @Test public void rejectsCorruptedJournal() {
        var valid = new WfdHdcpConfig.Journal(1, TARGET, true, false,
                "hdcp on\n".getBytes(StandardCharsets.UTF_8),
                WfdHdcpConfig.sha256Hex("hdcp on\n".getBytes(StandardCharsets.UTF_8)),
                WfdHdcpConfig.sha256Hex("hdcp off\n".getBytes(StandardCharsets.UTF_8)),
                100L).encode();
        String otherBase64 = java.util.Base64.getEncoder().encodeToString("other\n".getBytes(StandardCharsets.UTF_8));
        String origBase64 = java.util.Base64.getEncoder().encodeToString("hdcp on\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> WfdHdcpConfig.Journal.decode(valid.replace("schema=1", "schema=2"), TARGET));
        assertThrows(IOException.class, () -> WfdHdcpConfig.Journal.decode(valid.replace(TARGET, "/tmp/other"), TARGET));
        assertThrows(IOException.class, () -> WfdHdcpConfig.Journal.decode(valid + "extra=1\n", TARGET));
        assertThrows(IOException.class, () -> WfdHdcpConfig.Journal.decode(
                valid.replace("originalBase64=" + origBase64, "originalBase64=" + otherBase64), TARGET));
        assertThrows(IOException.class, () -> WfdHdcpConfig.Journal.decode(
                valid.replace("existed=true", "existed=maybe"), TARGET));
    }

    @Test public void localStorageRoundTripsAndRefusesSymlink() throws Exception {
        Path root = tmp.newFolder("wfd-test").toPath();
        Path target = root.resolve("wfd").resolve("wfdconfig.txt");
        var journal = new FakeJournal();
        var cfg = new WfdHdcpConfig(target.toString(), new WfdHdcpConfig.LocalStorage(target), journal, () -> 123L);

        assertEquals(WfdHdcpConfig.ApplyResult.APPLIED, cfg.applyTemporaryHdcpOff());
        assertEquals("hdcp off\n", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
        assertEquals(WfdHdcpConfig.RestoreResult.RESTORED, cfg.restore());
        assertFalse(Files.exists(target));
        assertFalse(Files.exists(target.getParent()));

        // Symlink refusal
        Files.createDirectories(target.getParent());
        Path real = root.resolve("outside.txt");
        Files.write(real, "hdcp on\n".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(target, real);
        assertThrows(IOException.class, cfg::applyTemporaryHdcpOff);
    }

    private static <T extends Throwable> void assertThrows(Class<T> type, ThrowingRunnable action) {
        try {
            action.run();
        } catch (Throwable error) {
            if (type.isInstance(error)) return;
            throw new AssertionError("Expected " + type.getSimpleName() + " but got " + error, error);
        }
        throw new AssertionError("Expected " + type.getSimpleName() + " but nothing was thrown");
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
