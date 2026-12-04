package com.chargingdisplay.test;

interface IChargingProbe {
    int processUid() = 0;
    String runReadOnly(int probe) = 1;
    void destroy() = 16777114;
}
