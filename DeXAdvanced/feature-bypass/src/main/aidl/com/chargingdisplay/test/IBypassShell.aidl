package com.chargingdisplay.test;

interface IBypassShell {
    boolean restoreLegacyPassThrough() = 4;
    String readProtectionSetting(int settingId) = 2;
    boolean setProtectionSettingIfUnchanged(int settingId, int expected, int desired) = 3;
    void destroy() = 16777114;
}
