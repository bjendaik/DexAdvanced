package com.dexadvanced.multimonitor;

import android.graphics.PointF;
import android.os.Bundle;
import android.view.Display;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

final class PointerLayout {
    static final int REFRESH = -1;
    private static final float EPSILON = 1.5f;

    record Tile(int id, float x, float y, float width, float height) {
        float right() { return x + width; }
        float bottom() { return y + height; }
        Tile at(float x, float y) { return new Tile(id, x, y, width, height); }
    }

    private record Layout(Object topology, int primary, Map<Integer, Tile> saved,
                          Map<Integer, Tile> live, Map<Integer, MiracastPlatform.Screen> screens,
                          Map<Integer, MiracastPlatform.Screen> observed) {
        String revision() {
            // Include identity and geometry for topology members and newly connected displays.
            var result = new StringBuilder().append(primary).append(new TreeMap<>(saved));
            new TreeMap<>(observed).forEach((id, screen) -> result.append('|').append(id)
                    .append(':').append(screen.uniqueId()).append(':').append(screen.type())
                    .append(':').append(screen.layerStack()).append(':').append(screen.width())
                    .append('x').append(screen.height()).append('@').append(screen.dpi())
                    .append('/').append(screen.displayGroup()).append('/').append(screen.flags()).append('/')
                    .append(saved.containsKey(id) ? "" : screen.state()));
            return result.toString();
        }

        boolean editable(int id) {
            var screen = screens.get(id);
            return screen != null && screen.uniqueId() != null && !screen.uniqueId().isEmpty()
                    && (screen.flags() & Display.FLAG_PRIVATE) == 0 && observed.values().stream().noneMatch(other -> other.id() != id
                    && other.layerStack() == screen.layerStack());
        }

        boolean resized() { return !saved.equals(live); }
    }

    static Bundle read(MiracastPlatform platform, List<MiracastPlatform.Screen> screens) throws Exception {
        Layout layout = inspect(platform, screens);
        if (layout.screens().isEmpty()) {
            throw new UnsupportedOperationException("No active displays are in the Android mouse topology");
        }

        var rows = new ArrayList<Bundle>();
        for (Tile tile : layout.live().values()) {
            var screen = layout.observed().get(tile.id());
            if (screen != null && screen.virtual()) continue;
            var row = new Bundle();
            row.putInt("id", tile.id());
            row.putString("name", screen == null ? "" : screen.name());
            row.putBoolean("editable", layout.editable(tile.id()));
            row.putInt("type", screen == null ? 0 : screen.type());
            row.putFloat("x", tile.x());
            row.putFloat("y", tile.y());
            row.putFloat("width", tile.width());
            row.putFloat("height", tile.height());
            rows.add(row);
        }

        var result = new Bundle();
        result.putString("revision", layout.revision());
        result.putBoolean("sizeChanged", layout.resized());
        result.putParcelableArrayList("tiles", rows);
        result.putIntegerArrayList("excluded", new ArrayList<>(screens.stream().filter(screen ->
                screen.id() != 0 && !screen.virtual() && !layout.screens().containsKey(screen.id()))
                .map(MiracastPlatform.Screen::id).collect(java.util.stream.Collectors.toList())));
        return result;
    }

    static boolean apply(MiracastPlatform platform, String revision, int movedId, float x, float y,
                         Integer connectedDisplayId) throws Exception {
        Layout layout = inspect(platform, platform.screens());
        boolean refresh = movedId == REFRESH;
        boolean refreshCurrent = refresh && (revision == null || revision.isEmpty());
        String initialRevision = layout.revision();
        if (!refreshCurrent && !initialRevision.equals(revision)) throw stale();
        if (!refresh && layout.screens().size() < 2) throw stale();

        Object topology = layout.topology();
        var expected = refresh && !platform.systemManagesPointerGeometry()
                ? membership(layout.live(), layout.observed())
                : new LinkedHashMap<>(layout.live());
        if (expected.isEmpty() || connectedDisplayId != null && !expected.containsKey(connectedDisplayId)) return false;
        boolean geometryChanged = !expected.keySet().equals(layout.saved().keySet()) || layout.resized();
        if (refresh && connectedDisplayId == null && !geometryChanged) return false;

        int primary = expected.containsKey(layout.primary()) ? layout.primary() : expected.keySet().iterator().next();
        if (geometryChanged) {
            topology = rebuildTopology(topology, expected, layout.observed(), primary);
        }

        if (geometryChanged || !refresh) {
            var positions = new LinkedHashMap<Integer, Tile>();
            for (Tile tile : tiles(topology).values()) {
                Tile previous = layout.live().getOrDefault(tile.id(), tile);
                positions.put(tile.id(), tile.at(previous.x(), previous.y()));
            }
            if (!refresh) {
                if (!layout.editable(movedId)) throw new IllegalStateException("This display cannot be moved");
                if (!Float.isFinite(x) || !Float.isFinite(y) || Math.abs(x) > 1_000_000 || Math.abs(y) > 1_000_000) {
                    throw new IllegalArgumentException("Invalid display coordinates");
                }
                Tile moved = snap(expected.get(movedId).at(x, y), List.copyOf(expected.values()));
                positions.put(movedId, moved);
            }
            topology = arrange(platform, topology, positions, primary, !refresh);
        }

        if (!writeVerified(platform, layout, topology, expected, primary, geometryChanged)) {
            return apply(platform, revision, movedId, x, y, connectedDisplayId);
        }
        return true;
    }

