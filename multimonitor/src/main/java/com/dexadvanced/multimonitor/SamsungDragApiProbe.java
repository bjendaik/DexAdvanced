package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.IBinder;
import android.os.Process;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Strictly read-only reflection and Binder descriptor probe for Samsung native Window Drag /
 * PointerChoreographer APIs. Never invokes state-changing methods, never creates virtual input
 * or displays, and never sends ACTION_UP/ACTION_CANCEL.
 */
final class SamsungDragApiProbe {
    static final int MAX_REPORT_CHARS = 180_000;
    static final int MAX_DISCOVERED_SERVICES = 48;
    static final int MAX_RELATED_PER_TARGET = 40;

    private static final String[] PRIMARY_METHOD_TOKENS = {
            "notifywindowdragstarted",
            "notifywindowdragfinished",
            "windowdrag",
            "pointerchoreographer",
            "resetdrag",
            "releasepointer",
            "pointercapture",
            "finishmoving",
            "flowpointer",
            "draglock",
            "resetpointer",
            "resetmouse",
            "cancelcurrenttouch",
            "canceldrag",
            "draganddrop",
            "pilferpointer",
            "transferpointer",
            "movingtask",
            "setpointerdisplay",
            "cursorposition",
            "pointertopology",
            "requestpointer",
            "displaytopology",
            "defaultdisplayintopology",
            "startmovingtask",
    };

    private static final String[] RELATED_METHOD_TOKENS = {
            "drag",
            "pointer",
            "cursor",
            "mouse",
            "moving",
            "choreographer",
            "pilfer",
            "topology",
            "touchdown",
            "inputtransfer",
            "transfertouch",
            "capturepointer",
            "dexmouse",
            "dexpointer",
            "mouselock",
            "grab",
    };

    private static final String[] HAZARDOUS_METHOD_NAMES = {
            "cancelcurrenttouch",
            "canceldraganddrop",
            "finishmovingtask",
            "pilferpointers",
            "notifywindowdragstarted",
            "notifywindowdragfinished",
            "opensession",
    };

    private static final String[] PRIORITY_SERVICE_TOKENS = {
            "desktopmode",
            "desktop",
            "dex",
            "multiwindow",
            "multi_window",
            "multitasking",
            "multi_tasking",
            "input",
            "pointer",
            "cursor",
            "mouse",
            "window",
            "activity_task",
            "drag",
    };

    private static final String[] BROAD_SERVICE_TOKENS = {
            "display",
            "task",
            "wm",
            "atm",
            "sem",
            "spen",
            "air",
            "cocktail",
            "knox",
            "oneui",
    };

    record FixedTarget(String serviceName, String interfaceName, boolean classOnly) {}

    private static final FixedTarget[] FIXED_TARGETS = {
            new FixedTarget("window", "android.view.IWindowManager", false),
            new FixedTarget("", "android.view.IWindowSession", true),
            new FixedTarget("input", "android.hardware.input.IInputManager", false),
            new FixedTarget("", "android.hardware.input.InputManagerGlobal", true),
            new FixedTarget("activity_task", "android.app.IActivityTaskManager", false),
            new FixedTarget("multi_tasking", "com.samsung.android.multiwindow.IMultiTaskingBinder", false),
            new FixedTarget("multitasking", "com.samsung.android.multiwindow.IMultiTaskingBinder", false),
            new FixedTarget("multiwindow", "com.samsung.android.multiwindow.IMultiTaskingBinder", false),
            new FixedTarget("multi_window", "com.samsung.android.multiwindow.IMultiTaskingBinder", false),
            new FixedTarget("desktopmode", "com.samsung.android.desktopmode.IDesktopMode", false),
            new FixedTarget("sem_desktop_mode", "com.samsung.android.desktopmode.IDesktopMode", false),
            new FixedTarget("desktop_mode", "com.samsung.android.desktopmode.IDesktopMode", false),
            new FixedTarget("sem_input", "com.samsung.android.hardware.input.ISemInputManager", false),
            new FixedTarget("sem_window", "com.samsung.android.view.ISemWindowManager", false),
            new FixedTarget("", "com.samsung.android.multiwindow.MultiWindowManager", true),
            new FixedTarget("", "com.samsung.android.desktopmode.SemDesktopModeManager", true),
            new FixedTarget("", "com.samsung.android.hardware.input.SemInputManager", true),
            new FixedTarget("", "com.samsung.android.view.SemWindowManager", true),
            new FixedTarget("", "android.hardware.input.InputManager", true),
    };

