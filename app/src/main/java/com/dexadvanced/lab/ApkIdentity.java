package com.dexadvanced.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads root manifest identity. Android independently verifies APK signature and version at install time. */
final class ApkIdentity {
    private static final int LIMIT = 1024 * 1024;
    private static final int STRING_POOL = 1, START_ELEMENT = 0x0102;

    static void requireTestSplit(File apk) throws IOException { requireSplit(apk, ModuleRegistry.TEST_ID); }

    static void requireSplit(File apk, String expected) throws IOException {
        requireSplit(apk, expected, 0);
    }

    static void requireSplit(File apk, String expected, int version) throws IOException {
        if (!CatalogPolicy.validSplitId(expected)) throw new IOException("Invalid Lab split.");
        requireManifest(readManifestBytes(apk), expected, version);
    }

    static void requireBaseApk(File apk) throws IOException {
        requireManifest(readManifestBytes(apk), null);
    }

    static void requireBaseApk(File apk, int version) throws IOException {
        requireManifest(readManifestBytes(apk), null, version);
    }

    private static byte[] readManifestBytes(File apk) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry manifest = zip.getEntry("AndroidManifest.xml");
            if (manifest == null) throw new IOException("Missing manifest");
            try (InputStream in = zip.getInputStream(manifest);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] block = new byte[8192];
                int n;
                while ((n = in.read(block)) != -1) {
                    if (out.size() + n > LIMIT) throw new IOException("Manifest too large");
                    out.write(block, 0, n);
                }
                return out.toByteArray();
            }
        }
    }

    static void requireManifest(byte[] data) throws IOException { requireManifest(data, ModuleRegistry.TEST_ID); }

    static void requireManifest(byte[] data, String expectedSplit) throws IOException {
        requireManifest(data, expectedSplit, 0);
    }

    static void requireManifest(byte[] data, String expectedSplit, int expectedVersion) throws IOException {
        try {
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            if (u16(b, 0) != 3 || u16(b, 2) != 8 || b.getInt(4) != data.length)
                throw new IOException("Invalid APK manifest");
            String[] strings = null;
            for (int p = 8; p < data.length;) {
                int type = u16(b, p), header = u16(b, p + 2), size = b.getInt(p + 4);
                if (header < 8 || size < header || size > data.length - p)
                    throw new IOException("Malformed manifest chunk");
                if (type == STRING_POOL) {
                    if (strings != null || header < 28) throw new IOException("Invalid string pool");
                    strings = readStrings(b, p, header, size);
                } else if (type == START_ELEMENT) {
                    if (strings == null || header < 16 || size < header + 20)
                        throw new IOException("Invalid element");
                    int ext = p + header;
                    if (!"manifest".equals(get(strings, b.getInt(ext + 4))))
                        throw new IOException("Unexpected root");
                    int attrStart = u16(b, ext + 8), attrSize = u16(b, ext + 10);
                    int count = u16(b, ext + 12);
                    if (attrStart < 20 || attrSize < 20 || (long) header + attrStart + (long) attrSize * count > size)
                        throw new IOException("Invalid attributes");
                    String pkg = null, split = null;
                    int version = 0, versionMajor = 0;
                    for (int i = 0; i < count; i++) {
                        int a = ext + attrStart + i * attrSize;
                        int namespace = b.getInt(a);
                        String name = get(strings, b.getInt(a + 4));
                        if (namespace >= 0 && "http://schemas.android.com/apk/res/android".equals(get(strings, namespace))
                                && (b.get(a + 15) & 255) == 0x10) {
                            if ("versionCode".equals(name)) version = b.getInt(a + 16);
                            if ("versionCodeMajor".equals(name)) versionMajor = b.getInt(a + 16);
                        }
                        if (namespace != -1) continue;
                        if (!"package".equals(name) && !"split".equals(name)) continue;
                        int raw = b.getInt(a + 8);
                        String value = raw >= 0 ? get(strings, raw)
                                : ((b.get(a + 15) & 255) == 3 ? get(strings, b.getInt(a + 16)) : null);
                        if ("package".equals(name)) {
                            if (pkg != null) throw new IOException("Duplicate package");
                            pkg = value;
                        } else {
                            if (split != null) throw new IOException("Duplicate split");
                            split = value;
                        }
                    }
                    if (!ModuleRegistry.HOST.equals(pkg)) {
                        throw new IOException("APK không thuộc gói " + ModuleRegistry.HOST);
                    }
                    if (expectedSplit == null) {
                        if (split != null) throw new IOException("Cần APK base, không phải split APK.");
                    } else if (!expectedSplit.equals(split)) {
                        throw new IOException("Chỉ chấp nhận split " + expectedSplit + " của DexAdvanced Lab.");
                    }
                    if (expectedVersion > 0 && (version != expectedVersion || versionMajor != 0)) {
                        throw new IOException("APK versionCode không khớp danh mục.");
                    }
                    return;
                }
                p += size;
            }
            throw new IOException("Missing manifest root");
        } catch (RuntimeException e) {
            throw new IOException("Invalid binary APK manifest", e);
        }
    }

    private static String[] readStrings(ByteBuffer b, int p, int header, int size) throws IOException {
        int count = b.getInt(p + 8), flags = b.getInt(p + 16);
        int start = b.getInt(p + 20), stylesStart = b.getInt(p + 24);
        int end = stylesStart == 0 ? p + size : p + stylesStart;
        if (count < 0 || count > 16384 || (long) header + 4L * count > start ||
                start < header || start >= size || end > p + size || end < p + start)
            throw new IOException("Invalid pool bounds");
        String[] values = new String[count];
        for (int i = 0; i < count; i++) {
            int offset = b.getInt(p + header + 4 * i);
            if (offset < 0 || offset >= end - (p + start)) throw new IOException("Invalid string offset");
            int q = p + start + offset;
            boolean utf8 = (flags & 0x100) != 0;
            int[] pos = {q};
            int chars = length(b, pos, end, utf8);
            int bytes = utf8 ? length(b, pos, end, true) : Math.multiplyExact(chars, 2);
            if (bytes < 0 || bytes > end - pos[0] - (utf8 ? 1 : 2)) throw new IOException("Invalid string length");
            byte[] value = new byte[bytes];
            for (int j = 0; j < bytes; j++) value[j] = b.get(pos[0] + j);
            values[i] = new String(value, utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE);
        }
        return values;
    }

    private static int length(ByteBuffer b, int[] pos, int end, boolean utf8) throws IOException {
        int width = utf8 ? 1 : 2;
        if (pos[0] + width > end) throw new IOException("Invalid length");
        int n = utf8 ? b.get(pos[0]) & 255 : u16(b, pos[0]);
        pos[0] += width;
        int mask = utf8 ? 128 : 32768;
        if ((n & mask) == 0) return n;
        if (pos[0] + width > end) throw new IOException("Invalid length");
        int tail = utf8 ? b.get(pos[0]) & 255 : u16(b, pos[0]);
        pos[0] += width;
        return ((n & (mask - 1)) << (utf8 ? 8 : 16)) | tail;
    }

    private static String get(String[] values, int i) throws IOException {
        if (i < 0 || i >= values.length) throw new IOException("Invalid string index");
        return values[i];
    }
    private static int u16(ByteBuffer b, int i) { return b.getShort(i) & 0xffff; }
}
