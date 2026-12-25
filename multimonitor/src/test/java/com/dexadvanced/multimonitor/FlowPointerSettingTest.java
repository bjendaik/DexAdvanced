package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class FlowPointerSettingTest {
    @Test public void parsesSystemSecureFlagValues() {
        assertEquals("include_default_display_in_topology", FlowPointerSetting.KEY);
        assertEquals(1, FlowPointerSetting.parseValue("1"));
        assertEquals(1, FlowPointerSetting.parseValue(" 1\n"));
        assertEquals(0, FlowPointerSetting.parseValue("0"));
        assertEquals(0, FlowPointerSetting.parseValue(" 0 "));
        assertEquals(0, FlowPointerSetting.parseValue(null));
        assertEquals(0, FlowPointerSetting.parseValue(""));
        assertEquals(0, FlowPointerSetting.parseValue("null"));
        assertEquals(-1, FlowPointerSetting.parseValue("invalid"));
    }
}