    enum Relevance { NONE, RELATED, HIGH }

    enum ProxyStatus {
        PROXY_OK,
        SERVICE_NULL,
        CLASS_ONLY,
        DESCRIPTOR_OK_NO_STUB,
        DESCRIPTOR_MISMATCH,
        CLASS_NOT_FOUND,
        ERROR
    }

    record DiscoveredService(String name, String descriptor, String error) {}

    record MethodEntry(
            String name,
            String signature,
            String returnType,
            String parameterTypes,
            String declaringClass,
            boolean declaredDirectly,
            Relevance relevance,
            boolean hazardous,
            boolean existsInClass,
            String binderAccess,
            String invokePermission
    ) {}

    record TargetResult(
            String serviceName,
            String targetClass,
            String descriptor,
            ProxyStatus proxyStatus,
            String statusDetail,
            List<String> errors,
            List<MethodEntry> methods,
            int droppedRelatedCount
    ) {}

    record ProbeReport(
            String timestampIso,
            String manufacturer,
            String model,
            String device,
            String androidRelease,
            int androidApi,
            String oneUiPlatform,
            int shizukuUid,
            int pid,
            int totalServicesListed,
            String listServicesError,
            List<DiscoveredService> discoveredServices,
            List<TargetResult> targets
    ) {}

    interface Backend {
        String[] listServices() throws Exception;
        IBinder getService(String name) throws Exception;
        Class<?> loadClass(String className) throws ClassNotFoundException;
        String interfaceDescriptor(IBinder binder) throws Exception;
        Object stubAsInterface(Class<?> ifaceClass, IBinder binder) throws Exception;
    }

    private SamsungDragApiProbe() {}

    static String run() {
        Backend backend = new AndroidBackend();
        ProbeReport report = collect(
                backend,
                safeStr(() -> Build.MANUFACTURER),
                safeStr(() -> Build.MODEL),
                safeStr(() -> Build.DEVICE),
                safeStr(() -> Build.VERSION.RELEASE),
                safeInt(() -> Build.VERSION.SDK_INT, -1),
                readOneUiPlatform(),
                safeInt(Process::myUid, -1),
                safeInt(Process::myPid, -1),
                Instant.now().toString()
        );
        return renderReport(report, MAX_REPORT_CHARS);
    }

    static ProbeReport collect(
            Backend backend,
            String manufacturer,
            String model,
            String device,
            String androidRelease,
            int androidApi,
            String oneUiPlatform,
            int shizukuUid,
            int pid,
            String timestampIso
    ) {
        int totalServices = 0;
        String listError = "";
        List<DiscoveredService> discovered = new ArrayList<>();
        Set<String> fixedServiceNames = new LinkedHashSet<>();
        for (FixedTarget t : FIXED_TARGETS) {
            if (!t.serviceName().isEmpty()) {
                fixedServiceNames.add(t.serviceName());
            }
        }

        String[] rawServices = null;
        try {
            rawServices = backend.listServices();
            if (rawServices != null) {
                totalServices = rawServices.length;
            }
        } catch (Throwable err) {
            listError = compactError(err);
        }

        List<String> matchedServiceNames = prioritizeServices(rawServices, MAX_DISCOVERED_SERVICES);
        Map<String, String> serviceDescriptors = new LinkedHashMap<>();
        Map<String, String> serviceErrors = new LinkedHashMap<>();
        for (String name : matchedServiceNames) {
            String desc = "";
            String err = "";
            try {
                IBinder binder = backend.getService(name);
                if (binder == null) {
                    err = "SERVICE_NULL";
                } else {
                    desc = nonNull(backend.interfaceDescriptor(binder));
                    serviceDescriptors.put(name, desc);
                }
            } catch (Throwable ex) {
                err = compactError(ex);
                serviceErrors.put(name, err);
            }
            discovered.add(new DiscoveredService(name, desc, err));
        }

        List<TargetResult> targets = new ArrayList<>();
        Set<String> probedKeys = new LinkedHashSet<>();

        for (FixedTarget ft : FIXED_TARGETS) {
            String key = ft.serviceName() + "|" + ft.interfaceName();
            if (!probedKeys.add(key)) continue;
            targets.add(probeTarget(backend, ft.serviceName(), ft.interfaceName(), ft.classOnly()));
        }

        // Probe dynamically discovered services whose descriptor or class differs from already-probed targets.
        for (DiscoveredService ds : discovered) {
            if (ds.descriptor().isEmpty() || ds.descriptor().startsWith("android.os.I")) continue;
            String key = ds.name() + "|" + ds.descriptor();
            if (!probedKeys.add(key)) continue;
            // Skip duplicate service+interface combos already covered with fixed targets.
            if (fixedServiceNames.contains(ds.name())) {
                boolean alreadySameDesc = targets.stream().anyMatch(t ->
                        t.serviceName().equals(ds.name()) && ds.descriptor().equals(t.targetClass()));
                if (alreadySameDesc) continue;
            }
            targets.add(probeTarget(backend, ds.name(), ds.descriptor(), false));
        }

        return new ProbeReport(
                timestampIso,
                manufacturer,
                model,
                device,
                androidRelease,
                androidApi,
                oneUiPlatform,
                shizukuUid,
                pid,
                totalServices,
                listError,
                discovered,
                targets
        );
    }

