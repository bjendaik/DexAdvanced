package com.dexadvanced.lab;

import java.math.BigInteger;
import java.util.regex.Pattern;

final class ModuleVersion {
    private static final Pattern VERSION = Pattern.compile(
            "(\\d+)\\.(\\d+)\\.(\\d+)(?:-(dev|alpha|beta|rc)(?:\\.?(\\d+))?)?(?:\\+[0-9A-Za-z.-]+)?");

    enum Order { OLDER, SAME, NEWER, INVALID }

    private ModuleVersion() {}

    static boolean valid(String version) {
        return version != null && version.length() <= 96 && VERSION.matcher(version).matches();
    }

    static boolean newer(String candidate, String installed) {
        return compare(candidate, installed) == Order.NEWER;
    }

    static Order compare(String candidate, String installed) {
        if (candidate == null || installed == null || candidate.length() > 96 || installed.length() > 96) {
            return Order.INVALID;
        }
        var next = VERSION.matcher(candidate);
        var current = VERSION.matcher(installed);
        if (!next.matches() || !current.matches()) return Order.INVALID;
        for (int part = 1; part <= 3; part++) {
            int cmp = number(next.group(part)).compareTo(number(current.group(part)));
            if (cmp != 0) return cmp > 0 ? Order.NEWER : Order.OLDER;
        }
        int stage = Integer.compare(rank(next.group(4)), rank(current.group(4)));
        int cmp = stage != 0 ? stage : number(next.group(5)).compareTo(number(current.group(5)));
        if (cmp == 0) return Order.SAME;
        return cmp > 0 ? Order.NEWER : Order.OLDER;
    }

    static boolean permitsReplacement(ModuleReleaseState current, ModuleReleaseState next, boolean experimental) {
        return experimental || current != ModuleReleaseState.STABLE || next == ModuleReleaseState.STABLE;
    }

    private static int rank(String stage) {
        return stage == null ? 4 : ModuleReleaseState.parse(stage).ordinal() - 1;
    }

    private static BigInteger number(String value) {
        return value == null ? BigInteger.ZERO : new BigInteger(value);
    }
}
