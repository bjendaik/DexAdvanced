package com.dexadvanced.lab;

import java.util.Locale;

enum ModuleReleaseState {
    STABLE, DEV, ALPHA, BETA, RC;

    static ModuleReleaseState parse(String value) {
        return valueOf(value.toUpperCase(Locale.ROOT));
    }

    boolean visible(boolean experimental, boolean installed) {
        return this == STABLE || experimental || installed;
    }
}
