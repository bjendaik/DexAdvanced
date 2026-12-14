package com.dexadvanced.shizuku;

interface IWiredDisplayProbe {
    int readState() = 1;
    void destroy() = 16777114;
}
