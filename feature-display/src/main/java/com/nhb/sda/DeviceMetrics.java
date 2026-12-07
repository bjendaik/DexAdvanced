package com.nhb.sda;

import android.opengl.EGL14;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;

final class DeviceMetrics {
    private static String renderer;
    private DeviceMetrics() {}

    static Bundle read() {
        Bundle out = new Bundle();
        int cores = Runtime.getRuntime().availableProcessors();
        long maximumCurrent = 0;
        File[] policies = new File("/sys/devices/system/cpu/cpufreq").listFiles(
                (dir, name) -> name.matches("policy[0-9]+"));
        if (policies != null) {
            for (File policy : policies) maximumCurrent = Math.max(maximumCurrent,
                    positiveLong(line(new File(policy, "scaling_cur_freq"))));
        }
        out.putInt("cpuCores", cores);
        out.putLong("cpuMhz", maximumCurrent / 1000);
        out.putString("cpuSoc", Build.SOC_MODEL);
        out.putString("cpu", Build.SOC_MODEL + " · " + cores + " lõi khả dụng"
                + (maximumCurrent == 0 ? "" : " · " + mhz(maximumCurrent / 1000)));
        File kgsl = new File("/sys/class/kgsl/kgsl-3d0");
        String gpu = line(new File(kgsl, "gpu_model"));
        if (!gpu.matches("[A-Za-z0-9][A-Za-z0-9 ._()-]{0,79}")) {
            if (renderer == null) renderer = readRenderer();
            gpu = renderer;
        }
        long clock = positiveLong(line(new File(kgsl, "gpuclk")));
        if (clock == 0) clock = positiveLong(line(new File(kgsl, "devfreq/cur_freq")));
        out.putString("gpuModel", gpu);
        out.putLong("gpuMhz", clock / 1_000_000);
        out.putString("gpu", (gpu.isEmpty() ? "Không đọc được model" : gpu)
                + (clock == 0 ? "" : " · " + mhz(clock / 1_000_000)));
        return out;
    }

    private static String readRenderer() {
        var display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, new int[1], 0, new int[1], 0)) return "";
        var surface = EGL14.EGL_NO_SURFACE;
        var context = EGL14.EGL_NO_CONTEXT;
        try {
            var configs = new android.opengl.EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0)
                    || count[0] == 0) return "";
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                    new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE
                    || !EGL14.eglMakeCurrent(display, surface, surface, context)) return "";
            String name = GLES20.glGetString(GLES20.GL_RENDERER);
            return name == null || name.length() > 100 ? "" : name;
        } catch (RuntimeException ignored) {
            return "";
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
        }
    }

    private static String mhz(long rate) {
        return String.format(Locale.ROOT, "%d MHz", rate);
    }

    private static long positiveLong(String raw) {
        try {
            long value = Long.parseLong(raw);
            return value > 0 && value < 20_000_000_000L ? value : 0;
        } catch (NumberFormatException ignored) { return 0; }
    }

    private static String line(File file) {
        try (var reader = new BufferedReader(new FileReader(file))) {
            String value = reader.readLine();
            return value == null ? "" : value.trim();
        } catch (Exception ignored) { return ""; }
    }
}
