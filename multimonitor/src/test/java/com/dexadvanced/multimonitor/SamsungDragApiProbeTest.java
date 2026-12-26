package com.dexadvanced.multimonitor;

import android.os.IBinder;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SamsungDragApiProbeTest {

    @SuppressWarnings("unused")
    private interface FakeActivityTaskManager {
        IBinder getMultiTaskingBinder();
    }

    private static class FakeAtmProxy implements FakeActivityTaskManager {
        private final IBinder mtBinder;
        FakeAtmProxy(IBinder mtBinder) { this.mtBinder = mtBinder; }
        @Override public IBinder getMultiTaskingBinder() { return mtBinder; }
    }

    @SuppressWarnings("unused")
    private interface FakeMultiTaskingBinder {
        void notifyWindowDragStarted(int displayId, String tag);
        void notifyWindowDragFinished(int displayId);
        void finishMovingTask(int taskId);
        void cancelCurrentTouch();
        void cancelDragAndDrop();
        void pilferPointers(IBinder token);
        boolean setFlowPointerEnabled(boolean enabled);
        void registerDexSnappingCallback(IBinder cb);
        void unregisterDexSnappingCallback(IBinder cb);
        void scheduleNotifyDexSnappingCallback(int taskId, Object bounds);
        void notifyDragTaskToMoveStarted(int taskId);
        void unrelatedHelper(int x);
        String getPointerCursorPosition(int displayId);
    }

    @SuppressWarnings("unused")
    private interface FakeInputInterface {
        void requestPointerCapture(IBinder token, boolean enabled);
        boolean setFlowPointerToDeviceScreen(boolean enabled);
        int getMouseMode();
        void unrelatedInputCall();
    }

    private static class FakeProxy implements FakeInputInterface {
        @Override public void requestPointerCapture(IBinder token, boolean enabled) {}
        @Override public boolean setFlowPointerToDeviceScreen(boolean enabled) { return false; }
        @Override public int getMouseMode() { return 0; }
        @Override public void unrelatedInputCall() {}
    }

    private static class FakeMtProxy implements FakeMultiTaskingBinder {
        @Override public void notifyWindowDragStarted(int displayId, String tag) {}
        @Override public void notifyWindowDragFinished(int displayId) {}
        @Override public void finishMovingTask(int taskId) {}
        @Override public void cancelCurrentTouch() {}
        @Override public void cancelDragAndDrop() {}
        @Override public void pilferPointers(IBinder token) {}
        @Override public boolean setFlowPointerEnabled(boolean enabled) { return false; }
        @Override public void registerDexSnappingCallback(IBinder cb) {}
        @Override public void unregisterDexSnappingCallback(IBinder cb) {}
        @Override public void scheduleNotifyDexSnappingCallback(int taskId, Object bounds) {}
        @Override public void notifyDragTaskToMoveStarted(int taskId) {}
        @Override public void unrelatedHelper(int x) {}
        @Override public String getPointerCursorPosition(int displayId) { return ""; }
    }

    private static IBinder fakeBinder() {
        return (IBinder) java.lang.reflect.Proxy.newProxyInstance(
                IBinder.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                (proxy, method, args) -> null);
    }

    @Test public void classifiesPrimaryRelatedAndHazardousMethodsCorrectly() {
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("notifyWindowDragStarted"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("notifyWindowDragFinished"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("resetDragLock"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("releasePointer"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("requestPointerCapture"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("finishMovingTask"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("setFlowPointer"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("pointerChoreographerDump"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("registerDexSnappingCallback"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("initDockingBounds"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("repositionTask"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("getTaskPosition"));

        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getMouseMode"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getCursorIcon"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("setSnapEnabled"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getDockSide"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("dismissSplitTask"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getEdgeInset"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getBoundaryMouse"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("toggleFreeform"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getMultiTaskingState"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("setTilingMode"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("isDesktopMode"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("onGestureEdge"));
        assertEquals(SamsungDragApiProbe.Relevance.NONE, SamsungDragApiProbe.matchRelevance("getDisplayCount"));

        assertTrue(SamsungDragApiProbe.isHazardousApi("cancelCurrentTouch"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("cancelDragAndDrop"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("finishMovingTask"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("pilferPointers"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("notifyWindowDragStarted"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("notifyWindowDragFinished"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("scheduleNotifyDexSnappingCallback"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("notifyDragTaskToMoveStarted"));
        assertFalse(SamsungDragApiProbe.isHazardousApi("getMouseMode"));
    }

    @Test public void prioritizesDesktopMultiWindowAndInputServicesBeforeBroadServices() {
        String[] all = {
                "battery",
                "sem_custom",
                "display",
                "wifi",
                "multiwindow",
                "desktopmode",
                "input",
                "input",
                "window",
                "activity_task",
                "knox_custom",
        };
        List<String> picked = SamsungDragApiProbe.prioritizeServices(all, 6);
        assertEquals(6, picked.size());
        assertEquals("activity_task", picked.get(0));
        assertEquals("desktopmode", picked.get(1));
        assertEquals("input", picked.get(2));
        assertEquals("multiwindow", picked.get(3));
        assertEquals("window", picked.get(4));
        assertEquals("display", picked.get(5));
    }

    @Test public void formatsSignaturesWithReturnTypeAndParameters() throws Exception {
        Method m = FakeMultiTaskingBinder.class.getMethod("notifyWindowDragStarted", int.class, String.class);
        String sig = SamsungDragApiProbe.formatSignature(m);
        assertTrue(sig.contains("void"));
        assertTrue(sig.contains("notifyWindowDragStarted(int, java.lang.String)"));
    }

    @Test public void resolvesMultiTaskingBinderViaAtmAndListsAllUnfilteredMethods() {
        IBinder fakeInputBinder = fakeBinder();
        IBinder fakeAtmBinder = fakeBinder();
        IBinder fakeMtBinder = fakeBinder();
        Map<String, IBinder> binders = Map.of(
                "input", fakeInputBinder,
                "activity_task", fakeAtmBinder
        );
        SamsungDragApiProbe.Backend backend = new SamsungDragApiProbe.Backend() {
            @Override public String[] listServices() {
                return new String[]{"input", "activity_task", "desktopmode", "unrelated"};
            }
            @Override public IBinder getService(String name) {
                if ("desktopmode".equals(name)) {
                    throw new SecurityException("denied desktopmode");
                }
                return binders.get(name);
            }
            @Override public Class<?> loadClass(String className) throws ClassNotFoundException {
                if ("android.hardware.input.IInputManager".equals(className)) return FakeInputInterface.class;
                if ("android.app.IActivityTaskManager".equals(className)) return FakeActivityTaskManager.class;
                if ("com.samsung.android.multiwindow.IMultiTaskingBinder".equals(className)) return FakeMultiTaskingBinder.class;
                throw new ClassNotFoundException(className);
            }
            @Override public String interfaceDescriptor(IBinder binder) {
                if (binder == fakeMtBinder) return "com.samsung.android.multiwindow.IMultiTaskingBinder";
                if (binder == fakeAtmBinder) return "android.app.IActivityTaskManager";
                return "android.hardware.input.IInputManager";
            }
            @Override public Object stubAsInterface(Class<?> ifaceClass, IBinder binder) {
                if (ifaceClass == FakeInputInterface.class) return new FakeProxy();
                if (ifaceClass == FakeActivityTaskManager.class) return new FakeAtmProxy(fakeMtBinder);
                if (ifaceClass == FakeMultiTaskingBinder.class) return new FakeMtProxy();
                return null;
            }
        };

        var report = SamsungDragApiProbe.collect(
                backend, "samsung", "SM-S928B", "e3q", "17", 37, "180000", 2000, 1234, "2026-12-26T00:00:00Z");

        String text = SamsungDragApiProbe.renderReport(report, 60_000);
        assertTrue(text.contains("samsung SM-S928B"));
        assertTrue(text.contains("API 37"));
        assertTrue(text.contains("oneUiPlatform=180000"));
        assertTrue(text.contains("shizukuUid:2000"));
        assertTrue(text.contains("IMultiTaskingBinder VIA ActivityTaskManager.getService().getMultiTaskingBinder()"));
        assertTrue(text.contains("resolved_via=ATM.getMultiTaskingBinder()->IBinder->Stub.asInterface"));
        assertTrue(text.contains("registerDexSnappingCallback exists=true"));
        assertTrue(text.contains("unregisterDexSnappingCallback exists=true"));
        assertTrue(text.contains("scheduleNotifyDexSnappingCallback exists=true"));
        assertTrue(text.contains("notifyDragTaskToMoveStarted exists=true"));
        // Unfiltered IMultiTaskingBinder section MUST include non-matching method unrelatedHelper.
        assertTrue(text.contains("IMultiTaskingBinder ALL METHODS (UNFILTERED:"));
        assertTrue(text.contains("unrelatedHelper"));
        // Filtered target sections must NOT include unrelatedInputCall.
        assertFalse(text.contains("unrelatedInputCall"));
        assertTrue(text.contains("BINDER_PROXY_ACCESSIBLE"));
        assertTrue(text.contains("PERMISSION_VERIFIED=NOT_TESTED"));
        assertTrue(text.contains("SecurityException: denied desktopmode"));
        assertTrue(text.contains("HAZARDOUS_NOT_CALLED"));
        assertTrue(text.contains("class_only (openSession intentionally NOT called)"));
        assertTrue(text.contains("do NOT prove invoke permission"));
    }

    @Test public void truncationPreservesMultiTaskingAndHighRelevanceSections() {
        var high = new SamsungDragApiProbe.MethodEntry(
                "notifyWindowDragFinished",
                "public abstract void Fake.notifyWindowDragFinished(int)",
                "void",
                "int",
                "Fake",
                true,
                SamsungDragApiProbe.Relevance.HIGH,
                true,
                true,
                "BINDER_PROXY_ACCESSIBLE",
                "NOT_TESTED (read-only probe)"
        );
        var related = new SamsungDragApiProbe.MethodEntry(
                "somePointerMethod",
                "public abstract void Fake.somePointerMethod(int, int, int)",
                "void",
                "int, int, int",
                "Fake",
                true,
                SamsungDragApiProbe.Relevance.RELATED,
                false,
                true,
                "BINDER_PROXY_ACCESSIBLE",
                "NOT_TESTED (read-only probe)"
        );
        var methods = new java.util.ArrayList<SamsungDragApiProbe.MethodEntry>();
        methods.add(high);
        for (int i = 0; i < 60; i++) {
            methods.add(related);
        }
        var target = new SamsungDragApiProbe.TargetResult(
                "window", "android.view.IWindowManager", "android.view.IWindowManager",
                SamsungDragApiProbe.ProxyStatus.PROXY_OK, "proxy=ok", List.of(), methods, 0);
        var report = new SamsungDragApiProbe.ProbeReport(
                "2026-12-26T00:00:00Z", "samsung", "SM-S928B", "e3q", "17", 37, "180000", 2000, 1,
                1, "", List.of(new SamsungDragApiProbe.DiscoveredService("window", "android.view.IWindowManager", "")),
                null,
                List.of(target));

        String text = SamsungDragApiProbe.renderReport(report, 2_400);
        assertTrue(text.length() <= 2_400);
        assertTrue(text.contains("CANDIDATE WINDOW DRAG / EDGE SNAP APIS"));
        assertTrue(text.contains("notifyWindowDragFinished"));
        assertTrue(text.contains("TRUNCATED"));
        assertTrue(text.contains("DISCLAIMER"));
    }
}
