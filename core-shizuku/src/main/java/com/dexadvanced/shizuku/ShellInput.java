package com.dexadvanced.shizuku;

import android.os.Process;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** Input transport inside an authenticated Shizuku UserService. The caller owns its events. */
public final class ShellInput {
    private final Object manager;
    private final Method inject;
    private final Method setDisplay;

    public ShellInput() throws ReflectiveOperationException {
        if (Process.myUid() != 2000) throw new SecurityException("Requires Shizuku shell");
        Class<?> type;
        try {
            type = Class.forName("android.hardware.input.InputManagerGlobal");
        } catch (ClassNotFoundException unavailable) {
            type = Class.forName("android.hardware.input.InputManager");
        }
        manager = type.getMethod("getInstance").invoke(null);
        inject = type.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    public boolean inject(InputEvent event, int displayId, int mode) throws ReflectiveOperationException {
        if (displayId < 0) throw new IllegalArgumentException("An explicit display is required");
        setDisplay.invoke(event, displayId);
        return (Boolean) inject.invoke(manager, event, mode);
    }

    public boolean injectMouse(MotionEvent event, int actionButton, int displayId) throws ReflectiveOperationException {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) throw new IllegalArgumentException("Expected mouse input");
        if (actionButton != 0) MotionEvent.class.getMethod("setActionButton", int.class).invoke(event, actionButton);
        return inject(event, displayId, 0);
    }
}
