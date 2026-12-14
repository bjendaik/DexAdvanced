package com.dexadvanced.multimonitor;

import java.util.Collections;
import java.util.Set;
import java.util.function.Supplier;

final class WiredDisplayPresence {
    private static final long DETACH_GRACE_MS = 1_500;

    private Set<String> lastConfirmedWired = Set.of();
    private long detachedSince = -1;

    boolean confirmDetach(Set<String> activeWired, long now, Supplier<Set<String>> physicalDisplays) {
        if (!activeWired.isEmpty()) {
            detachedSince = -1;
            if (!activeWired.equals(lastConfirmedWired)) {
                Set<String> physical = physicalDisplays.get();
                lastConfirmedWired = activeWired.stream().allMatch(id -> id != null && physical.contains(id))
                        ? Set.copyOf(activeWired) : Set.of();
            }
            return false;
        }
        if (lastConfirmedWired.isEmpty()) return false;

        Set<String> physical = physicalDisplays.get();
        if (physical.isEmpty() || !Collections.disjoint(physical, lastConfirmedWired)) {
            detachedSince = -1;
            return false;
        }
        if (detachedSince < 0) detachedSince = now;
        return now - detachedSince >= DETACH_GRACE_MS;
    }

    boolean awaitingDetachConfirmation() {
        return detachedSince >= 0;
    }
}
