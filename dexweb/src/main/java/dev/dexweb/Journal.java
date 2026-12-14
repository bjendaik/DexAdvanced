package dev.dexweb;

import android.util.Log;

final class Journal {
    private Journal() {}

    static void add(String message) {
        Log.i("DeXWeb", message);
    }
}
