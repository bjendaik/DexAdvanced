package com.dexadvanced.shizuku;

import android.os.Bundle;

interface IDisplayRecoveryShell {
    Bundle inspect() = 0;
    Bundle recover() = 1;
    Bundle discardDisconnected() = 2;
    Bundle clearStaleOnFreshInstall() = 3;
    const int DESTROY_TRANSACTION = 16777114;
    void destroy() = 16777114;
}
