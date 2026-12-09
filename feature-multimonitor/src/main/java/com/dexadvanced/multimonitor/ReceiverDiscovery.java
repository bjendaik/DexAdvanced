package com.dexadvanced.multimonitor;

import java.util.LinkedHashMap;
import java.util.Map;

final class ReceiverDiscovery {
    private static final int LIMIT = 48;
    private final Map<String, MiracastPlatform.Receiver> results = new LinkedHashMap<>();

    Map<String, MiracastPlatform.Receiver> results() { return results; }

    void observe(MiracastPlatform.Status status) {
        if (!status.discoveryActive()) return;
        for (var receiver : status.receivers()) {
            if (receiver.available() && !receiver.key().isEmpty()) remember(receiver);
        }
    }

    void remember(MiracastPlatform.Receiver receiver) {
        String key = receiver.key();
        if (!results.containsKey(key) && results.size() == LIMIT) {
            results.remove(results.keySet().iterator().next());
        }
        results.put(key, receiver);
    }
}