    private static TargetResult probeTarget(Backend backend, String serviceName, String className, boolean classOnly) {
        List<String> errors = new ArrayList<>();
        String descriptor = "";
        ProxyStatus status;
        String statusDetail;
        IBinder binder = null;

        if (!classOnly && !serviceName.isEmpty()) {
            try {
                binder = backend.getService(serviceName);
                if (binder == null) {
                    status = ProxyStatus.SERVICE_NULL;
                    statusDetail = "ServiceManager.getService(\"" + serviceName + "\") returned null";
                } else {
                    try {
                        descriptor = nonNull(backend.interfaceDescriptor(binder));
                    } catch (Throwable ex) {
                        errors.add("getInterfaceDescriptor: " + compactError(ex));
                    }
                    status = ProxyStatus.DESCRIPTOR_OK_NO_STUB;
                    statusDetail = descriptor.isEmpty() ? "binder_obtained_empty_descriptor" : "binder_obtained";
                }
            } catch (Throwable ex) {
                status = ProxyStatus.ERROR;
                statusDetail = "getService failed";
                errors.add("getService(" + serviceName + "): " + compactError(ex));
            }
        } else {
            status = ProxyStatus.CLASS_ONLY;
            statusDetail = className.equals("android.view.IWindowSession")
                    ? "class_only (openSession intentionally NOT called)"
                    : "class_only (read-only reflection)";
        }

        String classToLoad = !className.isEmpty() ? className : descriptor;
        Class<?> loaded = null;
        try {
            loaded = backend.loadClass(classToLoad);
        } catch (Throwable ex) {
            if (!descriptor.isEmpty() && !descriptor.equals(classToLoad)) {
                errors.add("loadClass(" + classToLoad + "): " + compactError(ex));
                classToLoad = descriptor;
                try {
                    loaded = backend.loadClass(descriptor);
                } catch (Throwable ex2) {
                    errors.add("loadClass(" + descriptor + "): " + compactError(ex2));
                }
            } else {
                errors.add("loadClass(" + classToLoad + "): " + compactError(ex));
            }
        }

        if (loaded == null) {
            ProxyStatus finalStatus = (status == ProxyStatus.SERVICE_NULL)
                    ? ProxyStatus.SERVICE_NULL
                    : (binder != null ? ProxyStatus.DESCRIPTOR_OK_NO_STUB : ProxyStatus.CLASS_NOT_FOUND);
            return new TargetResult(serviceName, classToLoad, descriptor, finalStatus, statusDetail, errors, List.of(), 0);
        }

        if (binder != null) {
            if (!descriptor.isEmpty() && !descriptor.equals(classToLoad) && !descriptor.equals(loaded.getName())) {
                status = ProxyStatus.DESCRIPTOR_MISMATCH;
                statusDetail = "expected=" + loaded.getName() + " actual=" + descriptor;
            } else {
                try {
                    Object proxy = backend.stubAsInterface(loaded, binder);
                    if (proxy != null) {
                        status = ProxyStatus.PROXY_OK;
                        statusDetail = "proxy=" + proxy.getClass().getName();
                    } else {
                        status = ProxyStatus.DESCRIPTOR_OK_NO_STUB;
                        statusDetail = "Stub.asInterface returned null";
                    }
                } catch (Throwable ex) {
                    status = ProxyStatus.DESCRIPTOR_OK_NO_STUB;
                    statusDetail = "Stub.asInterface unavailable";
                    errors.add("asInterface(" + loaded.getName() + "): " + compactError(ex));
                }
            }
        }

        String binderAccess = binderAccessLabel(status);
        List<MethodEntry> collected = new ArrayList<>();
        Set<String> seenSignatures = new LinkedHashSet<>();
        int droppedRelated = 0;
        List<MethodEntry> relatedBuffer = new ArrayList<>();

        collectMethods(loaded, true, binderAccess, collected, relatedBuffer, seenSignatures, errors);
        collectMethods(loaded, false, binderAccess, collected, relatedBuffer, seenSignatures, errors);

        collected.sort(Comparator.comparing(MethodEntry::signature));
        relatedBuffer.sort(Comparator.comparing(MethodEntry::signature));
        if (relatedBuffer.size() > MAX_RELATED_PER_TARGET) {
            droppedRelated = relatedBuffer.size() - MAX_RELATED_PER_TARGET;
            collected.addAll(relatedBuffer.subList(0, MAX_RELATED_PER_TARGET));
        } else {
            collected.addAll(relatedBuffer);
        }

        return new TargetResult(serviceName, loaded.getName(), descriptor, status, statusDetail, errors, collected, droppedRelated);
    }