    private static boolean writeVerified(MiracastPlatform platform, Layout layout, Object topology,
                                         Map<Integer, Tile> expected, int primary, boolean geometryChanged) throws Exception {
        var candidate = tiles(topology);
        if (!sameSizes(expected, candidate) || primary(topology) != primary) {
            throw new IllegalStateException("Android could not preserve the displays in the mouse layout");
        }
        if (!inspect(platform, platform.screens()).revision().equals(layout.revision())) throw stale();
        if (!platform.writeTopology(topology, geometryChanged)) return false;

        Object readback = platform.readTopology();
        if (primary(readback) != primary || !sameArrangement(candidate, tiles(readback), primary)) {
            throw new IllegalStateException("Firmware did not retain the requested mouse layout");
        }
        return true;
    }

    static void remember(MiracastPlatform platform, PointerLayoutStore store) throws Exception {
        Layout layout = inspect(platform, platform.screens());
        Map<String, Tile> displays = byIdentity(layout);
        remember(layout, displays, store);
    }

    private static void remember(Layout layout, Map<String, Tile> displays, PointerLayoutStore store) throws Exception {
        Tile anchor = layout.live().get(layout.primary());
        if (displays.size() < 2 || anchor == null) return;

        var positions = new LinkedHashMap<String, PointerLayoutStore.Position>();
        displays.forEach((identity, tile) -> positions.put(identity,
                new PointerLayoutStore.Position(tile.x() - anchor.x(), tile.y() - anchor.y())));
        store.remember(positions);
    }

    record Restore(String membership, boolean changed) {}

    static Restore restoreSaved(MiracastPlatform platform, PointerLayoutStore store, String previous) throws Exception {
        Layout layout = inspect(platform, platform.screens());
        Map<String, Tile> displays = byIdentity(layout);
        if (displays.size() < 2) return new Restore("", false);
        String membership = new TreeMap<>(displays).entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue().id())
                .collect(java.util.stream.Collectors.joining("|"));
        if (membership.equals(previous)) return new Restore(membership, false);
        var saved = store.find(displays.keySet());
        if (saved.isEmpty()) {
            remember(layout, displays, store);
            return new Restore(membership, false);
        }
        var restored = restorePositions(displays, saved);
        if (sameArrangement(restored, layout.live(), layout.primary())) return new Restore(membership, false);

