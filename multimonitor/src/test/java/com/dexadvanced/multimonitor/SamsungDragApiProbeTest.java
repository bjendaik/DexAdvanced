package com.dexadvanced.multimonitor;

import android.os.IBinder;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SamsungDragApiProbeTest {

    @SuppressWarnings("unused")
    private interface FakeMultiTaskingBinder {
        void notifyWindowDragStarted(int displayId, String tag);
        void notifyWindowDragFinished(int displayId);
        void finishMovingTask(int taskId);
        void cancelCurrentTouch();
        void cancelDragAndDrop();
        void pilferPointers(IBinder token);
        boolean setFlowPointerEnabled(boolean enabled);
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

    @Test public void classifiesPrimaryRelatedAndHazardousMethodsCorrectly() {
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("notifyWindowDragStarted"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("notifyWindowDragFinished"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("resetDragLock"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("releasePointer"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("requestPointerCapture"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("finishMovingTask"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("setFlowPointer"));
        assertEquals(SamsungDragApiProbe.Relevance.HIGH, SamsungDragApiProbe.matchRelevance("pointerChoreographerDump"));

        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getMouseMode"));
        assertEquals(SamsungDragApiProbe.Relevance.RELATED, SamsungDragApiProbe.matchRelevance("getCursorIcon"));
        assertEquals(SamsungDragApiProbe.Relevance.NONE, SamsungDragApiProbe.matchRelevance("getDisplayCount"));

        assertTrue(SamsungDragApiProbe.isHazardousApi("cancelCurrentTouch"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("cancelDragAndDrop"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("finishMovingTask"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("pilferPointers"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("notifyWindowDragStarted"));
        assertTrue(SamsungDragApiProbe.isHazardousApi("notifyWindowDragFinished"));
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

    @Test public void collectDistinguishesProxyAccessibleClassOnlyAndErrorsWithoutInvokingMethods() {
        IBinder fakeInputBinder = (IBinder) java.lang.reflect.Proxy.newProxyInstance(
                IBinder.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                (proxy, method, args) -> null);
        Map<String, IBinder> binders = Map.of("input", fakeInputBinder);
        SamsungDragApiProbe.Backend backend = new SamsungDragApiProbe.Backend() {
            @Override public String[] listServices() {
                return new String[]{"input", "desktopmode", "unrelated"};
            }
            @Override public IBinder getService(String name) {
                if ("desktopmode".equals(name)) {
                    throw new SecurityException("denied desktopmode");
                }
                return binders.get(name);
            }
            @Override public Class<?> loadClass(String className) throws ClassNotFoundException {
                if ("android.hardware.input.IInputManager".equals(className)) return FakeInputInterface.class;
                if ("com.samsung.android.multiwindow.IMultiTaskingBinder".equals(className)) return FakeMultiTaskingBinder.class;
                throw new ClassNotFoundException(className);
            }
            @Override public String interfaceDescriptor(IBinder binder) {
                return "android.hardware.input.IInputManager";
            }
            @Override public Object stubAsInterface(Class<?> ifaceClass, IBinder binder) {
                return ifaceClass == FakeInputInterface.class ? new FakeProxy() : null;
            }
        };

        var report = SamsungDragApiProbe.collect(
                backend, "samsung", "SM-S928B", "e3q", "17", 37, "180000", 2000, 1234, "2026-12-26T00:00:00Z");

        String text = SamsungDragApiProbe.renderReport(report, 40_000);
        assertTrue(text.contains("samsung SM-S928B"));
        assertTrue(text.contains("API 37"));
        assertTrue(text.contains("oneUiPlatform=180000"));
        assertTrue(text.contains("shizukuUid:2000"));
        assertTrue(text.contains("BINDER_PROXY_ACCESSIBLE"));
        assertTrue(text.contains("PERMISSION_VERIFIED=NOT_TESTED"));
        assertTrue(text.contains("NOT_TESTED (read-only probe)"));
        assertTrue(text.contains("SecurityException: denied desktopmode"));
        assertTrue(text.contains("requestPointerCapture"));
        assertTrue(text.contains("notifyWindowDragStarted"));
        assertTrue(text.contains("HAZARDOUS_NOT_CALLED"));
        assertTrue(text.contains("class_only (openSession intentionally NOT called)"));
        assertTrue(text.contains("EXISTS_IN_CLASS"));
        assertTrue(text.contains("do NOT prove invoke permission"));
        assertFalse(text.contains("unrelatedHelper"));
        assertFalse(text.contains("unrelatedInputCall"));
    }

    @Test public void truncationPreservesHighRelevanceCandidatesSection() {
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
                List.of(target));

        String text = SamsungDragApiProbe.renderReport(report, 2_200);
        assertTrue(text.length() <= 2_200);
        assertTrue(text.contains("CANDIDATE WINDOW DRAG LOCK APIS"));
        assertTrue(text.contains("notifyWindowDragFinished"));
        assertTrue(text.contains("TRUNCATED"));
        assertTrue(text.contains("DISCLAIMER"));
    }
}
