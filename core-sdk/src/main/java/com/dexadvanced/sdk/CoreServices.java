package com.dexadvanced.sdk;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Shared process-wide Core runtime contracts bridging Host and optional splits without direct coupling. */
public final class CoreServices {
    public record DisplaySignal(int displayId, int width, int height, float rate) {}

    public record DisplayStateSnapshot(
            Boolean wiredDisplayConnected,
            int externalDisplayCount,
            DisplaySignal signal,
            boolean highRefreshOn,
            boolean canToggleHighRefresh,
            boolean usesPhonePanelPacing,
            String highRefreshSystemState,
            String highRefreshOwnership,
            String highRefreshBackend,
            String highRefreshCapability,
            boolean highRefreshExternal,
            String pacingSource,
            String pacingOwnership,
            boolean pacingExternal
    ) {
        public static final DisplayStateSnapshot EMPTY = new DisplayStateSnapshot(
                null, 0, null, false, false, false,
                "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", false,
                "NONE", "NONE", false
        );
    }

    private static final PackageChange PACKAGE_CHANGE = new PackageChange();
    private static final ResourceManager RESOURCES = new ResourceManager(PACKAGE_CHANGE::isRemovingOwner);
    private static final RecoveryRegistry RECOVERY = new RecoveryRegistry();
    private static final AtomicReference<DisplayStateSnapshot> DISPLAY_STATE =
            new AtomicReference<>(DisplayStateSnapshot.EMPTY);
    private static final CopyOnWriteArrayList<Consumer<DisplayStateSnapshot>> DISPLAY_LISTENERS =
            new CopyOnWriteArrayList<>();
    private static final AtomicReference<Object> VIRTUAL_DISPLAY_BRIDGE = new AtomicReference<>();

    private CoreServices() {}

    public static ResourceManager resources() { return RESOURCES; }

    public static PackageChange packageChange() { return PACKAGE_CHANGE; }

    public static RecoveryRegistry recovery() { return RECOVERY; }

    public static DisplayStateSnapshot displayState() { return DISPLAY_STATE.get(); }

    public static void updateDisplayState(DisplayStateSnapshot snapshot) {
        DisplayStateSnapshot next = Objects.requireNonNull(snapshot, "snapshot");
        DISPLAY_STATE.set(next);
        for (Consumer<DisplayStateSnapshot> listener : DISPLAY_LISTENERS) {
            listener.accept(next);
        }
    }

    public static AutoCloseable observeDisplayState(Consumer<DisplayStateSnapshot> listener) {
        Objects.requireNonNull(listener, "listener");
        DISPLAY_LISTENERS.add(listener);
        return () -> DISPLAY_LISTENERS.remove(listener);
    }

    public static void registerVirtualDisplayBridge(Object bridge) {
        VIRTUAL_DISPLAY_BRIDGE.set(bridge);
    }

    public static void unregisterVirtualDisplayBridge(Object bridge) {
        VIRTUAL_DISPLAY_BRIDGE.compareAndSet(bridge, null);
    }

    public static Object virtualDisplayBridge() {
        return VIRTUAL_DISPLAY_BRIDGE.get();
    }
}
