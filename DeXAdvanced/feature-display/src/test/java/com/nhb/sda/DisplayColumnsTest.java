package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DisplayColumnsTest {
    @Test public void expandedNavigationLeavesRoomForBothDisplayCards() {
        int contentDp = 840 - 230 - 40;
        assertTrue(DisplayColumns.fitsSideBySide(contentDp, 1f));
        assertTrue(DisplayColumns.fitsSideBySide(contentDp * 2, 2f));
    }

    @Test public void narrowContentUsesTheScrollableStack() {
        assertFalse(DisplayColumns.fitsSideBySide(559, 1f));
        assertTrue(DisplayColumns.fitsSideBySide(560, 1f));
        assertFalse(DisplayColumns.fitsSideBySide(559 * 2, 2f));
    }
}
