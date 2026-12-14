package com.dexadvanced.sdk;

import org.junit.Test;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class CoreContractTest {
    @Test public void newerApiKeepsOldContracts() {
        assertTrue(CoreContract.CURRENT.supports(1, Map.of("shizuku", 1)));
        assertFalse(CoreContract.CURRENT.supports(CoreContract.CURRENT.apiVersion() + 1, Map.of()));
    }

    @Test public void capabilityVersionsAreCheckedIndependently() {
        assertFalse(CoreContract.CURRENT.supports(1, Map.of("not.implemented", 1)));
        assertFalse(CoreContract.CURRENT.supports(1, Map.of("shizuku", Integer.MAX_VALUE)));
        assertFalse(CoreContract.CURRENT.supports(1, Map.of("shizuku", 0)));
    }

    @Test public void runtimePrerequisitesDoNotChangeBinaryCompatibility() {
        assertEquals(CoreContract.Availability.DEVICE_UNSUPPORTED,
                CoreContract.availability(CoreContract.CURRENT, "display.virtual", 31, Set.of(), Set.of()));
        assertEquals(CoreContract.Availability.ACCESS_REQUIRED,
                CoreContract.availability(CoreContract.CURRENT, "display.virtual", 34, Set.of("display"), Set.of()));
        assertEquals(CoreContract.Availability.AVAILABLE,
                CoreContract.availability(CoreContract.CURRENT, "display.virtual", 34, Set.of("display"), Set.of("shizuku")));
        assertTrue(CoreContract.CURRENT.supports(2, Map.of("display.virtual", 1)));
    }
}
