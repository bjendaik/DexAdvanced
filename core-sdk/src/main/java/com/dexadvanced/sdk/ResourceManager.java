package com.dexadvanced.sdk;

import java.util.*;
import java.util.function.Predicate;

/** Process-local, exclusive resource leases with conflict detection and dynamic claims. */
public final class ResourceManager {
    private final Map<String, String> owners = new TreeMap<>();
    private final Predicate<String> blocked;

    public ResourceManager() { this(owner -> false); }

    ResourceManager(Predicate<String> blocked) { this.blocked = blocked; }

    /** All-or-nothing acquire. Returns null on success, otherwise an explanatory conflict. */
    public synchronized String acquire(String owner, Set<String> resources) {
        validate(owner);
        Objects.requireNonNull(resources, "resources");
        Set<String> requested = new TreeSet<>(resources);
        for (String resource : requested) validate(resource);
        if (!requested.isEmpty() && blocked.test(owner)) return owner + " is preparing an APK change";
        for (String resource : requested) {
            String holder = owners.get(resource);
            if (holder != null && !holder.equals(owner))
                return resource + " is held by " + holder;
        }
        for (String resource : requested) owners.put(resource, owner);
        return null;
    }

    /** Returns conflicting resource -> current owner entries without mutating state. */
    public synchronized Map<String, String> conflicts(String owner, Set<String> resources) {
        validate(owner);
        Objects.requireNonNull(resources, "resources");
        Map<String, String> result = new TreeMap<>();
        for (String resource : resources) {
            validate(resource);
            String holder = owners.get(resource);
            if (holder != null && !holder.equals(owner)) {
                result.put(resource, holder);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    public synchronized String ownerOf(String resource) {
        validate(resource);
        return owners.get(resource);
    }

    public synchronized void release(String owner) {
        validate(owner);
        owners.entrySet().removeIf(entry -> entry.getValue().equals(owner));
    }

    public synchronized void releaseSpecific(String owner, Set<String> resources) {
        validate(owner);
        Objects.requireNonNull(resources, "resources");
        for (String resource : resources) {
            validate(resource);
            if (owner.equals(owners.get(resource))) {
                owners.remove(resource);
            }
        }
    }

    public synchronized Map<String, String> snapshot() {
        return Collections.unmodifiableMap(new TreeMap<>(owners));
    }

    private static void validate(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_.-]{0,63}"))
            throw new IllegalArgumentException("Invalid owner/resource identity: " + id);
    }
}