    private static void collectMethods(
            Class<?> targetClass,
            boolean declaredOnly,
            String binderAccess,
            List<MethodEntry> highOut,
            List<MethodEntry> relatedOut,
            Set<String> seenSignatures,
            List<String> errors
    ) {
        Method[] methods;
        try {
            methods = declaredOnly ? targetClass.getDeclaredMethods() : targetClass.getMethods();
        } catch (Throwable ex) {
            errors.add((declaredOnly ? "getDeclaredMethods" : "getMethods") + "(" + targetClass.getName() + "): " + compactError(ex));
            return;
        }
        for (Method method : methods) {
            String name = method.getName();
            Relevance rel = matchRelevance(name);
            if (rel == Relevance.NONE) continue;
            String sig;
            try {
                sig = formatSignature(method);
            } catch (Throwable ex) {
                errors.add("formatSignature(" + name + "): " + compactError(ex));
                continue;
            }
            if (!seenSignatures.add(sig)) continue;
            String params = formatParameterTypes(method.getParameterTypes());
            String ret = typeLabel(method.getReturnType());
            String declaring = method.getDeclaringClass().getName();
            MethodEntry entry = new MethodEntry(
                    name,
                    sig,
                    ret,
                    params,
                    declaring,
                    declaredOnly && declaring.equals(targetClass.getName()),
                    rel,
                    isHazardousApi(name),
                    true,
                    binderAccess,
                    "NOT_TESTED (read-only probe)"
            );
            if (rel == Relevance.HIGH) {
                highOut.add(entry);
            } else {
                relatedOut.add(entry);
            }
        }
    }

    static Relevance matchRelevance(String methodName) {
        if (methodName == null || methodName.isEmpty()) return Relevance.NONE;
        String lower = methodName.toLowerCase(Locale.ROOT);
        for (String token : PRIMARY_METHOD_TOKENS) {
            if (lower.contains(token)) return Relevance.HIGH;
        }
        for (String token : RELATED_METHOD_TOKENS) {
            if (lower.contains(token)) return Relevance.RELATED;
        }
        return Relevance.NONE;
    }

    static boolean isHazardousApi(String methodName) {
        if (methodName == null) return false;
        String lower = methodName.toLowerCase(Locale.ROOT);
        for (String hazardous : HAZARDOUS_METHOD_NAMES) {
            if (lower.equals(hazardous)) return true;
        }
        return false;
    }

