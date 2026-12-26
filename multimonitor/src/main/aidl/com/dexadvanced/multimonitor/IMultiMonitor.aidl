package com.dexadvanced.multimonitor;

import android.os.Bundle;

interface IMultiMonitor {
    Bundle snapshot() = 0;
    void scan() = 10;
    void connect(String address) = 11;
    void disconnect(String address) = 12;
    void removeSavedReceiver(String address) = 13;
    void restoreWirelessDisplay() = 5;
    void applyPointerLayout(String revision, int movedDisplayId, float x, float y) = 7;
    boolean prepareForPackageChange(boolean wirelessPending, boolean removing) = 14;
    void resumeAfterPackageChange() = 15;
    void restorePointerLayout() = 16;
    void setWindowDragEnabled(boolean enabled) = 17;
    void setWindowDragMode(int mode) = 18;
    void setWindowDragResetDelay(int delayMs) = 19;
    void setWindowDragResetTarget(int target) = 20;
    void setWindowDragEdgeThresholdDp(int thresholdDp) = 21;
    void setFlowPointerToDeviceScreen(boolean enabled) = 22;
    String probeSamsungDragApis() = 23;
    String collectEdgeSnapDiagnostic() = 24;
    String probeNativeTransfer() = 25;
    Bundle listActiveTasks() = 26;
    String testNativeTransfer(int taskId, int targetDisplayId, String methodKey) = 27;
    void setEdgeSnapRecoveryEnabled(boolean enabled) = 28;
    void setNativeTransferMode(int modeCode) = 29;
    String probeDragHandoff() = 30;
    String testExactDeskTransfer(int taskId, int targetDisplayId, int targetDeskId) = 31;
    void setLegacyResetExperiment(boolean enabled, boolean immediateOnDragStart, int targetCode) = 32;
    void setForceDev2Baseline(boolean enabled) = 33;
    void destroy() = 16777114;
}
