package com.dexadvanced.multimonitor;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class PointerLayoutStoreTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void leftoverAtomicFileCopiesPreventConfirmingJournalDeletion() throws Exception {
        File journal = new File(folder.getRoot(), "pointer-recovery.json");
        assertFalse(PointerLayoutStore.atomicFilePresent(journal));
        for (String suffix : new String[]{"", ".bak", ".new"}) {
            var file = Files.createFile(new File(journal + suffix).toPath());
            assertTrue(suffix, PointerLayoutStore.atomicFilePresent(journal));
            Files.delete(file);
        }
        assertFalse(PointerLayoutStore.atomicFilePresent(journal));
    }
}
