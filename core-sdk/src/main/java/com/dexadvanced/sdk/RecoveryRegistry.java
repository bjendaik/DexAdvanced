package com.dexadvanced.sdk;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Central registry for persistent recovery journals across Base and installed feature splits. */
public final class RecoveryRegistry {
    public record Item(
            String id,
            String moduleId,
            String title,
            String detail,
            boolean pending,
            boolean recoverableNow,
            boolean corrupted,
            String manualHint
    ) {}

    public interface Provider {
        String moduleId();
        List<Item> inspect(Object context);
        String recover(Object context) throws Exception;
        default boolean canRecoverOnPackageChange() { return false; }
        default boolean canDeferOnRemoval(Object context) { return false; }
    }

    public record RecoveryOutcome(String moduleId, boolean success, String message) {}

    private final Map<String, Provider> providers = new ConcurrentHashMap<>();

    public void register(Provider provider) {
        Objects.requireNonNull(provider, "provider");
        providers.put(provider.moduleId(), provider);
    }

    public void unregister(String moduleId) {
        if (moduleId != null) providers.remove(moduleId);
    }

    public List<Item> inspectAll(Object context) {
        return inspectOwners(context, providers.keySet());
    }

    public List<Item> inspectOwners(Object context, Set<String> owners) {
        List<Item> items = new ArrayList<>();
        List<String> keys = new ArrayList<>(owners);
        Collections.sort(keys);
        for (String key : keys) {
            Provider provider = providers.get(key);
            if (provider == null) continue;
            try {
                List<Item> found = provider.inspect(context);
                if (found != null) items.addAll(found);
            } catch (Exception | LinkageError e) {
                items.add(new Item(
                        key + ".inspect_error",
                        key,
                        key + " recovery check",
                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                        true,
                        false,
                        true,
                        "Open module or check system settings manually."
                ));
            }
        }
        return Collections.unmodifiableList(items);
    }

    public boolean hasPendingOrCorrupted(Object context) {
        for (Item item : inspectAll(context)) {
            if (item.pending() || item.corrupted()) return true;
        }
        return false;
    }

    /** Only providers that explicitly support automatic recovery may write during APK changes. */
    public void prepareForPackageChange(Object context) {
        prepareForOwners(context, Set.copyOf(providers.keySet()));
    }

    /** Inspect and recover only the providers associated with the updated or replaced split. */
    public void prepareForOwners(Object context, Set<String> owners) {
        Set<String> recoverable = new LinkedHashSet<>();
        for (Item item : inspectOwners(context, owners)) {
            Provider provider = providers.get(item.moduleId());
            if (item.corrupted()) throw new IllegalStateException(item.title() + ": " + item.detail());
            if (item.pending() && item.recoverableNow() && provider != null && provider.canRecoverOnPackageChange()) {
                recoverable.add(item.moduleId());
            }
        }
        for (String id : recoverable) {
            try {
                Objects.requireNonNull(providers.get(id), "No recovery provider: " + id).recover(context);
            } catch (Exception | LinkageError error) {
                throw new IllegalStateException(id + ": " + error.getMessage(), error);
            }
        }
        for (Item item : inspectOwners(context, owners)) {
            if (item.pending() || item.corrupted()) throw new IllegalStateException(item.title() + ": " + item.detail());
        }
    }

    /**
     * Removal variant: recovers immediately when possible, blocks on corrupted or non-deferrable
     * journals, and allows removal only when remaining pending items belong to a Base-resident
     * provider that explicitly verifies durable recovery without the removed split.
     */
    public void prepareForRemovalOwners(Object context, Set<String> owners) {
        Set<String> recoverable = new LinkedHashSet<>();
        for (Item item : inspectOwners(context, owners)) {
            Provider provider = providers.get(item.moduleId());
            if (item.corrupted()) throw new IllegalStateException(item.title() + ": " + item.detail());
            if (item.pending() && item.recoverableNow() && provider != null && provider.canRecoverOnPackageChange()) {
                recoverable.add(item.moduleId());
            }
        }
        for (String id : recoverable) {
            Provider provider = Objects.requireNonNull(providers.get(id), "No recovery provider: " + id);
            try {
                provider.recover(context);
            } catch (Exception | LinkageError error) {
                if (!provider.canDeferOnRemoval(context)) {
                    throw new IllegalStateException(id + ": " + error.getMessage(), error);
                }
            }
        }
        for (Item item : inspectOwners(context, owners)) {
            if (item.corrupted()) throw new IllegalStateException(item.title() + ": " + item.detail());
            if (item.pending()) {
                Provider provider = providers.get(item.moduleId());
                if (provider == null || !provider.canDeferOnRemoval(context)) {
                    throw new IllegalStateException(item.title() + ": " + item.detail());
                }
            }
        }
    }

    public RecoveryOutcome recoverModule(Object context, String moduleId) {
        Provider provider = providers.get(moduleId);
        if (provider == null) {
            return new RecoveryOutcome(moduleId, false, "No recovery provider registered for " + moduleId);
        }
        try {
            String msg = provider.recover(context);
            return new RecoveryOutcome(moduleId, true, msg != null ? msg : "Recovered");
        } catch (Exception | LinkageError e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new RecoveryOutcome(moduleId, false, detail);
        }
    }

    public List<RecoveryOutcome> recoverAll(Object context) {
        List<RecoveryOutcome> outcomes = new ArrayList<>();
        Set<String> modules = new TreeSet<>();
        for (Item item : inspectAll(context)) {
            if (item.pending() || item.corrupted()) modules.add(item.moduleId());
        }
        for (String moduleId : modules) {
            outcomes.add(recoverModule(context, moduleId));
        }
        return Collections.unmodifiableList(outcomes);
    }
}
