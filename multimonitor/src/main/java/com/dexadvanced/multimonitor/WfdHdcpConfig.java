package com.dexadvanced.multimonitor;

import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Temporarily applies {@code hdcp off} in {@code /sdcard/Documents/wfd/wfdconfig.txt}
 * only while Multi Monitor initiates a Miracast/Wireless DeX connection.
 *
 * <p>All changes are write-ahead journaled with exact original bytes and SHA-256 digests
 * so recovery works after failures, cancellations, process deaths, and reboots without
 * overwriting external modifications.
 */
final class WfdHdcpConfig {
    static final String DEFAULT_TARGET_PATH = "/sdcard/Documents/wfd/wfdconfig.txt";
    static final String JOURNAL_FILENAME = "wfd-hdcp-recovery.kv";
    static final String TEMP_FILENAME = ".dexadv-wfdconfig.tmp";
    static final int MAX_FILE_BYTES = 64 * 1024;
    private static final int SCHEMA_VERSION = 1;
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final Pattern HEX_SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern HDCP_LINE = Pattern.compile("^([ \\t]*)(?i)hdcp(?:[ \\t]+(.*))?$");
    private static final Set<String> JOURNAL_KEYS = Set.of(
            "schema", "targetPath", "existed", "createdDir",
            "originalBase64", "originalSha256", "appliedSha256", "createdAtMs");

    enum ApplyResult {
        APPLIED,
        ALREADY_OFF
    }

    enum RestoreResult {
        NO_JOURNAL,
        RESTORED,
        ALREADY_ORIGINAL,
        EXTERNAL_MODIFIED_PRESERVED
    }

    record Journal(
            int schema,
            String targetPath,
            boolean existed,
            boolean createdDir,
            byte[] originalBytes,
            String originalSha256,
            String appliedSha256,
            long createdAtMs
    ) {
        String encode() {
            return "schema=" + schema + "\n"
                    + "targetPath=" + targetPath + "\n"
                    + "existed=" + existed + "\n"
                    + "createdDir=" + createdDir + "\n"
                    + "originalBase64=" + Base64.getEncoder().encodeToString(originalBytes) + "\n"
                    + "originalSha256=" + originalSha256 + "\n"
                    + "appliedSha256=" + appliedSha256 + "\n"
                    + "createdAtMs=" + createdAtMs + "\n";
        }

        static Journal decode(String raw, String expectedTargetPath) throws IOException {
            if (raw == null || raw.isEmpty()) throw new IOException("Empty WFD HDCP recovery journal");
            Map<String, String> values = new LinkedHashMap<>();
            for (String line : raw.split("\\r?\\n", -1)) {
                if (line.isEmpty()) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) throw new IOException("Malformed WFD HDCP recovery journal line");
                String key = line.substring(0, eq);
                String value = line.substring(eq + 1);
                if (!JOURNAL_KEYS.contains(key)) throw new IOException("Unknown WFD HDCP journal key: " + key);
                if (values.put(key, value) != null) throw new IOException("Duplicate WFD HDCP journal key: " + key);
            }
            if (!values.keySet().equals(JOURNAL_KEYS)) {
                throw new IOException("Incomplete WFD HDCP recovery journal");
            }
            int schema;
            try {
                schema = Integer.parseInt(values.get("schema"));
            } catch (NumberFormatException error) {
                throw new IOException("Invalid WFD HDCP journal schema", error);
            }
            if (schema != SCHEMA_VERSION) throw new IOException("Unsupported WFD HDCP journal schema: " + schema);
            String targetPath = values.get("targetPath");
            if (!expectedTargetPath.equals(targetPath)) {
                throw new IOException("Unexpected WFD HDCP journal target path");
            }
            boolean existed = parseStrictBoolean(values.get("existed"), "existed");
            boolean createdDir = parseStrictBoolean(values.get("createdDir"), "createdDir");
            byte[] originalBytes;
            try {
                originalBytes = Base64.getDecoder().decode(values.get("originalBase64"));
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid WFD HDCP backup encoding", error);
            }
            if (originalBytes.length > MAX_FILE_BYTES) {
                throw new IOException("WFD HDCP backup exceeds size limit");
            }
            if (!existed && originalBytes.length != 0) {
                throw new IOException("Invalid WFD HDCP journal: absent file has backup bytes");
            }
            String originalSha256 = values.get("originalSha256");
            String appliedSha256 = values.get("appliedSha256");
            if (!HEX_SHA256.matcher(originalSha256).matches() || !HEX_SHA256.matcher(appliedSha256).matches()) {
                throw new IOException("Invalid WFD HDCP journal checksum");
            }
            String actualOriginalSha = sha256Hex(originalBytes);
            if (!originalSha256.equals(actualOriginalSha)) {
                throw new IOException("WFD HDCP backup checksum mismatch");
            }
            long createdAtMs;
            try {
                createdAtMs = Long.parseLong(values.get("createdAtMs"));
            } catch (NumberFormatException error) {
                throw new IOException("Invalid WFD HDCP journal timestamp", error);
            }
            if (createdAtMs < 0) throw new IOException("Negative WFD HDCP journal timestamp");
            return new Journal(schema, targetPath, existed, createdDir, originalBytes, originalSha256, appliedSha256, createdAtMs);
        }

