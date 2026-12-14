package com.nhb.sda;

import android.content.Context;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

final class DDCController {
    private static boolean loaded;

    @android.annotation.SuppressLint("UnsafeDynamicallyLoadedCode")
    DDCController(Context context) {
        if (loaded) return;
        try {
            System.loadLibrary("dexddc");
            loaded = true;
        } catch (UnsatisfiedLinkError error) {
            if (context == null) return;
            try {
                var info = context.getApplicationInfo();
                System.load(new File(info.nativeLibraryDir, "libdexddc.so").getAbsolutePath());
                loaded = true;
            } catch (RuntimeException | UnsatisfiedLinkError ignored) {
                // Per-display Android brightness can still be probed.
            }
        }
    }

    static String transportKey(DisplayDetectionManager.Screen screen) {
        List<File> matching = connectors(screen, true);
        if (matching.size() == 1) {
            String key = connectorKey(matching.get(0).getName());
            if (!key.isEmpty()) return key;
        }
        matching = connectors(screen, false);
        if (matching.size() == 1) {
            String key = connectorKey(matching.get(0).getName());
            if (!key.isEmpty()) return key;
        }
        List<File> connectedExternal = connectedExternalDrmConnectors();
        if (connectedExternal.size() == 1) {
            String key = connectorKey(connectedExternal.get(0).getName());
            if (!key.isEmpty()) return key;
        }
        String extcon = detectExtconTransport();
        if ("HDMI".equals(extcon)) return "HDMI";
        if (!extcon.isEmpty()) return "DP";
        if (screen.connectionToSinkType == 2) return "WIRED_DIRECT";
        if (screen.connectionToSinkType == 3) return "WIRED_TRANSITIVE";
        return "WIRED";
    }

    static String connectorKey(String name) {
        if (name == null) return "";
        if (name.contains("-HDMI-")) return "HDMI";
        if (name.contains("-DP-")) return "DP";
        if (name.contains("-USB-")) return "USBC";
        return "";
    }

    static String transport(DisplayDetectionManager.Screen screen) {
        List<File> matching = connectors(screen, true);
        if (matching.size() == 1) {
            String label = connectorLabel(matching.get(0).getName());
            if (!label.isEmpty()) return label;
        }
        matching = connectors(screen, false);
        if (matching.size() == 1) {
            String label = connectorLabel(matching.get(0).getName());
            if (!label.isEmpty()) return label;
        }
        List<File> connectedExternal = connectedExternalDrmConnectors();
        if (connectedExternal.size() == 1) {
            String label = connectorLabel(connectedExternal.get(0).getName());
            if (!label.isEmpty()) return label;
        }
        String extcon = detectExtconTransport();
        if (!extcon.isEmpty()) return extcon;
        if (screen.connectionToSinkType == 2) return "Có dây · Kết nối trực tiếp";
        if (screen.connectionToSinkType == 3) return "Có dây · Qua bộ chuyển / Hub";
        return "Có dây · Kết nối ngoài";
    }

    static String connectorLabel(String name) {
        if (name == null) return "";
        if (name.contains("-HDMI-")) return "HDMI";
        if (name.contains("-DP-")) return "DisplayPort (có thể qua USB-C)";
        if (name.contains("-USB-")) return "USB-C";
        return "";
    }

