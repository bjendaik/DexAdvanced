package com.dexadvanced.multimonitor;

import android.graphics.PointF;
import android.os.Bundle;
import android.view.Display;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
            var screen = layout.screens().get(tile.id());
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
        result.putBoolean("includesPhone", layout.saved().containsKey(Display.DEFAULT_DISPLAY));
        result.putParcelableArrayList("tiles", rows);
        result.putIntegerArrayList("excluded", new ArrayList<>(screens.stream().filter(screen ->
                screen.id() != 0 && !layout.screens().containsKey(screen.id()))
                .map(MiracastPlatform.Screen::id).collect(java.util.stream.Collectors.toList())));
        return result;
    }

    static boolean apply(MiracastPlatform platform, String revision, int movedId, float x, float y,
                         boolean phoneEnabled, boolean automatic) throws Exception {
        Layout layout = inspect(platform, platform.screens());
        boolean refresh = movedId == REFRESH;
        boolean refreshCurrent = refresh && (revision == null || revision.isEmpty());
        String initialRevision = layout.revision();
        if (!refreshCurrent && !initialRevision.equals(revision)) throw stale();
        if (!refresh && layout.screens().size() < 2) throw stale();

        Object topology = layout.topology();
        var expected = refresh && !platform.systemManagesPointerGeometry()
                ? membership(layout.live(), layout.observed(), phoneEnabled)
                : new LinkedHashMap<>(layout.live());
        if (expected.isEmpty()) return false;
        boolean geometryChanged = !expected.keySet().equals(layout.saved().keySet()) || layout.resized();
        if (automatic && !geometryChanged) return false;

        int primary = expected.containsKey(layout.primary()) ? layout.primary() : expected.keySet().iterator().next();
        if (geometryChanged) {
            topology = rebuildTopology(topology, expected, layout.observed(), primary);
        }

        if (geometryChanged || !refresh) {
            var positions = new LinkedHashMap<Integer, PointF>();
            for (Tile tile : tiles(topology).values()) {
                Tile previous = layout.live().getOrDefault(tile.id(), tile);
                positions.put(tile.id(), new PointF(previous.x(), previous.y()));
            }
            if (!refresh) {
                if (!layout.editable(movedId)) throw new IllegalStateException("This display cannot be moved");
                if (!Float.isFinite(x) || !Float.isFinite(y) || Math.abs(x) > 1_000_000 || Math.abs(y) > 1_000_000) {
                    throw new IllegalArgumentException("Invalid display coordinates");
                }
                Tile moved = snap(expected.get(movedId).at(x, y), List.copyOf(expected.values()));
                positions.put(movedId, new PointF(moved.x(), moved.y()));
            }
            platform.rearrangeTopology(topology, positions);
        }

        var candidate = tiles(topology);
        if (!sameSizes(expected, candidate) || primary(topology) != primary) {
            throw new IllegalStateException("Android could not preserve the displays in the mouse layout");
        }
        if (!inspect(platform, platform.screens()).revision().equals(initialRevision)) throw stale();
        if (!platform.writeTopology(topology, geometryChanged)) {
            return apply(platform, revision, movedId, x, y, phoneEnabled, automatic);
        }

        Object readback = platform.readTopology();
        if (primary(readback) != primary || !sameArrangement(candidate, tiles(readback), primary)) {
            throw new IllegalStateException("Firmware did not retain the requested mouse layout");
        }
        return true;
    }

    static Map<Integer, Tile> membership(Map<Integer, Tile> current,
                                        Map<Integer, MiracastPlatform.Screen> observed, boolean phoneEnabled) {
        var expected = new LinkedHashMap<>(current);
        for (var screen : new TreeMap<>(observed).values()) {
            if (!expected.containsKey(screen.id()) && initializable(screen, observed.values())) {
                expected.put(screen.id(), currentSize(new Tile(screen.id(), 0f, 0f, 0f, 0f), screen));
            }
        }
        boolean hasOtherPointerTarget = observed.values().stream().anyMatch(screen ->
                screen.id() != Display.DEFAULT_DISPLAY && expected.containsKey(screen.id())
                        && screen.state() == Display.STATE_ON
                        && (screen.flags() & Display.FLAG_PRIVATE) == 0
                        && observed.values().stream().noneMatch(other -> other.id() != screen.id()
                        && other.layerStack() == screen.layerStack()));
        if (!phoneEnabled && hasOtherPointerTarget) expected.remove(Display.DEFAULT_DISPLAY);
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
            visible.put(screen.id(), screen);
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
        return screen.state() == Display.STATE_ON
                && (screen.flags() & Display.FLAG_PRIVATE) == 0
                && screen.id() >= 0 && screen.uniqueId() != null && !screen.uniqueId().isEmpty()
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
