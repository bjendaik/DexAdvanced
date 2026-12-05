package dev.dexweb;

import android.annotation.TargetApi;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@TargetApi(34) // Only used by the Android 14+ DeX Web components.
final class DisplayInput {
    private record Key(long down, int repeats) {}
    private final Map<Integer, Key> held = new LinkedHashMap<>();
    private PlatformDisplays.Info target;
    private final Rect activeArea;
    private int frameWidth;
    private int frameHeight;
    private final Object manager;
    private final Method inject;
    private final Method setId;
    private final Method setButton;
    private int buttons;
    private long downTime;
    private float x;
    private float y;

    DisplayInput(PlatformDisplays.Info target, Rect activeArea, int frameWidth, int frameHeight) throws Exception {
        if (!target.selectable()) throw new IllegalArgumentException("Input yêu cầu màn hình phụ.");
        this.target = target;
        this.activeArea = new Rect(activeArea);
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
        Class<?> global = Class.forName("android.hardware.input.InputManagerGlobal");
        manager = global.getMethod("getInstance").invoke(null);
        inject = global.getMethod("injectInputEvent", InputEvent.class, int.class);
        setId = InputEvent.class.getMethod("setDisplayId", int.class);
        setButton = MotionEvent.class.getMethod("setActionButton", int.class);
    }

    void resize(PlatformDisplays.Info target) {
        this.target = target;
        frameWidth = target.width();
        frameHeight = target.height();
        activeArea.set(0, 0, frameWidth, frameHeight);
        x = clamp(x, 0, frameWidth - 1);
        y = clamp(y, 0, frameHeight - 1);
    }

    void accept(Bundle event) throws Exception {
        String type = event.getString("type", "");
        if (type.equals("kd") || type.equals("ku")) {
            int code = keyCode(event.getString("code", ""));
            if (code != KeyEvent.KEYCODE_UNKNOWN) key(code, type.equals("kd"));
            return;
        }
        float px = event.getFloat("x", Float.NaN) * frameWidth;
        float py = event.getFloat("y", Float.NaN) * frameHeight;
        if (!Float.isFinite(px) || !Float.isFinite(py)) return;
        boolean inside = px >= activeArea.left && px < activeArea.right && py >= activeArea.top && py < activeArea.bottom;
        if (!inside && buttons == 0) return;
        x = clamp((px - activeArea.left) * target.width() / activeArea.width(), 0, target.width() - 1);
        y = clamp((py - activeArea.top) * target.height() / activeArea.height(), 0, target.height() - 1);
        int button = switch (event.getInt("button", -1)) {
            case 0 -> MotionEvent.BUTTON_PRIMARY;
            case 1 -> MotionEvent.BUTTON_TERTIARY;
            case 2 -> MotionEvent.BUTTON_SECONDARY;
            default -> 0;
        };
        switch (type) {
            case "move" -> motion(buttons == 0 ? MotionEvent.ACTION_HOVER_MOVE : MotionEvent.ACTION_MOVE, 0, 0, 0);
            case "down" -> {
                if (button == 0 || (buttons & button) != 0) return;
                if (buttons == 0) {
                    motion(MotionEvent.ACTION_HOVER_MOVE, 0, 0, 0);
                    downTime = SystemClock.uptimeMillis();
                    buttons |= button;
                    motion(MotionEvent.ACTION_DOWN, 0, 0, 0);
                } else {
                    buttons |= button;
                }
                motion(MotionEvent.ACTION_BUTTON_PRESS, button, 0, 0);
            }
            case "up" -> {
                if (button == 0 || (buttons & button) == 0) return;
                buttons &= ~button;
                motion(MotionEvent.ACTION_BUTTON_RELEASE, button, 0, 0);
                if (buttons == 0) motion(MotionEvent.ACTION_UP, 0, 0, 0);
            }
            case "scroll" -> motion(MotionEvent.ACTION_SCROLL, 0,
                    clamp(event.getFloat("h"), -16, 16), clamp(event.getFloat("v"), -16, 16));
            default -> { }
        }
    }

    void release() throws Exception {
        Exception failure = null;
        if (buttons != 0) {
            buttons = 0;
            try { motion(MotionEvent.ACTION_CANCEL, 0, 0, 0); }
            catch (Exception e) { failure = e; }
        }
        for (int code : held.keySet().stream().toList()) {
            try { key(code, false); }
            catch (Exception e) { failure = e; }
        }
        held.clear();
        if (failure != null) throw failure;
    }

