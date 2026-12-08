package com.dexadvanced.multimonitor;

import android.graphics.PointF;
import android.os.Bundle;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class PointerLayout {
    private static final float EPSILON = 1.5f;

    record Tile(int id, float x, float y, float width, float height) {
        float right() { return x + width; }
        float bottom() { return y + height; }
    }

    record Placement(String side, float alignment) {}

    static Bundle read(MiracastPlatform platform, MiracastPlatform.Screen wired, MiracastPlatform.Screen wifi)
            throws Exception {
        Map<Integer, Tile> tiles = tiles(platform.readTopology());
        Tile a = requireTile(tiles, wired.id());
        Tile b = requireTile(tiles, wifi.id());
        Placement current = placement(a, b);
        Bundle result = new Bundle();
        Tile liveWired = currentSize(a, wired);
        Tile liveWifi = currentSize(b, wifi);
        result.putFloat("wiredWidth", liveWired.width());
        result.putFloat("wiredHeight", liveWired.height());
        result.putFloat("wirelessWidth", liveWifi.width());
        result.putFloat("wirelessHeight", liveWifi.height());
        result.putBoolean("sizeChanged", !sameSize(a, liveWired) || !sameSize(b, liveWifi));
        if (current != null) {
            result.putString("side", current.side());
            result.putFloat("alignment", current.alignment());
        }
        return result;
    }

    static void apply(MiracastPlatform platform, MiracastPlatform.Screen wired, MiracastPlatform.Screen wifi,
                      String side, float alignment) throws Exception {
        if (!Float.isFinite(alignment) || alignment < 0f || alignment > 1f) {
            throw new IllegalArgumentException("Invalid display alignment");
        }

        Object topology = platform.readTopology();
        var original = tiles(topology);
        Tile oldWired = requireTile(original, wired.id());
        Tile oldWifi = requireTile(original, wifi.id());
        Tile a = currentSize(oldWired, wired);
        Tile b = currentSize(oldWifi, wifi);
        Tile desired = place(a, b, side, alignment);
        boolean sizeChanged = !sameSize(a, oldWired) || !sameSize(b, oldWifi);

        if (sizeChanged || !matches(original, a.id(), desired, a)) {
            var positions = new LinkedHashMap<Integer, PointF>();
            original.forEach((id, tile) -> positions.put(id, new PointF(tile.x(), tile.y())));
            positions.put(b.id(), new PointF(desired.x(), desired.y()));
            Tile phone = original.get(0);
            if (phone != null && (overlaps(phone, desired) || overlaps(phone, a))) {
                String otherSide = switch (side) {
                    case "left" -> "right";
                    case "right" -> "left";
                    case "top" -> "bottom";
                    default -> "top";
                };
                Tile relocated = place(a, phone, otherSide, .5f);
                positions.put(phone.id(), new PointF(relocated.x(), relocated.y()));
            }
            if (sizeChanged) {
                var resized = new LinkedHashMap<>(original);
                resized.put(a.id(), a);
                resized.put(b.id(), b);
                topology = rebuildTopology(topology, resized);
            }
            platform.rearrangeTopology(topology, positions);
            if (!matches(tiles(topology), a.id(), desired, a)) {
                throw new IllegalStateException("Android could not fit that arrangement alongside the other displays");
            }
        }
        verifyIdentity(platform, wired, wifi);
        if (!original.equals(tiles(platform.readTopology()))) {
            throw new IllegalStateException("Display topology changed. Apply again after the displays settle.");
        }
        platform.writeTopology(topology);

        var applied = tiles(platform.readTopology());
        if (!original.keySet().equals(applied.keySet()) || !matches(applied, a.id(), desired, a)
                || !sameSize(applied.get(a.id()), a) || !sameSize(applied.get(b.id()), b)) {
            throw new IllegalStateException("Firmware did not report the requested display arrangement");
        }
    }

    private static Object rebuildTopology(Object topology, Map<Integer, Tile> tiles) throws Exception {
        int primary = (int) MiracastPlatform.call(topology, "getPrimaryDisplayId");
        Class<?> type = topology.getClass();
        Object fresh = type.getConstructor().newInstance();
        var add = type.getMethod("addDisplay", int.class, float.class, float.class);
        Tile first = requireTile(tiles, primary);
        add.invoke(fresh, first.id(), first.width(), first.height());
        for (Tile tile : tiles.values()) {
            if (tile.id() != primary) add.invoke(fresh, tile.id(), tile.width(), tile.height());
        }
        if ((int) MiracastPlatform.call(fresh, "getPrimaryDisplayId") != primary) {
            throw new IllegalStateException("Could not preserve the primary display");
        }
        return fresh;
    }

    static Tile currentSize(Tile tile, MiracastPlatform.Screen screen) {
        if (screen.width() <= 0 || screen.height() <= 0 || screen.dpi() <= 0) return tile;
        return new Tile(tile.id(), tile.x(), tile.y(),
                screen.width() * 160f / screen.dpi(), screen.height() * 160f / screen.dpi());
    }

    private static boolean sameSize(Tile a, Tile b) {
        return a != null && close(a.width(), b.width()) && close(a.height(), b.height());
    }

    static Tile place(Tile a, Tile b, String side, float alignment) {
        float horizontal = offset(a.height(), b.height(), alignment);
        float vertical = offset(a.width(), b.width(), alignment);
        return switch (side) {
            case "left" -> new Tile(b.id(), a.x() - b.width(), a.y() + horizontal, b.width(), b.height());
            case "right" -> new Tile(b.id(), a.right(), a.y() + horizontal, b.width(), b.height());
            case "top" -> new Tile(b.id(), a.x() + vertical, a.y() - b.height(), b.width(), b.height());
            case "bottom" -> new Tile(b.id(), a.x() + vertical, a.bottom(), b.width(), b.height());
            default -> throw new IllegalArgumentException("Invalid display edge");
        };
    }

    private static boolean matches(Map<Integer, Tile> tiles, int wiredId, Tile desired, Tile originalWired) {
        Tile wired = tiles.get(wiredId);
        Tile wifi = tiles.get(desired.id());
        return wired != null && wifi != null && placement(wired, wifi) != null
                && close(wifi.x() - wired.x(), desired.x() - originalWired.x())
                && close(wifi.y() - wired.y(), desired.y() - originalWired.y());
    }

    static Placement placement(Tile a, Tile b) {
        float overlapX = Math.min(a.right(), b.right()) - Math.max(a.x(), b.x());
        float overlapY = Math.min(a.bottom(), b.bottom()) - Math.max(a.y(), b.y());
        if (overlapY > EPSILON) {
            float alignment = alignment(a.height(), b.height(), b.y() - a.y());
            if (close(a.x(), b.right())) return new Placement("left", alignment);
            if (close(a.right(), b.x())) return new Placement("right", alignment);
        }
        if (overlapX > EPSILON) {
            float alignment = alignment(a.width(), b.width(), b.x() - a.x());
            if (close(a.y(), b.bottom())) return new Placement("top", alignment);
            if (close(a.bottom(), b.y())) return new Placement("bottom", alignment);
        }
        return null;
    }

    private static float minimumOverlap(float a, float b) {
        return Math.min(24f, Math.min(a, b) / 2f);
    }

    private static float offset(float a, float b, float alignment) {
        float overlap = minimumOverlap(a, b);
        return overlap - b + (a + b - 2f * overlap) * alignment;
    }

    private static float alignment(float a, float b, float offset) {
        float overlap = minimumOverlap(a, b);
        float ratio = (offset + b - overlap) / (a + b - 2f * overlap);
        return Float.isFinite(ratio) ? Math.max(0f, Math.min(1f, ratio)) : .5f;
    }

    private static boolean close(float a, float b) {
        return Math.abs(a - b) <= EPSILON;
    }

    private static void verifyIdentity(MiracastPlatform platform, MiracastPlatform.Screen wired,
                                       MiracastPlatform.Screen wifi) throws Exception {
        var screens = platform.screens();
        if (screens.stream().noneMatch(screen -> sameScreen(wired, screen))
                || screens.stream().noneMatch(screen -> sameScreen(wifi, screen))) {
            throw new IllegalStateException("Wired or wireless display changed before applying the layout");
        }
    }

    private static boolean sameScreen(MiracastPlatform.Screen before, MiracastPlatform.Screen now) {
        return before.id() == now.id() && java.util.Objects.equals(before.uniqueId(), now.uniqueId())
                && before.type() == now.type() && before.layerStack() == now.layerStack()
                && before.width() == now.width() && before.height() == now.height() && before.dpi() == now.dpi();
    }

    private static boolean overlaps(Tile a, Tile b) {
        return Math.min(a.right(), b.right()) - Math.max(a.x(), b.x()) > EPSILON
                && Math.min(a.bottom(), b.bottom()) - Math.max(a.y(), b.y()) > EPSILON;
    }

    private static Tile requireTile(Map<Integer, Tile> tiles, int id) {
        if (!tiles.containsKey(id)) {
            throw new UnsupportedOperationException("Display #" + id + " is outside the firmware mouse topology");
        }
        return tiles.get(id);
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
                case 0 -> new Tile(id, parent.x() - width, parent.y() + offset, width, height);
                case 1 -> new Tile(id, parent.x() + offset, parent.y() - height, width, height);
                case 2 -> new Tile(id, parent.right(), parent.y() + offset, width, height);
                case 3 -> new Tile(id, parent.x() + offset, parent.bottom(), width, height);
                default -> throw new IllegalStateException("Unknown framework display edge");
            };
        }
        tiles.put(id, tile);
        for (Object child : (List<?>) MiracastPlatform.call(node, "getChildren")) visit(child, tile, tiles);
    }
}
