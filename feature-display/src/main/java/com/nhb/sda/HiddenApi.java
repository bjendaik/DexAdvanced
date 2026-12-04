package com.nhb.sda;

import android.os.IBinder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;

final class HiddenApi {
    private HiddenApi() {}

    static Object call(Object target, String type, String name, Class<?>[] signature, Object... args)
            throws Exception {
        Method method = Class.forName(type).getMethod(name, signature);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        }
    }

    static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getField(name);
        return field.get(target);
    }

    static Object service(String name, String type) throws Exception {
        IBinder binder = (IBinder) call(null, "android.os.ServiceManager", "checkService",
                new Class<?>[]{String.class}, name);
        if (binder == null) throw new IllegalStateException("Không tìm thấy dịch vụ " + name);
        return call(null, type + "$Stub", "asInterface", new Class<?>[]{IBinder.class}, binder);
    }
}
