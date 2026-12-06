package com.nhb.sda;

import android.os.IBinder;
import android.os.Parcel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class ExternalPacesetter {
    private static final String DESCRIPTOR = "android.gui.ISurfaceComposer";
    private static final Pattern FORCED = Pattern.compile("(?m)^\\s*forcedPacesetterDisplayId\\s*=\\s*(\\S+)");
    private static final Pattern SOURCE = Pattern.compile("(?m)^\\s*pacesetterDisplayId\\s*=\\s*(\\d+)");

    record Codes(int force, int reset) {}
    record Scheduler(String forced, String source) {}
    record Backup(String identity, String physical, int rate) {}

    static java.util.List<ModeSpec> modeChoices(java.util.List<ModeSpec> candidates) {
        return candidates.stream().filter(mode -> mode.width() > 0 && mode.height() > 0
                        && mode.hz() >= 24 && Float.isFinite(mode.hz()))
                .distinct().sorted(java.util.Comparator.comparingInt(ModeSpec::width)
                        .thenComparingInt(ModeSpec::height).thenComparingDouble(ModeSpec::hz))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * Filters external DeX display timings cleanly like HzUnlock: removes sub-720p/cinema-rate
     * EDID clutter and deduplicates fractional vs integer rates (e.g. 59.94 vs 60 Hz), while
     * always retaining the currently active mode.
     */
    static java.util.List<ModeSpec> cleanDesktopChoices(java.util.List<ModeSpec> candidates, ModeSpec active) {
        var filtered = new java.util.ArrayList<ModeSpec>();
        for (ModeSpec mode : candidates) {
            if (mode == null || mode.width() <= 0 || mode.height() <= 0 || !Float.isFinite(mode.hz())) continue;
            boolean isActive = mode.near(active);
            if (!isActive && (mode.width() < 1280 || mode.height() < 720 || mode.hz() < 49.5f)) continue;
            filtered.add(mode);
        }
        var grouped = new java.util.LinkedHashMap<String, ModeSpec>();
        for (ModeSpec mode : filtered) {
            String key = mode.width() + "x" + mode.height() + "@" + Math.round(mode.hz());
            ModeSpec prev = grouped.get(key);
            if (prev == null) {
                grouped.put(key, mode);
            } else if (mode.near(active) && !prev.near(active)) {
                grouped.put(key, mode);
            } else if (!prev.near(active)) {
                float prevErr = Math.abs(prev.hz() - Math.round(prev.hz()));
                float curErr = Math.abs(mode.hz() - Math.round(mode.hz()));
                if (curErr + 0.001f < prevErr || (Math.abs(curErr - prevErr) <= 0.001f && mode.hz() > prev.hz())) {
                    grouped.put(key, mode);
                }
            }
        }
        return modeChoices(new java.util.ArrayList<>(grouped.values()));
    }

    static Scheduler state(String scheduler) {
        var forced = FORCED.matcher(scheduler);
        var source = SOURCE.matcher(scheduler);
        if (!forced.find() || !source.find()) return null;
        String owner = forced.group(1);
        if ("nullopt".equals(owner) || "none".equals(owner)) owner = "";
        else try { Long.parseUnsignedLong(owner); }
        catch (NumberFormatException ignored) { return null; }
        return new Scheduler(owner, source.group(1));
    }

    static Codes discover() {
        try (var file = FileChannel.open(Paths.get("/system/lib64/libgui.so"), StandardOpenOption.READ)) {
            if (file.size() < 64 || file.size() > 32 * 1024 * 1024) return null;
            return decode(file.map(FileChannel.MapMode.READ_ONLY, 0, file.size()));
        } catch (Exception ignored) {
            return null;
        }
    }

    // Resolve executable ELF symbols by section index and derive the adjacent AIDL request IDs
    // from the current firmware. Unknown compiler shapes leave the write path unavailable.
    static Codes decode(ByteBuffer binary) {
        try {
            var elf = binary.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            if (elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1
                    || elf.getShort(18) != 183) return null;
            long sectionTable = elf.getLong(40);
            int entrySize = Short.toUnsignedInt(elf.getShort(58));
            int entryCount = Short.toUnsignedInt(elf.getShort(60));
            if (entrySize < 64 || entryCount == 0) return null;
            offset(elf, sectionTable, (long) entrySize * entryCount);
            int force = 0, reset = 0;
            for (int section = 0; section < entryCount; section++) {
                int header = (int) (sectionTable + (long) section * entrySize);
                if (elf.getInt(header + 4) != 11) continue;
                int linked = elf.getInt(header + 40);
                if (linked < 0 || linked >= entryCount || elf.getLong(header + 56) != 24) return null;
                int names = (int) (sectionTable + (long) linked * entrySize);
                long stringSize = elf.getLong(names + 32);
                int strings = offset(elf, elf.getLong(names + 24), stringSize);
                long size = elf.getLong(header + 32);
                int syms = offset(elf, elf.getLong(header + 24), size);
                for (int k = 0; k + 24 <= size; k += 24) {
                    int symbol = syms + k;
                    long nameOffset = Integer.toUnsignedLong(elf.getInt(symbol));
                    if (nameOffset >= stringSize || (elf.get(symbol + 4) & 15) != 2) continue;
                    int name = strings + (int) nameOffset;
                    boolean f = symbolName(elf, name, strings + (int) stringSize,
                            "_ZN7android3gui17BpSurfaceComposer15forcePacesetterEl");
                    boolean r = symbolName(elf, name, strings + (int) stringSize,
                            "_ZN7android3gui17BpSurfaceComposer21resetForcedPacesetterEv");
                    if (!f && !r) continue;
                    int codeSection = Short.toUnsignedInt(elf.getShort(symbol + 6));
                    if (codeSection == 0 || codeSection >= entryCount) return null;
                    int codeHeader = (int) (sectionTable + (long) codeSection * entrySize);
                    if ((elf.getLong(codeHeader + 8) & 4) == 0) return null;
                    long delta = elf.getLong(symbol + 8) - elf.getLong(codeHeader + 16);
                    long length = elf.getLong(symbol + 16);
                    if (length < 8 || length > 4096 || (length & 3) != 0 || delta < 0
                            || delta > elf.getLong(codeHeader + 32) - length) return null;
                    int start = offset(elf, Math.addExact(elf.getLong(codeHeader + 24), delta), length);
                    int code = immediate(elf, start, (int) length);
                    if (code == 0 || f && force != 0 || r && reset != 0) return null;
                    if (f) force = code;
                    else reset = code;
                }
            }
            return force > 0 && reset == force + 1 ? new Codes(force, reset) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static int offset(ByteBuffer elf, long value, long length) {
        if (value < 0 || length < 0 || value > elf.limit() || length > elf.limit() - value) {
            throw new IllegalArgumentException("Ngoài phạm vi ELF");
        }
        return (int) value;
    }

    private static boolean symbolName(ByteBuffer elf, int at, int end, String expected) {
        byte[] name = expected.getBytes(StandardCharsets.US_ASCII);
        if (name.length >= end - at) return false;
        for (int i = 0; i < name.length; i++) if (elf.get(at + i) != name[i]) return false;
        return elf.get(at + name.length) == 0;
    }

    static int immediate(ByteBuffer elf, int offset, int length) {
        int answer = 0;
        for (int at = offset; at + 4 <= offset + length; at += 4) {
            int op = elf.getInt(at);
            if ((op & 0xff80001f) != 0x52800001) continue;
            if (((op >>> 21) & 3) != 0) return 0;
            int candidate = (op >>> 5) & 0xffff;
            if (candidate == 0 || answer != 0 && answer != candidate) return 0;
            answer = candidate;
        }
        return answer;
    }

    static void send(Codes codes, String physical) throws Exception {
        if (codes == null) throw new IllegalStateException("Firmware không cung cấp API nguồn nhịp ngoài đã xác minh");
        IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "checkService",
                new Class<?>[]{String.class}, "SurfaceFlingerAIDL");
        if (binder == null || !DESCRIPTOR.equals(binder.getInterfaceDescriptor())) {
            throw new IllegalStateException("Không nhận dạng được SurfaceFlinger AIDL");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (physical != null) data.writeLong(Long.parseUnsignedLong(physical));
            if (!binder.transact(physical == null ? codes.reset() : codes.force(), data, reply, 0)) {
                throw new IllegalStateException("SurfaceFlinger từ chối đổi nguồn nhịp");
            }
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
