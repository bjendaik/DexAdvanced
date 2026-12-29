package dev.dexweb;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class DirectAccessPolicyTest {
    @Test
    public void authorizedBrowserCanReconnectWhenScreenOffOnlyWithDirectAccess() {
        assertTrue(DirectAccessPolicy.canAttachAuthorized(false, true));
        assertTrue(DirectAccessPolicy.canAttachAuthorized(true, false));
        assertTrue(DirectAccessPolicy.canAttachAuthorized(true, true));
        assertFalse(DirectAccessPolicy.canAttachAuthorized(false, false));
    }

    @Test
    public void unauthorizedBrowserCannotBypassLockScreen() {
        assertFalse(DirectAccessPolicy.canAuthorizeNewBrowser(false, true, false));
        assertFalse(DirectAccessPolicy.canAuthorizeNewBrowser(false, false, false));
        assertFalse(DirectAccessPolicy.canAuthorizeNewBrowser(true, false, false));
        assertFalse(DirectAccessPolicy.canAuthorizeNewBrowser(true, true, true));
        assertTrue(DirectAccessPolicy.canAuthorizeNewBrowser(true, true, false));
    }

    @Test
    public void fileTransferWorksWhenScreenOffForAuthorizedPeerWithDirectAccess() {
        assertTrue(DirectAccessPolicy.canTransferFiles(true, false, true));
        assertFalse(DirectAccessPolicy.canTransferFiles(true, false, false));
        assertFalse(DirectAccessPolicy.canTransferFiles(false, true, true));

        assertTrue(DirectAccessPolicy.canReceiveUpload(true, false, true, false));
        assertTrue(DirectAccessPolicy.canReceiveUpload(true, false, false, true));
        assertFalse(DirectAccessPolicy.canReceiveUpload(true, false, false, false));
        assertFalse(DirectAccessPolicy.canReceiveUpload(false, true, true, true));
    }

    @Test
    public void idleTimeoutIsSuppressedWhileDirectAccessEnabledAndRestoredWhenDisabled() {
        assertFalse(DirectAccessPolicy.shouldScheduleIdleStop(true, true, false));
        assertFalse(DirectAccessPolicy.shouldCloseIdleServer(true, true, false, 600_000L, 60_000L));

        assertTrue(DirectAccessPolicy.shouldScheduleIdleStop(true, false, false));
        assertFalse(DirectAccessPolicy.shouldCloseIdleServer(true, false, false, 59_999L, 60_000L));
        assertTrue(DirectAccessPolicy.shouldCloseIdleServer(true, false, false, 60_000L, 60_000L));

        assertFalse(DirectAccessPolicy.shouldScheduleIdleStop(true, false, true));
        assertFalse(DirectAccessPolicy.shouldScheduleIdleStop(false, false, false));
    }

    @Test
    public void temporaryPermissionClearedAfterDisconnectWhenDirectAccessDisabled() {
        assertTrue(DirectAccessPolicy.shouldRetainOnDisconnect(true, false));
        assertTrue(DirectAccessPolicy.shouldRetainOnDisconnect(true, true));
        assertTrue(DirectAccessPolicy.shouldRetainOnDisconnect(false, true));
        assertFalse(DirectAccessPolicy.shouldRetainOnDisconnect(false, false));
    }
}
