package com.dexadvanced.multimonitor;

import org.junit.Test;
import java.util.Set;
import static org.junit.Assert.*;

public class DragCompatStateTest {
    private static final String HEAD = "ChangeId(460405642; name=ENABLE_FLUID_RESIZING; disabled";

    @Test public void noOverrides() {
        var state = DragCompatState.parse(HEAD + "; overridable)");
        assertFalse(state.hasOverride("com.example.app"));
    }

    @Test public void existingTrueFalseAndRangeArePreserved() {
        var state = DragCompatState.parse("Other change\n" + HEAD +
                "; packageOverrides={com.example.on=true, com.example.off=false}; rawOverrides={com.example.on=true, com.example.off=false, com.example.range=[1,55,true]}; overridable)");
        assertTrue(state.enabled("com.example.on"));
        assertTrue(state.hasOverride("com.example.off"));
        assertFalse(state.isOwnedValue("com.example.off"));
        assertTrue(state.hasOverride("com.example.range"));
        assertFalse(state.isOwnedValue("com.example.range"));
    }

    @Test(expected = IllegalArgumentException.class) public void failClosedOnMissingRawOverrides() {
        DragCompatState.parse(HEAD + "; packageOverrides={com.example.on=true}; overridable)");
    }

    @Test(expected = IllegalArgumentException.class) public void failClosedOnUnexpectedChange() {
        DragCompatState.parse("ChangeId(460405642; name=OTHER_FEATURE; disabled; overridable)");
    }

    @Test public void includesSettingsAndHiddenUserAppsButNotSystemUi() {
        var packages = DragCompatState.packages("package:com.example.hidden\npackage:moe.shizuku.privileged.api",
                "  com.example.visible/.Main\n  com.android.systemui/.Main\n  com.sec.android.app.launcher/.Main",
                "package:com.example.hidden\npackage:moe.shizuku.privileged.api\npackage:com.example.visible\npackage:com.android.settings\npackage:com.android.systemui\npackage:com.sec.android.app.launcher");
        assertEquals(Set.of("com.example.hidden", "moe.shizuku.privileged.api", "com.example.visible", "com.android.settings"), packages);
    }
}