    String node(DisplayDetectionManager.Screen screen) {
        if (!loaded || !screen.wired() || screen.physical.isEmpty()) return null;
        var matching = connectors(screen, true);
        if (matching.size() != 1) return null;
        try {
            String bus = new File(matching.get(0), "ddc").getCanonicalFile().getName();
            if (!bus.matches("i2c-[0-9]+")) return null;
            File device = new File("/dev", bus);
            return device.canRead() && device.canWrite() ? device.getPath() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static Value read(String node, int raw) {
        int response = exchange(node, raw);
        if (response == -1) return null;
        return new Value(response & 65535, response >>> 16);
    }

    private static native int exchange(String node, int raw);

    private static List<File> connectors(DisplayDetectionManager.Screen screen, boolean requireModelName) {
        List<File> matches = new ArrayList<>();
        if (!screen.wired() || screen.pnp.isEmpty() || screen.product.isEmpty()) return matches;
        File[] connectors = new File("/sys/class/drm").listFiles();
        if (connectors == null) return matches;
        for (File connector : connectors) {
            try {
                if (!"connected".equals(readAscii(new File(connector, "status")))) continue;
                byte[] edid = Files.readAllBytes(new File(connector, "edid").toPath());
                if (requireModelName ? matches(edid, screen.pnp, screen.product, screen.model)
                        : matchesProduct(edid, screen.pnp, screen.product)) {
                    matches.add(connector);
                }
            } catch (Exception ignored) {
                // No readable connector mapping means no DDC write.
            }
        }
        return matches;
    }

    private static List<File> connectedExternalDrmConnectors() {
        List<File> matches = new ArrayList<>();
        File[] connectors = new File("/sys/class/drm").listFiles();
        if (connectors == null) return matches;
        for (File connector : connectors) {
            String name = connector.getName();
            if (connectorLabel(name).isEmpty()) continue;
            try {
                if ("connected".equals(readAscii(new File(connector, "status")))) {
                    matches.add(connector);
                }
            } catch (Exception ignored) { }
        }
        return matches;
    }

    private static String detectExtconTransport() {
        File[] entries = new File("/sys/class/extcon").listFiles();
        if (entries == null) return "";
        for (File entry : entries) {
            try {
                String label = parseExtconState(readAscii(new File(entry, "state")));
                if (!label.isEmpty()) return label;
            } catch (Exception ignored) { }
        }
        return "";
    }

    static String parseExtconState(String stateText) {
        if (stateText == null || stateText.isEmpty()) return "";
        boolean dp = false;
        boolean hdmi = false;
        for (String line : stateText.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.equalsIgnoreCase("DP=1")) dp = true;
            else if (trimmed.equalsIgnoreCase("HDMI=1")) hdmi = true;
        }
        if (dp && !hdmi) return "DisplayPort (có thể qua USB-C)";
        if (hdmi && !dp) return "HDMI";
        return "";
    }

    private static String readAscii(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.US_ASCII).trim();
    }

    static boolean matchesProduct(byte[] edid, String pnp, String product) {
        if (edid == null || pnp == null || product == null || pnp.isEmpty() || product.isEmpty()) return false;
        if (edid.length < 128 || edid[0] != 0 || edid[7] != 0) return false;
        for (int i = 1; i <= 6; i++) if ((edid[i] & 255) != 255) return false;
        int check = 0;
        for (int i = 0; i < 128; i++) check += edid[i] & 255;
        if ((check & 255) != 0) return false;
        int id = ((edid[8] & 255) << 8) | (edid[9] & 255);
        String edidPnp = "" + (char) (64 + ((id >> 10) & 31))
                + (char) (64 + ((id >> 5) & 31)) + (char) (64 + (id & 31));
        int edidProduct = (edid[10] & 255) | ((edid[11] & 255) << 8);
        return pnp.equalsIgnoreCase(edidPnp) && product.equals(Integer.toString(edidProduct));
    }

    static boolean matches(byte[] edid, String pnp, String product, String model) {
        if (model == null || model.trim().isEmpty() || !matchesProduct(edid, pnp, product)) return false;
        for (int i = 54; i <= 108; i += 18) {
            if (edid[i] == 0 && edid[i + 1] == 0 && (edid[i + 3] & 255) == 0xfc) {
                String name = new String(edid, i + 5, 13, java.nio.charset.StandardCharsets.US_ASCII).trim();
                return model.trim().equalsIgnoreCase(name);
            }
        }
        return false;
    }

    record Value(int current, int max) {}
}
