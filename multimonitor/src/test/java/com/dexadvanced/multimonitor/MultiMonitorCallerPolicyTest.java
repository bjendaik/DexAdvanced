package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class MultiMonitorCallerPolicyTest {
    @Test public void rejectsNonShellServiceProcessUid() {
        var decision = MultiMonitorService.verifyCaller(
                10345, 10345, "com.dexadvanced.app", 10345, false,
                lookup(10345, "com.dexadvanced.app"));
        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("myUid=10345"));
        assertTrue(decision.reason().contains("callingUid=10345"));
        assertTrue(decision.reason().contains("ownerUid=10345"));
        assertTrue(decision.reason().contains("packageName=com.dexadvanced.app"));
    }

    @Test public void acceptsLivePackageUidEvenWhenConstructorUidWasStaleOrInvalid() {
        var decision = MultiMonitorService.verifyCaller(
                2000, 10399, "com.dexadvanced.app", 2000, false,
                lookup(10399, "com.dexadvanced.app"));
        assertTrue(decision.allowed());
        assertEquals(10399, decision.resolvedUid());
    }

    @Test public void acceptsSecondaryUserSameAppWhenPackagesForUidMatches() {
        var decision = MultiMonitorService.verifyCaller(
                2000, 1010399, "com.dexadvanced.app", 10399, false,
                new MultiMonitorService.PackageLookup() {
                    @Override public int packageUid(String pkg) { return 10399; }
                    @Override public String[] packagesForUid(int uid) {
                        return uid == 1010399 ? new String[]{"com.dexadvanced.app"} : null;
                    }
                });
        assertTrue(decision.allowed());
        assertEquals(1010399, decision.resolvedUid());
    }

    @Test public void rejectsArbitraryOtherAppUid() {
        var decision = MultiMonitorService.verifyCaller(
                2000, 10555, "com.dexadvanced.app", 10399, false,
                new MultiMonitorService.PackageLookup() {
                    @Override public int packageUid(String pkg) { return 10399; }
                    @Override public String[] packagesForUid(int uid) { return new String[]{"com.other.app"}; }
                });
        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("callingUid=10555"));
        assertTrue(decision.reason().contains("pmUid=10399"));
        assertTrue(decision.reason().contains("com.other.app"));
    }

    @Test public void rejectsSystemAndShellCallersForRegularRpcAndAllowsShellForDestroy() {
        var rpcShell = MultiMonitorService.verifyCaller(
                2000, 2000, "com.dexadvanced.app", 10399, false,
                lookup(10399, "com.dexadvanced.app"));
        assertFalse(rpcShell.allowed());

        var rpcRoot = MultiMonitorService.verifyCaller(
                2000, 0, "com.dexadvanced.app", 10399, true,
                lookup(10399, "com.dexadvanced.app"));
        assertFalse(rpcRoot.allowed());

        var destroyShell = MultiMonitorService.verifyCaller(
                2000, 2000, "com.dexadvanced.app", 10399, true,
                lookup(10399, "com.dexadvanced.app"));
        assertTrue(destroyShell.allowed());
    }

    @Test public void rejectsSystemAndroidPackageContext() {
        var decision = MultiMonitorService.verifyCaller(
                2000, 10399, "android", 1000, false,
                lookup(1000, "com.dexadvanced.app"));
        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("packageName=android"));
    }

    private static MultiMonitorService.PackageLookup lookup(int pmUid, String pkg) {
        return new MultiMonitorService.PackageLookup() {
            @Override public int packageUid(String p) { return p.equals(pkg) ? pmUid : -1; }
            @Override public String[] packagesForUid(int uid) { return uid == pmUid ? new String[]{pkg} : null; }
        };
    }
}
