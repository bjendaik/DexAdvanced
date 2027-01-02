package com.dexadvanced.firewall;

interface IFirewallService {
    String probeFirewall();
    String listInstalledApps();
    byte[] loadAppIconPng(String packageName, int userId, int sizePx);
    String setChain3Enabled(boolean enabled);
    String setPackageNetworkingEnabled(String packageName, int userId, int expectedUid, boolean enabled, boolean useUserFlag);
    String readPackageFirewallState(String packageName, int userId, int expectedUid, boolean useUserFlag);
    String readPrivateDnsState();
    String applyPrivateDns(String mode, String specifier);
    String probeDnsResolution();
    void destroy();
}