        private static boolean parseStrictBoolean(String value, String key) throws IOException {
            if ("true".equals(value)) return true;
            if ("false".equals(value)) return false;
            throw new IOException("Invalid WFD HDCP journal boolean for " + key);
        }
    }

    interface Storage {
        boolean dirExists() throws IOException;
        void ensureDir() throws IOException;
        void deleteDirIfEmpty() throws IOException;
        /** Returns null if the target file does not exist; throws if it is a symlink, directory, or oversized. */
        byte[] readTargetOrNull() throws IOException;
        void writeTarget(byte[] content) throws IOException;
        void deleteTarget() throws IOException;
        void cleanupTemp() throws IOException;
    }

    interface JournalStore {
        boolean exists() throws IOException;
        String read() throws IOException;
        void write(String content) throws IOException;
        void delete() throws IOException;
    }

    interface Clock {
        long nowMs();
    }

    private final String targetPath;
    private final Storage storage;
    private final JournalStore journalStore;
    private final Clock clock;

    WfdHdcpConfig(String packageName) throws Exception {
        this(
                DEFAULT_TARGET_PATH,
                new LocalStorage(new File(DEFAULT_TARGET_PATH).toPath()),
                new AtomicJournalStore(new File(WirelessDisplaySetting.storageDirectory(packageName), JOURNAL_FILENAME)),
                System::currentTimeMillis
        );
    }

    WfdHdcpConfig(String targetPath, Storage storage, JournalStore journalStore, Clock clock) {
        this.targetPath = targetPath;
        this.storage = storage;
        this.journalStore = journalStore;
        this.clock = clock;
    }

    synchronized boolean hasBackup() throws IOException {
        return journalStore.exists();
    }

    synchronized ApplyResult applyTemporaryHdcpOff() throws IOException {
        if (journalStore.exists()) {
            restore();
        }
        boolean dirAlreadyExists = storage.dirExists();
        byte[] before = storage.readTargetOrNull();
        boolean existed = before != null;
        byte[] originalBytes = existed ? before : new byte[0];
        byte[] appliedBytes = transformHdcpOff(originalBytes);
        if (existed && Arrays.equals(originalBytes, appliedBytes)) {
            return ApplyResult.ALREADY_OFF;
        }
        String originalSha = sha256Hex(originalBytes);
        String appliedSha = sha256Hex(appliedBytes);
        Journal journal = new Journal(
                SCHEMA_VERSION,
                targetPath,
                existed,
                !dirAlreadyExists,
                originalBytes,
                originalSha,
                appliedSha,
                clock.nowMs()
        );
        // Write-ahead journal before any mutation so crashes/reboots can recover cleanly.
        journalStore.write(journal.encode());

        // Re-verify target wasn't changed externally between read and journal persist.
        byte[] check = storage.readTargetOrNull();
        if (!matchesState(check, existed, originalSha)) {
            journalStore.delete();
            throw new IOException("wfdconfig.txt changed externally before applying hdcp off");
        }

        try {
            if (!dirAlreadyExists) {
                storage.ensureDir();
            }
            storage.writeTarget(appliedBytes);
            byte[] readBack = storage.readTargetOrNull();
            if (readBack == null || !appliedSha.equals(sha256Hex(readBack))) {
                throw new IOException("Failed to verify temporary hdcp off write");
            }
            return ApplyResult.APPLIED;
        } catch (IOException | RuntimeException error) {
            try {
                restore();
            } catch (IOException | RuntimeException restoreError) {
                error.addSuppressed(restoreError);
            }
            throw error;
        } finally {
            try {
                storage.cleanupTemp();
            } catch (IOException ignored) {
                // Best effort; restore() will also clean up leftovers.
            }
        }
    }

    synchronized RestoreResult restore() throws IOException {
        if (!journalStore.exists()) {
            return RestoreResult.NO_JOURNAL;
        }
        Journal journal = Journal.decode(journalStore.read(), targetPath);
        storage.cleanupTemp();
        byte[] current = storage.readTargetOrNull();

        if (matchesState(current, journal.existed(), journal.originalSha256())) {
            if (!journal.existed() && journal.createdDir()) {
                storage.deleteDirIfEmpty();
            }
            journalStore.delete();
            return RestoreResult.ALREADY_ORIGINAL;
        }

        if (current != null && journal.appliedSha256().equals(sha256Hex(current))) {
            if (journal.existed()) {
                storage.writeTarget(journal.originalBytes());
                byte[] readBack = storage.readTargetOrNull();
                if (readBack == null || !journal.originalSha256().equals(sha256Hex(readBack))) {
                    throw new IOException("Failed to verify restored wfdconfig.txt contents");
                }
            } else {
                storage.deleteTarget();
                if (storage.readTargetOrNull() != null) {
                    throw new IOException("Failed to delete DexAdvanced-created wfdconfig.txt");
                }
                if (journal.createdDir()) {
                    storage.deleteDirIfEmpty();
                }
            }
            try {
                storage.cleanupTemp();
            } catch (IOException ignored) {
                // Best effort after verified restore.
            }
            journalStore.delete();
            return RestoreResult.RESTORED;
        }

        // External modification or deletion detected: never overwrite user/external changes.
        journalStore.delete();
        return RestoreResult.EXTERNAL_MODIFIED_PRESERVED;
    }

    private static boolean matchesState(byte[] content, boolean existed, String expectedSha) {
        if (!existed) return content == null;
        return content != null && expectedSha.equals(sha256Hex(content));
    }

    /**
     * Returns bytes with {@code hdcp off} set while preserving all unrelated keys, comments,
     * blank lines, and line endings. Returns {@code original} verbatim when {@code hdcp off}
     * is already the sole {@code hdcp} directive.
     */
    static byte[] transformHdcpOff(byte[] original) {
        if (original == null || original.length == 0) {
            return "hdcp off\n".getBytes(StandardCharsets.UTF_8);
        }
        String text = new String(original, StandardCharsets.UTF_8);
        String bom = "";
        if (text.startsWith("\uFEFF")) {
            bom = "\uFEFF";
            text = text.substring(1);
        }
        List<String> lines = new ArrayList<>();
        List<String> endings = new ArrayList<>();
        String dominantEol = "\n";
        boolean sawCrlf = false;
        boolean sawLf = false;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                if (i > start && text.charAt(i - 1) == '\r') {
                    lines.add(text.substring(start, i - 1));
                    endings.add("\r\n");
                    sawCrlf = true;
                } else {
                    lines.add(text.substring(start, i));
                    endings.add("\n");
                    sawLf = true;
                }
                start = i + 1;
            }
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
            endings.add("");
        }
        if (sawCrlf && !sawLf) dominantEol = "\r\n";

        int hdcpCount = 0;
        boolean soleIsOff = false;
        StringBuilder out = new StringBuilder(text.length() + 16);
        out.append(bom);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String eol = endings.get(i);
            Matcher matcher = HDCP_LINE.matcher(line);
            if (matcher.matches()) {
                hdcpCount++;
                String indent = matcher.group(1) == null ? "" : matcher.group(1);
                String value = matcher.group(2) == null ? "" : matcher.group(2).trim();
                if (hdcpCount == 1) {
                    soleIsOff = "off".equalsIgnoreCase(value);
                    out.append(indent).append("hdcp off").append(eol);
                }
                // Drop duplicate hdcp directives so Samsung's parser unambiguously sees "hdcp off".
                continue;
            }
            out.append(line).append(eol);
        }
        if (hdcpCount == 1 && soleIsOff) {
            return original;
        }
        if (hdcpCount == 0) {
            if (!endings.isEmpty() && endings.get(endings.size() - 1).isEmpty()) {
                out.append(dominantEol);
            }
            out.append("hdcp off").append(dominantEol);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String sha256Hex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return EMPTY_SHA256;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(b & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static final class LocalStorage implements Storage {
        private final Path target;
        private final Path dir;
        private final Path temp;

        LocalStorage(Path target) {
            this.target = target;
            this.dir = target.getParent();
            this.temp = dir.resolve(TEMP_FILENAME);
        }

        @Override public boolean dirExists() throws IOException {
            try {
                BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IOException("WFD config directory is not a regular directory");
                }
                return true;
            } catch (NoSuchFileException missing) {
                return false;
            }
        }

        @Override public void ensureDir() throws IOException {
            if (dirExists()) return;
            Files.createDirectories(dir);
            if (!dirExists()) throw new IOException("Could not create WFD config directory");
        }

        @Override public void deleteDirIfEmpty() throws IOException {
            try {
                BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) return;
                Files.deleteIfExists(dir);
            } catch (NoSuchFileException ignored) {
                // Already gone.
            } catch (java.nio.file.DirectoryNotEmptyException ignored) {
                // Preserve directory if user/system placed other files in it.
            }
        }

        @Override public byte[] readTargetOrNull() throws IOException {
            if (!dirExists()) return null;
            try {
                BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    throw new IOException("wfdconfig.txt is not a regular file");
                }
                if (attrs.size() > MAX_FILE_BYTES) {
                    throw new IOException("wfdconfig.txt exceeds size limit");
                }
                try (var input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS);
                     var buffer = new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[4096];
                    int read;
                    while ((read = input.read(chunk)) != -1) {
                        if (buffer.size() + read > MAX_FILE_BYTES) {
                            throw new IOException("wfdconfig.txt grew beyond size limit");
                        }
                        buffer.write(chunk, 0, read);
                    }
                    return buffer.toByteArray();
                }
            } catch (NoSuchFileException missing) {
                return null;
            }
        }

        @Override public void writeTarget(byte[] content) throws IOException {
            if (content.length > MAX_FILE_BYTES) {
                throw new IOException("Refusing to write oversized wfdconfig.txt");
            }
            if (!dirExists()) {
                throw new IOException("WFD config directory does not exist");
            }
            cleanupTemp();
            try (var output = new FileOutputStream(temp.toFile(), false)) {
                output.write(content);
                output.getFD().sync();
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException moveError) {
                    // Fallback for FUSE quirks on /sdcard.
                    cleanupTemp();
                    try (var direct = new FileOutputStream(target.toFile(), false)) {
                        direct.write(content);
                        direct.getFD().sync();
                    }
                }
            }
        }

        @Override public void deleteTarget() throws IOException {
            try {
                BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    throw new IOException("Refusing to delete non-regular wfdconfig.txt");
                }
                Files.deleteIfExists(target);
            } catch (NoSuchFileException ignored) {
                // Already deleted.
            }
        }

        @Override public void cleanupTemp() throws IOException {
            try {
                BasicFileAttributes attrs = Files.readAttributes(temp, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isSymbolicLink() && attrs.isRegularFile()) {
                    Files.deleteIfExists(temp);
                }
            } catch (NoSuchFileException ignored) {
                // Nothing to clean up.
            }
        }
    }

    private static final class AtomicJournalStore implements JournalStore {
        private final AtomicFile file;

        AtomicJournalStore(File base) {
            this.file = new AtomicFile(base);
        }

        @Override public boolean exists() throws IOException {
            return PointerLayoutStore.atomicFilePresent(file.getBaseFile());
        }

        @Override public String read() throws IOException {
            return new String(file.readFully(), StandardCharsets.UTF_8);
        }

        @Override public void write(String content) throws IOException {
            var output = file.startWrite();
            try {
                output.write(content.getBytes(StandardCharsets.UTF_8));
                file.finishWrite(output);
            } catch (IOException error) {
                file.failWrite(output);
                throw error;
            }
            if (!content.equals(read())) {
                throw new IOException("Could not verify WFD HDCP recovery journal write");
            }
        }

        @Override public void delete() throws IOException {
            file.delete();
            if (exists()) {
                throw new IOException("Could not delete WFD HDCP recovery journal");
            }
        }
    }
}
