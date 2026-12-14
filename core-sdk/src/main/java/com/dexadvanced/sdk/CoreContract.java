package com.dexadvanced.sdk;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/** Versions eligible for binary compatibility; runtime prerequisites are checked separately. */
public final class CoreContract {
    public record Capability(int version, int minSdk, String hardware, String access) {}

    public record Version(String version, int apiVersion, Map<String, Capability> capabilities) {
        public Version {
            if (version.isBlank() || apiVersion < 1) throw new IllegalArgumentException("Invalid Core version");
            capabilities = Map.copyOf(capabilities);
        }

        public boolean supports(int minimumApi, Map<String, Integer> required) {
            if (minimumApi < 1 || minimumApi > apiVersion) return false;
            for (var entry : required.entrySet()) {
                var capability = capabilities.get(entry.getKey());
                if (entry.getValue() < 1 || capability == null || capability.version() < entry.getValue()) return false;
            }
            return true;
        }
    }

    public enum Availability { UNSUPPORTED_API, DEVICE_UNSUPPORTED, ACCESS_REQUIRED, AVAILABLE }

    private static final Properties METADATA = load();
    /** Wire value retained so beta04 can still read additive catalog fields. */
    public static final int LEGACY_CATALOG_API = Integer.parseInt(METADATA.getProperty("catalogLegacyApi"));
    public static final Version CURRENT = current();

    private CoreContract() {}

    public static Availability availability(Version core, String id, int sdk, Set<String> hardware, Set<String> access) {
        var capability = core.capabilities().get(id);
        if (capability == null) return Availability.UNSUPPORTED_API;
        if (sdk < capability.minSdk() || (!capability.hardware().isEmpty() && !hardware.contains(capability.hardware()))) {
            return Availability.DEVICE_UNSUPPORTED;
        }
        return capability.access().isEmpty() || access.contains(capability.access())
                ? Availability.AVAILABLE : Availability.ACCESS_REQUIRED;
    }

    private static Version current() {
        var capabilities = new LinkedHashMap<String, Capability>();
        for (String key : METADATA.stringPropertyNames()) {
            if (!key.startsWith("capability.")) continue;
            var fields = METADATA.getProperty(key).split(",", -1);
            capabilities.put(key.substring("capability.".length()), new Capability(
                    Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), fields[2], fields[3]));
        }
        return new Version(METADATA.getProperty("coreVersion"), Integer.parseInt(METADATA.getProperty("coreApiVersion")),
                capabilities);
    }

    private static Properties load() {
        var properties = new Properties();
        try (var input = Objects.requireNonNull(CoreContract.class.getResourceAsStream("/dexadvanced-core.properties"))) {
            properties.load(input);
        } catch (IOException error) {
            throw new IllegalStateException("Cannot read Core metadata", error);
        }
        return properties;
    }
}
