package com.nhb.sda;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.nhb.sda.DexScaleController.AspectRatio;

final class PhoneScaleOptions {
    private PhoneScaleOptions() {}

    static List<AspectRatio> ratios(DexScaleController.Info phone) {
        var ratios = new ArrayList<AspectRatio>();
        ratios.add(AspectRatio.DEFAULT);
        AspectRatio nativeRatio = normalizedRatio(phone.initWidth(), phone.initHeight());
        for (AspectRatio ratio : AspectRatio.values()) {
            if (ratio != AspectRatio.DEFAULT && ratio != nativeRatio && !sizes(phone, ratio, "").isEmpty()) ratios.add(ratio);
        }
        return ratios;
    }

    static AspectRatio activeRatio(DexScaleController.Info phone) {
        if (!phone.customSize()) return AspectRatio.DEFAULT;
        AspectRatio active = normalizedRatio(phone.baseWidth(), phone.baseHeight());
        return active == normalizedRatio(phone.initWidth(), phone.initHeight()) ? AspectRatio.DEFAULT : active;
    }

    private static AspectRatio normalizedRatio(int width, int height) {
        return DexScaleController.detectStandardRatio(Math.max(width, height), Math.min(width, height));
    }

    static String label(DexScaleController.Info phone, AspectRatio ratio, String defaultLabel) {
        if (ratio == AspectRatio.DEFAULT) return ratio.label(defaultLabel, phone.initWidth(), phone.initHeight());
        return phone.initWidth() < phone.initHeight() ? ratio.h + ":" + ratio.w : ratio.w + ":" + ratio.h;
    }

    static List<DexScaleController.SizeOption> sizes(DexScaleController.Info phone, AspectRatio ratio, String defaultLabel) {
        boolean portrait = phone.initWidth() < phone.initHeight();
        int longSide = Math.max(phone.initWidth(), phone.initHeight());
        int shortSide = Math.min(phone.initWidth(), phone.initHeight());
        double aspect = ratio == AspectRatio.DEFAULT ? (double) longSide / shortSide : (double) ratio.w / ratio.h;
        double fit = Math.min(longSide, shortSide * aspect);
        var choices = new ArrayList<DexScaleController.SizeOption>();
        for (double fraction : new double[]{0.5, 2.0 / 3.0, 0.75, 5.0 / 6.0, 1}) {
            int longer = even(fit * fraction, longSide);
            int shorter = even(fit * fraction / aspect, shortSide);
            if (shorter < 480 || longer < 480) continue;
            int w = portrait ? shorter : longer;
            int h = portrait ? longer : shorter;
            if (ratio == AspectRatio.DEFAULT && w == phone.initWidth() && h == phone.initHeight()) continue;
            addSize(choices, w, h);
        }
        if (ratio == AspectRatio.DEFAULT) {
            choices.add(new DexScaleController.SizeOption(
                    phone.initWidth() + " × " + phone.initHeight() + " (" + defaultLabel + ")", 0, 0));
        }
        if (phone.customSize() && ratio == activeRatio(phone)) addSize(choices, phone.baseWidth(), phone.baseHeight());
        return choices;
    }

    private static int even(double target, int limit) {
        return Math.min(limit, 2 * (int) Math.round(target / 2));
    }

    private static void addSize(List<DexScaleController.SizeOption> choices, int width, int height) {
        if (choices.stream().noneMatch(size -> size.width() == width && size.height() == height)) {
            choices.add(new DexScaleController.SizeOption(width + " × " + height, width, height));
        }
    }

    static List<DexScaleController.DensityOption> densities(DexScaleController.Info phone, int width, int height,
                                                            int selected, String defaultLabel) {
        int limit = Math.min(640, Math.min(width, height) / 2);
        var options = new ArrayList<>(DexScaleController.densityOptions(phone.initDpi(), width, height, selected, defaultLabel));
        options.removeIf(choice -> (choice.density() == 0 ? phone.initDpi() : choice.density()) > limit);
        if (limit >= 96 && options.stream().noneMatch(
                option -> (option.density() == 0 ? phone.initDpi() : option.density()) == limit)) {
            int percent = Math.round(limit * 100f / phone.initDpi());
            options.add(new DexScaleController.DensityOption(String.format(Locale.ROOT, "%d%% · %d DPI", percent, limit), limit));
        }
        return options;
    }

    static int densityIndex(List<DexScaleController.DensityOption> options, int desiredDpi, int initDpi) {
        int index = 0;
        int nearest = Integer.MAX_VALUE;
        int target = desiredDpi == 0 ? initDpi : desiredDpi;
        for (int i = 0; i < options.size(); i++) {
            int dpi = options.get(i).density() == 0 ? initDpi : options.get(i).density();
            int distance = Math.abs(dpi - target);
            if (distance < nearest) {
                nearest = distance;
                index = i;
            }
        }
        return index;
    }
}