    private void key(int code, boolean pressed) throws Exception {
        long now = SystemClock.uptimeMillis();
        Key previous = held.get(code);
        if (!pressed && previous == null) return;
        long down = previous == null ? now : previous.down;
        int repeat = pressed && previous != null ? previous.repeats + 1 : 0;
        if (pressed) held.put(code, new Key(down, repeat));
        else held.remove(code);
        dispatch(new KeyEvent(down, now, pressed ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, code, repeat,
                metaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
    }

    private int metaState() {
        int state = 0;
        for (int key : held.keySet()) {
            state |= switch (key) {
                case KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_LEFT_ON;
                case KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_RIGHT_ON;
                case KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_LEFT_ON;
                case KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_RIGHT_ON;
                case KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_LEFT_ON;
                case KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_RIGHT_ON;
                case KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_LEFT_ON;
                case KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_RIGHT_ON;
                default -> 0;
            };
        }
        return KeyEvent.normalizeMetaState(state);
    }

    private void motion(int action, int button, float h, float v) throws Exception {
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = buttons != 0 ? 1 : 0;
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, h);
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, v);
        long now = SystemClock.uptimeMillis();
        MotionEvent motion = MotionEvent.obtain(downTime == 0 ? now : downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
                metaState(), buttons, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            if (button != 0) setButton.invoke(motion, button);
            dispatch(motion);
        } finally {
            motion.recycle();
        }
    }

    private void dispatch(InputEvent event) throws Exception {
        setId.invoke(event, target.id());
        if (!(Boolean) inject.invoke(manager, event, 0)) {
            throw new IllegalStateException("InputManager từ chối event cho display #" + target.id());
        }
    }

    private static float clamp(float value, float min, float max) {
        return Float.isFinite(value) ? Math.max(min, Math.min(value, max)) : 0;
    }

    private static int keyCode(String code) {
        if (code.length() == 4 && code.startsWith("Key") && code.charAt(3) >= 'A' && code.charAt(3) <= 'Z') {
            return KeyEvent.KEYCODE_A + code.charAt(3) - 'A';
        }
        if (code.length() == 6 && code.startsWith("Digit") && code.charAt(5) >= '0' && code.charAt(5) <= '9') {
            return KeyEvent.KEYCODE_0 + code.charAt(5) - '0';
        }
        if (code.matches("F([1-9]|1[0-2])")) return KeyEvent.KEYCODE_F1 + Integer.parseInt(code.substring(1)) - 1;
        if (code.matches("Numpad[0-9]")) return KeyEvent.KEYCODE_NUMPAD_0 + code.charAt(6) - '0';
        String name = switch (code) {
            case "Enter", "Space", "Tab", "Escape", "Insert", "Minus", "Equal", "Semicolon", "Comma", "Period", "Slash" ->
                    code.toUpperCase(Locale.ROOT).replace("EQUAL", "EQUALS");
            case "Backspace" -> "DEL";
            case "Delete" -> "FORWARD_DEL";
            case "PageUp" -> "PAGE_UP";
            case "PageDown" -> "PAGE_DOWN";
            case "Home" -> "MOVE_HOME";
            case "End" -> "MOVE_END";
            case "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight" -> "DPAD_" + code.substring(5).toUpperCase(Locale.ROOT);
            case "BracketLeft" -> "LEFT_BRACKET";
            case "BracketRight" -> "RIGHT_BRACKET";
            case "Backslash" -> "BACKSLASH";
            case "Quote" -> "APOSTROPHE";
            case "Backquote" -> "GRAVE";
            case "ShiftLeft" -> "SHIFT_LEFT";
            case "ShiftRight" -> "SHIFT_RIGHT";
            case "ControlLeft" -> "CTRL_LEFT";
            case "ControlRight" -> "CTRL_RIGHT";
            case "AltLeft" -> "ALT_LEFT";
            case "AltRight" -> "ALT_RIGHT";
            case "MetaLeft" -> "META_LEFT";
            case "MetaRight" -> "META_RIGHT";
            case "NumpadEnter" -> "NUMPAD_ENTER";
            case "NumpadAdd" -> "NUMPAD_ADD";
            case "NumpadSubtract" -> "NUMPAD_SUBTRACT";
            case "NumpadMultiply" -> "NUMPAD_MULTIPLY";
            case "NumpadDivide" -> "NUMPAD_DIVIDE";
            case "NumpadDecimal" -> "NUMPAD_DOT";
            default -> "";
        };
        return name.isEmpty() ? KeyEvent.KEYCODE_UNKNOWN : KeyEvent.keyCodeFromString("KEYCODE_" + name);
    }
}
