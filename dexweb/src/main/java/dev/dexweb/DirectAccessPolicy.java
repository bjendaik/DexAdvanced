package dev.dexweb;

/**
 * Security and lifecycle rules for DeX Web Direct Access ("Kết nối ngay").
 * Kept Android-free so every policy boundary is unit-tested on the JVM.
 */
final class DirectAccessPolicy {
    private DirectAccessPolicy() {}

    /**
     * An already-authorized browser (holding a valid token for its address) may attach
     * when the phone is unlocked, or while the screen is off if Direct Access is enabled.
     */
    static boolean canAttachAuthorized(boolean phoneUnlocked, boolean directAccess) {
        return phoneUnlocked || directAccess;
    }

    /**
     * A new, unauthorized browser can only be auto-authorized when Direct Access is enabled,
     * the phone is unlocked, and its address was not revoked during this session.
     */
    static boolean canAuthorizeNewBrowser(boolean phoneUnlocked, boolean directAccess, boolean revokedForDirectAccess) {
        return directAccess && phoneUnlocked && !revokedForDirectAccess;
    }

    /**
     * File transfer session / download access for an already-authorized controller peer.
     */
    static boolean canTransferFiles(boolean validPeer, boolean phoneUnlocked, boolean directAccess) {
        return validPeer && (phoneUnlocked || directAccess);
    }

    /**
     * Incoming file upload permission for an already-authorized controller peer.
     */
    static boolean canReceiveUpload(boolean validPeer, boolean phoneUnlocked, boolean directAccess, boolean autoReceive) {
        return validPeer && (autoReceive || phoneUnlocked || directAccess);
    }

    /**
     * Idle timeout only runs when the session is live, Direct Access is OFF, and no browser controls it.
     */
    static boolean shouldScheduleIdleStop(boolean live, boolean directAccess, boolean hasController) {
        return live && !directAccess && !hasController;
    }

    /**
     * Close the idle server only when Direct Access is OFF and idle duration reached timeout.
     */
    static boolean shouldCloseIdleServer(boolean live, boolean directAccess, boolean hasController,
                                         long idleDurationMs, long timeoutMs) {
        return shouldScheduleIdleStop(live, directAccess, hasController) && idleDurationMs >= timeoutMs;
    }

    /**
     * Paired (remembered) permissions are kept after disconnect; temporary direct-access permissions
     * are only kept while Direct Access stays enabled.
     */
    static boolean shouldRetainOnDisconnect(boolean remembered, boolean directAccess) {
        return remembered || directAccess;
    }
}
