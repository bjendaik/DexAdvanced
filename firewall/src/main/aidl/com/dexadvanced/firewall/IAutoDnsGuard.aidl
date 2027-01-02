package com.dexadvanced.firewall;

interface IAutoDnsGuard {
    String configureAndStart(String configJson);
    String readStatus();
    String stopAndRestore(boolean restoreBackground);
    String resumeAfterExternalChange();
    void destroy();
}
