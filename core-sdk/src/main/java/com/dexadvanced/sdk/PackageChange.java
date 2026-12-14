package com.dexadvanced.sdk;

import java.util.List;
import java.util.Set;

/** Serializes APK changes and gives affected functions time to finish before Android can kill them. */
public final class PackageChange {
    @FunctionalInterface
    public interface Cleanup {
        void run() throws Exception;
    }

    private volatile boolean active;
    // null: no preparation; empty: a whole-package change; otherwise only the listed owners.
    private volatile Set<String> preparingOwners;

    public synchronized boolean begin() {
        if (active) return false;
        active = true;
        return true;
    }

    public boolean isActive() { return active; }

    public boolean isPreparing() { return preparingOwners != null; }

    public boolean isPreparingFor(String owner) {
        var owners = preparingOwners;
        return owners != null && (owners.isEmpty() || owners.contains(owner));
    }

    boolean isRemovingOwner(String owner) {
        var owners = preparingOwners;
        return owners != null && owners.contains(owner);
    }

    public void prepare(List<Cleanup> cleanups) throws Exception {
        prepareForOwners(Set.of(), cleanups);
    }

    public synchronized void resumePreparation(Set<String> owners) {
        if (!active || isPreparing()) throw new IllegalStateException("No new APK change to prepare");
        preparingOwners = Set.copyOf(owners);
    }

    public void prepareForOwners(Set<String> owners, List<Cleanup> cleanups) throws Exception {
        resumePreparation(owners);
        Exception failure = null;
        for (Cleanup cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (Exception error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    public synchronized void end() {
        preparingOwners = null;
        active = false;
    }
}
