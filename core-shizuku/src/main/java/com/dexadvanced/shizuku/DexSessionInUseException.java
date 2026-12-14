package com.dexadvanced.shizuku;

/** An installed feature still owns display state that the Base cannot restore on its behalf. */
public final class DexSessionInUseException extends IllegalStateException {
    public DexSessionInUseException() { super("The display still belongs to a Samsung DeX session"); }
}