        Object arranged = arrange(platform, layout.topology(), restored, layout.primary(), true);
        boolean changed = writeVerified(platform, layout, arranged, layout.live(), layout.primary(), false);
        return new Restore(membership, changed);
    }

    private static Object arrange(MiracastPlatform platform, Object topology, Map<Integer, Tile> desired,
                                  int primary, boolean preserveOffsets) throws Exception {
        if (preserveOffsets) {
            Object exact = exactPlacement(topology, desired, primary);
            if (exact != null) return exact;
        }
        var positions = new LinkedHashMap<Integer, PointF>();
        desired.forEach((id, tile) -> positions.put(id, new PointF(tile.x(), tile.y())));
        platform.rearrangeTopology(topology, positions);
        return topology;
    }

    private record Edge(int position, float offset) {}

    // Use the requested edges directly when all displays form a valid connected layout.
    // Working on a copy leaves Android's original topology available for the fallback.
    @SuppressWarnings("unchecked")
    static Object exactPlacement(Object topology, Map<Integer, Tile> desired, int primary) {
        try {
            Object copy = MiracastPlatform.call(topology, "copy");
            if (copy == null || copy == topology) return null;
            Object root = MiracastPlatform.call(copy, "getRoot");
            if (root == null || !sameSizes(desired, tiles(copy))) return null;
            int rootId = (int) MiracastPlatform.call(root, "getDisplayId");
            Class<?> nodeType = root.getClass();
            var children = nodeType.getDeclaredField("mChildren");
            var position = nodeType.getDeclaredField("mPosition");
            var offset = nodeType.getDeclaredField("mOffset");
            children.setAccessible(true);
            position.setAccessible(true);
            offset.setAccessible(true);

            var nodes = new LinkedHashMap<Integer, Object>();
            for (int id : desired.keySet()) nodes.put(id, findNode(root, id));
            for (Object node : nodes.values()) ((List<?>) children.get(node)).clear();

            var remaining = new TreeMap<>(desired);
            var attached = new ArrayList<Tile>();
            attached.add(remaining.remove(rootId));
            for (int i = 0; i < attached.size() && !remaining.isEmpty(); i++) {
                Tile parent = attached.get(i);
                var pending = remaining.values().iterator();
                while (pending.hasNext()) {
                    Tile child = pending.next();
                    Edge edge = touchingEdge(parent, child);
                    if (edge == null) continue;
                    Object childNode = nodes.get(child.id());
                    position.setInt(childNode, edge.position());
                    offset.setFloat(childNode, edge.offset());
                    ((List<Object>) children.get(nodes.get(parent.id()))).add(childNode);
                    attached.add(child);
                    pending.remove();
                }
            }
            if (!remaining.isEmpty() || primary(copy) != primary
                    || !sameArrangement(desired, tiles(copy), primary)) return null;
            for (int i = 0; i < attached.size(); i++) {
                for (int j = i + 1; j < attached.size(); j++) {
                    if (overlaps(attached.get(i), attached.get(j))) return null;
                }
            }
            return copy;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    private static Edge touchingEdge(Tile parent, Tile child) {
        if (child.bottom() >= parent.y() - EPSILON && child.y() <= parent.bottom() + EPSILON) {
            if (close(child.right(), parent.x())) return new Edge(0, child.y() - parent.y());
            if (close(child.x(), parent.right())) return new Edge(2, child.y() - parent.y());
        }
        if (child.right() >= parent.x() - EPSILON && child.x() <= parent.right() + EPSILON) {
            if (close(child.bottom(), parent.y())) return new Edge(1, child.x() - parent.x());
            if (close(child.y(), parent.bottom())) return new Edge(3, child.x() - parent.x());
        }
        return null;
    }

    private static Map<String, Tile> byIdentity(Layout layout) {
        var displays = new LinkedHashMap<String, Tile>();
        for (Tile tile : layout.live().values()) {
            if (!layout.editable(tile.id())) return Map.of();
            String identity = stableIdentity(layout.observed().get(tile.id()));
            if (identity.isEmpty() || displays.putIfAbsent(identity, tile) != null) return Map.of();
        }
        return displays;
    }

    static String stableIdentity(MiracastPlatform.Screen screen) {
        String uniqueId = screen.uniqueId();
        if (uniqueId == null) return "";
        if (screen.wired() || screen.id() == Display.DEFAULT_DISPLAY) {
            return uniqueId.startsWith("local:") ? uniqueId : "";
        }
        if (screen.type() != MiracastPlatform.TYPE_WIFI) return "";
        String id = uniqueId.toLowerCase(Locale.ROOT);
        String prefix = id.startsWith("wifi:desktop:") ? "wifi:desktop:" : "wifi:";
        if (!id.startsWith(prefix)) return "";
        String receiver = MiracastPlatform.receiverKey(id.substring(prefix.length()));
        if (receiver.isEmpty()) return "";
        String name = screen.name();
        if (name != null && name.matches("DeX Web [0-9a-f]{10}")
                && receiver.replace(":", "").equals("02" + name.substring("DeX Web ".length()))) {
            return "dexweb:internal";
        }
        return "wifi:" + receiver;
    }

    static Map<Integer, Tile> restorePositions(Map<String, Tile> displays,
                                               Map<String, PointerLayoutStore.Position> saved) {
        var restored = new LinkedHashMap<Integer, Tile>();
        displays.forEach((identity, tile) -> {
            var position = saved.get(identity);
            restored.put(tile.id(), tile.at(position.x(), position.y()));
        });
        return restored;
    }

    static Map<Integer, Tile> membership(Map<Integer, Tile> current,
                                        Map<Integer, MiracastPlatform.Screen> observed) {
        var expected = new LinkedHashMap<>(current);
        for (var screen : new TreeMap<>(observed).values()) {
            if (!expected.containsKey(screen.id()) && initializable(screen, observed.values())) {
                expected.put(screen.id(), currentSize(new Tile(screen.id(), 0f, 0f, 0f, 0f), screen));
            }
        }
        return expected;
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("The displays changed while editing. Try again when they settle.");
    }

    private static Layout inspect(MiracastPlatform platform, List<MiracastPlatform.Screen> screens) throws Exception {
        Object nativeLayout = platform.readTopology();
        var saved = tiles(nativeLayout);
        var live = new LinkedHashMap<>(saved);
        var visible = new LinkedHashMap<Integer, MiracastPlatform.Screen>();
        var observed = new LinkedHashMap<Integer, MiracastPlatform.Screen>();
        for (var screen : screens) {
            observed.put(screen.id(), screen);
            Tile tile = live.get(screen.id());
            if (tile == null) continue;
            if (!screen.virtual()) visible.put(screen.id(), screen);
            if (!platform.systemManagesPointerGeometry()) live.put(screen.id(), currentSize(tile, screen));
        }
        return new Layout(nativeLayout, primary(nativeLayout), saved, live, visible, observed);
    }

    static Object rebuildTopology(Object topology, Map<Integer, Tile> requested,
                                  Map<Integer, MiracastPlatform.Screen> observed, int primary) throws Exception {
        Class<?> type = topology.getClass();
        Object fresh = type.getConstructor().newInstance();
        var ordered = new LinkedHashMap<Integer, Tile>();
        ordered.put(primary, requested.get(primary));
        ordered.putAll(requested);
        java.lang.reflect.Method add;
        try {
            add = type.getMethod("addDisplay", int.class, int.class, int.class, int.class);
        } catch (NoSuchMethodException legacy) {
            add = type.getMethod("addDisplay", int.class, float.class, float.class);
            for (Tile tile : ordered.values()) add.invoke(fresh, tile.id(), tile.width(), tile.height());
            return fresh;
        }

        Object root = MiracastPlatform.call(topology, "getRoot");
        for (int id : ordered.keySet()) {
            var screen = observed.get(id);
            if (screen != null && screen.width() > 0 && screen.height() > 0 && screen.dpi() > 0) {
                add.invoke(fresh, id, screen.width(), screen.height(), screen.dpi());
                continue;
            }
            Object node = findNode(root, id);
            if (node == null) throw stale();
            add.invoke(fresh, id, MiracastPlatform.call(node, "getLogicalWidth"),
                    MiracastPlatform.call(node, "getLogicalHeight"), MiracastPlatform.call(node, "getLogicalDensity"));
        }
        return fresh;
    }

    private static Object findNode(Object node, int id) throws Exception {
        if (node == null || (int) MiracastPlatform.call(node, "getDisplayId") == id) return node;
        for (Object child : (List<?>) MiracastPlatform.call(node, "getChildren")) {
            Object match = findNode(child, id);
            if (match != null) return match;
        }
        return null;
    }

    static boolean initializable(MiracastPlatform.Screen screen,
                                 java.util.Collection<MiracastPlatform.Screen> observed) {
        // DeX can place its public displays in a separate display group.
        return !screen.virtual() && screen.state() == Display.STATE_ON
                && (screen.flags() & Display.FLAG_PRIVATE) == 0
                && screen.id() > Display.DEFAULT_DISPLAY && screen.uniqueId() != null && !screen.uniqueId().isEmpty()
                && screen.width() > 0 && screen.height() > 0 && screen.dpi() > 0
                && observed.stream().noneMatch(other -> other.id() != screen.id()
                && other.layerStack() == screen.layerStack());
    }

    static Tile currentSize(Tile tile, MiracastPlatform.Screen screen) {
        if (screen.width() <= 0 || screen.height() <= 0 || screen.dpi() <= 0) return tile;
        float width = screen.width() * 160f / screen.dpi();
        float height = screen.height() * 160f / screen.dpi();
        if (close(tile.width(), width) && close(tile.height(), height)) return tile;
        return new Tile(tile.id(), tile.x(), tile.y(), width, height);
    }

    static Tile snap(Tile moved, List<Tile> tiles) {
        Tile best = moved;
        double distance = Double.POSITIVE_INFINITY;
        for (Tile neighbor : tiles) {
            if (neighbor.id() == moved.id()) continue;
            float horizontalOverlap = minimumOverlap(neighbor.width(), moved.width());
            float verticalOverlap = minimumOverlap(neighbor.height(), moved.height());
            float y = clamp(moved.y(), neighbor.y() + verticalOverlap - moved.height(),
                    neighbor.bottom() - verticalOverlap);
            float x = clamp(moved.x(), neighbor.x() + horizontalOverlap - moved.width(),
                    neighbor.right() - horizontalOverlap);
            for (Tile candidate : List.of(moved.at(neighbor.x() - moved.width(), y),
                    moved.at(neighbor.right(), y), moved.at(x, neighbor.y() - moved.height()),
                    moved.at(x, neighbor.bottom()))) {
                if (tiles.stream().anyMatch(other -> other.id() != moved.id() && overlaps(other, candidate))) continue;
                double dx = candidate.x() - moved.x();
                double dy = candidate.y() - moved.y();
                double squared = dx * dx + dy * dy;
                if (squared < distance) {
                    distance = squared;
                    best = candidate;
                }
            }
        }
        return best;
    }

    private static float minimumOverlap(float a, float b) {
        return Math.min(24f, Math.min(a, b) / 2f);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    private static boolean sameSizes(Map<Integer, Tile> expected, Map<Integer, Tile> actual) {
        return expected.keySet().equals(actual.keySet()) && expected.values().stream().allMatch(tile -> {
            Tile current = actual.get(tile.id());
            return close(tile.width(), current.width()) && close(tile.height(), current.height());
        });
    }

    static boolean sameArrangement(Map<Integer, Tile> expected, Map<Integer, Tile> actual, int primary) {
        if (!sameSizes(expected, actual)) return false;
        Tile anchor = expected.get(primary);
        Tile currentAnchor = actual.get(primary);
        if (anchor == null || currentAnchor == null) return false;
        return expected.values().stream().allMatch(tile -> {
            Tile current = actual.get(tile.id());
            return close(tile.x() - anchor.x(), current.x() - currentAnchor.x())
                    && close(tile.y() - anchor.y(), current.y() - currentAnchor.y());
        });
    }

    private static boolean close(float a, float b) { return Math.abs(a - b) <= EPSILON; }

    private static boolean overlaps(Tile a, Tile b) {
        return Math.min(a.right(), b.right()) - Math.max(a.x(), b.x()) > EPSILON
                && Math.min(a.bottom(), b.bottom()) - Math.max(a.y(), b.y()) > EPSILON;
    }

    private static int primary(Object topology) throws Exception {
        return (int) MiracastPlatform.call(topology, "getPrimaryDisplayId");
    }

    private static Map<Integer, Tile> tiles(Object topology) throws Exception {
        var tiles = new LinkedHashMap<Integer, Tile>();
        Object root = MiracastPlatform.call(topology, "getRoot");
        if (root != null) visit(root, null, tiles);
        return tiles;
    }

    private static void visit(Object node, Tile parent, Map<Integer, Tile> tiles) throws Exception {
        int id = (int) MiracastPlatform.call(node, "getDisplayId");
        float width = (float) MiracastPlatform.call(node, "getWidth");
        float height = (float) MiracastPlatform.call(node, "getHeight");
        if (!Float.isFinite(width) || !Float.isFinite(height) || width <= 0f || height <= 0f
                || tiles.containsKey(id) || tiles.size() >= 64) {
            throw new IllegalStateException("Invalid framework display topology");
        }

        Tile tile = new Tile(id, 0f, 0f, width, height);
        if (parent != null) {
            float offset = (float) MiracastPlatform.call(node, "getOffset");
            int position = (int) MiracastPlatform.call(node, "getPosition");
            if (!Float.isFinite(offset)) throw new IllegalStateException("Invalid display offset");
            tile = switch (position) {
                case 0 -> tile.at(parent.x() - width, parent.y() + offset);
                case 1 -> tile.at(parent.x() + offset, parent.y() - height);
                case 2 -> tile.at(parent.right(), parent.y() + offset);
                case 3 -> tile.at(parent.x() + offset, parent.bottom());
                default -> throw new IllegalStateException("Unknown framework display edge");
            };
        }
        tiles.put(id, tile);
        for (Object child : (List<?>) MiracastPlatform.call(node, "getChildren")) visit(child, tile, tiles);
    }
}