    static int servicePriorityScore(String serviceName) {
        if (serviceName == null || serviceName.isEmpty()) return -1;
        String lower = serviceName.toLowerCase(Locale.ROOT);
        for (String token : PRIORITY_SERVICE_TOKENS) {
            if (lower.contains(token)) return 2;
        }
        for (String token : BROAD_SERVICE_TOKENS) {
            if (lower.contains(token)) return 1;
        }
        return 0;
    }

    static List<String> prioritizeServices(String[] allServices, int maxCount) {
        if (allServices == null || allServices.length == 0 || maxCount <= 0) return List.of();
        List<String> priority = new ArrayList<>();
        List<String> broad = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : allServices) {
            if (raw == null || raw.isBlank() || !seen.add(raw)) continue;
            int score = servicePriorityScore(raw);
            if (score == 2) priority.add(raw);
            else if (score == 1) broad.add(raw);
        }
        priority.sort(String::compareToIgnoreCase);
        broad.sort(String::compareToIgnoreCase);
        List<String> out = new ArrayList<>(Math.min(maxCount, priority.size() + broad.size()));
        for (String s : priority) {
            if (out.size() >= maxCount) break;
            out.add(s);
        }
        for (String s : broad) {
            if (out.size() >= maxCount) break;
            out.add(s);
        }
        return out;
    }

    static String binderAccessLabel(ProxyStatus status) {
        return switch (status) {
            case PROXY_OK -> "BINDER_PROXY_ACCESSIBLE";
            case DESCRIPTOR_OK_NO_STUB -> "BINDER_DESCRIPTOR_ONLY (no Stub proxy)";
            case DESCRIPTOR_MISMATCH -> "BINDER_DESCRIPTOR_MISMATCH";
            case CLASS_ONLY -> "CLASS_ONLY (not bound via Binder)";
            case SERVICE_NULL -> "SERVICE_NULL";
            case CLASS_NOT_FOUND -> "CLASS_NOT_FOUND";
            case ERROR -> "ERROR";
        };
    }

    static String formatSignature(Method method) {
        int mods = method.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE | Modifier.STATIC | Modifier.ABSTRACT | Modifier.FINAL);
        String modStr = Modifier.toString(mods);
        String prefix = modStr.isEmpty() ? "" : modStr + " ";
        return prefix + typeLabel(method.getReturnType()) + " "
                + method.getDeclaringClass().getName() + "." + method.getName()
                + "(" + formatParameterTypes(method.getParameterTypes()) + ")";
    }

    static String formatParameterTypes(Class<?>[] params) {
        if (params == null || params.length == 0) return "";
        String[] labels = new String[params.length];
        for (int i = 0; i < params.length; i++) {
            labels[i] = typeLabel(params[i]);
        }
        return String.join(", ", labels);
    }

    static String typeLabel(Class<?> type) {
        if (type == null) return "unknown";
        if (type.isArray()) {
            return typeLabel(type.getComponentType()) + "[]";
        }
        return type.getName();
    }

    static String renderReport(ProbeReport report, int maxChars) {
        int proxyOk = 0;
        int classOnly = 0;
        int errorTargets = 0;
        int highCount = 0;
        int relatedCount = 0;
        int totalErrors = report.listServicesError().isEmpty() ? 0 : 1;
        List<String> highSummaryLines = new ArrayList<>();
        Set<String> seenHigh = new LinkedHashSet<>();

        for (TargetResult t : report.targets()) {
            if (t.proxyStatus() == ProxyStatus.PROXY_OK) proxyOk++;
            if (t.proxyStatus() == ProxyStatus.CLASS_ONLY) classOnly++;
            if (t.proxyStatus() == ProxyStatus.ERROR || t.proxyStatus() == ProxyStatus.DESCRIPTOR_MISMATCH) errorTargets++;
            totalErrors += t.errors().size();
            for (MethodEntry m : t.methods()) {
                if (m.relevance() == Relevance.HIGH) {
                    highCount++;
                    String svc = t.serviceName().isEmpty() ? "class-only" : t.serviceName();
                    String key = svc + "|" + m.signature();
                    if (seenHigh.add(key)) {
                        highSummaryLines.add("- [" + svc + "] " + m.signature()
                                + " | ret=" + m.returnType()
                                + " | params=" + (m.parameterTypes().isEmpty() ? "none" : m.parameterTypes())
                                + " | exists=true"
                                + " | binder=" + m.binderAccess()
                                + " | perm=" + m.invokePermission()
                                + (m.hazardous() ? " | [HAZARDOUS_NOT_CALLED]" : ""));
                    }
                } else {
                    relatedCount++;
                }
            }
        }

        StringBuilder sb = new StringBuilder(Math.min(maxChars, 16_384));
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.3 — Samsung Native Drag API Probe\n");
        sb.append("timestamp=").append(report.timestampIso()).append('\n');
        sb.append("mode=READ_ONLY (no state-changing APIs invoked; no uinput/virtual display created; no ACTION_UP/ACTION_CANCEL sent)\n");
        sb.append("device=").append(report.manufacturer()).append(' ').append(report.model())
                .append(" (").append(report.device()).append(")\n");
        sb.append("android=").append(report.androidRelease()).append(" (API ").append(report.androidApi()).append(")")
                .append(" oneUiPlatform=").append(report.oneUiPlatform()).append('\n');
        sb.append("process=shizukuUid:").append(report.shizukuUid()).append(" pid:").append(report.pid()).append('\n');
        sb.append("summary=servicesListed:").append(report.totalServicesListed())
                .append(" matchedServices:").append(report.discoveredServices().size())
                .append(" targetsProbed:").append(report.targets().size())
                .append(" proxyOk:").append(proxyOk)
                .append(" classOnly:").append(classOnly)
                .append(" targetErrors:").append(errorTargets)
                .append(" totalErrors:").append(totalErrors)
                .append(" highMethods:").append(highCount)
                .append(" relatedMethods:").append(relatedCount).append('\n');
        sb.append("legend=EXISTS_IN_CLASS(reflected metadata) | BINDER_PROXY_ACCESSIBLE(Stub.asInterface OK, NOT invoked) | PERMISSION_VERIFIED=NOT_TESTED\n\n");

        if (!report.listServicesError().isEmpty()) {
            sb.append("listServicesError=").append(report.listServicesError()).append("\n\n");
        }

        // Priority section: HIGH-relevance candidates are always rendered before verbose details.
        sb.append("=== CANDIDATE WINDOW DRAG LOCK APIS (HIGH RELEVANCE: ").append(highSummaryLines.size()).append(") ===\n");
        if (highSummaryLines.isEmpty()) {
            sb.append("(none found)\n");
        } else {
            for (String line : highSummaryLines) {
                if (!appendWithinLimit(sb, line + "\n", maxChars)) break;
            }
        }
        sb.append('\n');

        boolean truncated = false;
        if (!appendWithinLimit(sb, "=== DISCOVERED MATCHING BINDER SERVICES (" + report.discoveredServices().size() + ") ===\n", maxChars)) {
            truncated = true;
        } else {
            for (DiscoveredService ds : report.discoveredServices()) {
                String line = "- " + ds.name()
                        + " => " + (ds.descriptor().isEmpty() ? "(no descriptor)" : ds.descriptor())
                        + (ds.error().isEmpty() ? "" : " | error=" + ds.error()) + "\n";
                if (!appendWithinLimit(sb, line, maxChars)) {
                    truncated = true;
                    break;
                }
            }
        }

        if (!truncated && appendWithinLimit(sb, "\n=== TARGET DETAILS ===\n", maxChars)) {
            for (TargetResult t : report.targets()) {
                StringBuilder block = new StringBuilder();
                block.append("\n[").append(t.serviceName().isEmpty() ? "class-only" : t.serviceName())
                        .append("] ").append(t.targetClass()).append('\n');
                block.append("  status=").append(t.proxyStatus())
                        .append(" detail=").append(t.statusDetail()).append('\n');
                if (!t.descriptor().isEmpty()) {
                    block.append("  descriptor=").append(t.descriptor()).append('\n');
                }
                for (String err : t.errors()) {
                    block.append("  error=").append(err).append('\n');
                }
                if (t.methods().isEmpty()) {
                    block.append("  methods=(no matching drag/pointer methods)\n");
                } else {
                    for (MethodEntry m : t.methods()) {
                        block.append("  [").append(m.relevance())
                                .append(m.declaredDirectly() ? ",DECLARED" : ",INHERITED")
                                .append(m.hazardous() ? ",HAZARDOUS_NOT_CALLED" : "")
                                .append("] ").append(m.signature())
                                .append(" | ret=").append(m.returnType())
                                .append(" | params=").append(m.parameterTypes().isEmpty() ? "none" : m.parameterTypes())
                                .append(" | binder=").append(m.binderAccess())
                                .append(" | perm=").append(m.invokePermission())
                                .append('\n');
                    }
                }
                if (t.droppedRelatedCount() > 0) {
                    block.append("  ... (").append(t.droppedRelatedCount()).append(" additional RELATED methods omitted)\n");
                }
                if (!appendWithinLimit(sb, block.toString(), maxChars)) {
                    truncated = true;
                    break;
                }
            }
        }

        String footer = (truncated ? "\n[TRUNCATED: report reached " + maxChars + " char limit; HIGH candidates above were preserved]\n" : "\n")
                + "=== DISCLAIMER ===\n"
                + "Method existence and Binder proxy accessibility do NOT prove invoke permission under Shizuku UID 2000\n"
                + "and do NOT prove the API releases Window Drag Lock while preserving mouse button hold.\n"
                + "DEV3 is read-only discovery only. DEV4 implementation waits for real-device diagnostic review.\n";
        if (sb.length() + footer.length() > maxChars) {
            int keep = Math.max(0, maxChars - footer.length());
            sb.setLength(keep);
        }
        sb.append(footer);
        return sb.toString();
    }

    private static boolean appendWithinLimit(StringBuilder sb, String text, int maxChars) {
        if (sb.length() + text.length() > maxChars - 360) return false;
        sb.append(text);
        return true;
    }

    private static String readOneUiPlatform() {
        try {
            return Integer.toString(Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null));
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String safeStr(java.util.concurrent.Callable<String> fn) {
        try {
            String value = fn.call();
            return value == null ? "unknown" : value;
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static int safeInt(java.util.concurrent.Callable<Integer> fn, int fallback) {
        try {
            Integer value = fn.call();
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String compactError(Throwable err) {
        if (err == null) return "unknown";
        Throwable cause = err.getCause() != null ? err.getCause() : err;
        String msg = cause.getMessage();
        return cause.getClass().getSimpleName() + (msg == null || msg.isBlank() ? "" : ": " + msg.replace('\n', ' ').trim());
    }

    private static final class AndroidBackend implements Backend {
        private final Class<?> serviceManager;
        private final Method listServicesMethod;
        private final Method getServiceMethod;

        AndroidBackend() {
            Class<?> sm = null;
            Method list = null;
            Method get = null;
            try {
                sm = Class.forName("android.os.ServiceManager", false, SamsungDragApiProbe.class.getClassLoader());
                list = sm.getMethod("listServices");
                get = sm.getMethod("getService", String.class);
            } catch (Throwable ignored) {
                // Handled per-call.
            }
            this.serviceManager = sm;
            this.listServicesMethod = list;
            this.getServiceMethod = get;
        }

        @Override
        public String[] listServices() throws Exception {
            if (serviceManager == null || listServicesMethod == null) {
                throw new ClassNotFoundException("android.os.ServiceManager.listServices unavailable");
            }
            Object raw = listServicesMethod.invoke(null);
            if (raw instanceof String[] arr) return arr;
            return new String[0];
        }

        @Override
        public IBinder getService(String name) throws Exception {
            if (serviceManager == null || getServiceMethod == null) {
                throw new ClassNotFoundException("android.os.ServiceManager.getService unavailable");
            }
            return (IBinder) getServiceMethod.invoke(null, name);
        }

        @Override
        public Class<?> loadClass(String className) throws ClassNotFoundException {
            ClassLoader cl = SamsungDragApiProbe.class.getClassLoader();
            return Class.forName(className, false, cl);
        }

        @Override
        public String interfaceDescriptor(IBinder binder) throws Exception {
            return binder.getInterfaceDescriptor();
        }

        @Override
        public Object stubAsInterface(Class<?> ifaceClass, IBinder binder) throws Exception {
            Class<?> stubClass = Class.forName(ifaceClass.getName() + "$Stub", false, ifaceClass.getClassLoader());
            Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, binder);
        }
    }
}
