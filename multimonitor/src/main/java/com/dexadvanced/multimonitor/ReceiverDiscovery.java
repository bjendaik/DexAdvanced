package com.dexadvanced.multimonitor;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class ReceiverDiscovery {
    private static final int LIMIT = 48;
    private final Map<String, MiracastPlatform.Receiver> results = new LinkedHashMap<>();
    private final Set<String> carriedOver = new HashSet<>();

    Map<String, MiracastPlatform.Receiver> results() { return results; }

    void beginRound(MiracastPlatform.Status before) {
        results.clear();
        carriedOver.clear();
        for (var receiver : before.receivers()) {
            if (receiver.available() && !receiver.key().isEmpty()) carriedOver.add(receiver.key());
        }
    }

    void observe(MiracastPlatform.Status status) {
        if (!status.discoveryActive()) return;
        for (var receiver : status.receivers()) {
            if (receiver.available() && !receiver.key().isEmpty()) {
                remember(receiver);
            }
        }
        dropStaleResults(status);
    }

    void dropStaleResults(MiracastPlatform.Status status) {
        if (carriedOver.isEmpty()) return;
        // Some firmware retains its available list when a new scan starts.
        var available = new HashSet<String>();
        for (var receiver : status.receivers()) if (receiver.available()) available.add(receiver.key());
        carriedOver.removeIf(address -> {
            if (available.contains(address)) return false;
            results.remove(address);
            return true;
        });
    }

    void remember(MiracastPlatform.Receiver receiver) {
        String key = receiver.key();
        if (!results.containsKey(key) && results.size() == LIMIT) {
            results.remove(results.keySet().iterator().next());
        }
        results.put(key, receiver);
    }
}
