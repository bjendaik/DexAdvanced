package com.dexadvanced.multimonitor;

import org.junit.Test;
import java.util.Set;
import static org.junit.Assert.*;

public class WiredDisplayPresenceTest {
    @Test
    public void confirmsDetachOnlyAfterConfirmedPhysicalRemovalAndGracePeriod() {
        var presence = new WiredDisplayPresence();
        Set<String> wired = Set.of("local:100");
        Set<String> phoneOnly = Set.of("local:0");
        Set<String> phoneAndWired = Set.of("local:0", "local:100");

        assertFalse(presence.confirmDetach(wired, 1_000L, () -> phoneAndWired));
        assertFalse(presence.awaitingDetachConfirmation());

        // Physical display still present -> do not disconnect even if active list momentarily drops it.
        assertFalse(presence.confirmDetach(Set.of(), 2_000L, () -> phoneAndWired));
        assertFalse(presence.awaitingDetachConfirmation());

        // Unavailable physical display query (empty set) -> do not treat as physical detach.
        assertFalse(presence.confirmDetach(Set.of(), 2_500L, Set::of));
        assertFalse(presence.awaitingDetachConfirmation());

        // Physical wired display removed (only phone panel remains) -> waits 1,500ms grace period.
        assertFalse(presence.confirmDetach(Set.of(), 3_000L, () -> phoneOnly));
        assertTrue(presence.awaitingDetachConfirmation());
        assertFalse(presence.confirmDetach(Set.of(), 4_499L, () -> phoneOnly));
        assertTrue(presence.confirmDetach(Set.of(), 4_500L, () -> phoneOnly));
    }
}
