package com.dexadvanced.multimonitor;

import android.graphics.PointF;
import android.os.Bundle;
import android.view.Display;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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

    record Ownership(String revision, Map<String, PointerLayoutStore.Position> original, String priorRevision) {}

    enum RecoveryState { RESTORED, DETACHED, SUPERSEDED, PENDING }
    record Recovery(RecoveryState state, String detail) {
        boolean complete() { return state != RecoveryState.PENDING; }
    }

    // RC5/RC6 stored the topology revision as the applied arrangement, with an optional pre-write revision.
    private static final Pattern JOURNAL_TILE = Pattern.compile(
            "(\\d+)=Tile\\[id=\\1, x=([^,]+), y=([^,]+), width=([^,]+), height=([^\\]]+)\\]");
    private static final Pattern JOURNAL_DISPLAY = Pattern.compile(
            "(\\d+):(.+):(-?\\d+):-?\\d+:-?\\d+x-?\\d+@-?\\d+/-?\\d+/-?\\d+/\\d*");

    interface Backend {
        List<MiracastPlatform.Screen> screens() throws Exception;
        Object readTopology() throws Exception;
        void rearrangeTopology(Object topology, Map<Integer, Tile> positions) throws Exception;
        boolean writeTopology(Object topology, boolean geometryChanged) throws Exception;
        boolean systemManagesPointerGeometry();

        static Backend of(MiracastPlatform platform) {
            return new Backend() {
                @Override public List<MiracastPlatform.Screen> screens() throws Exception { return platform.screens(); }
                @Override public Object readTopology() throws Exception { return platform.readTopology(); }
                @Override public void rearrangeTopology(Object topology, Map<Integer, Tile> positions) throws Exception {
                    var points = new LinkedHashMap<Integer, PointF>();
                    positions.forEach((id, tile) -> points.put(id, new PointF(tile.x(), tile.y())));
                    platform.rearrangeTopology(topology, points);
                }
                @Override public boolean writeTopology(Object topology, boolean geometryChanged) throws Exception {
                    return platform.writeTopology(topology, geometryChanged);
                }
                @Override public boolean systemManagesPointerGeometry() {
                    return platform.systemManagesPointerGeometry();
                }
            };
        }
    }

    static Recovery recoverOwned(MiracastPlatform platform, Ownership ownership) throws Exception {
        return recoverOwned(Backend.of(platform), ownership);
    }

    static Recovery recoverOwned(Backend platform, Ownership ownership) throws Exception {
        if (ownership == null) return new Recovery(RecoveryState.RESTORED, "No pointer journal");
        var screens = platform.screens();
        Layout current;
        try {
            current = inspect(platform, screens);
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Cannot read pointer topology; journal=" + identityTokens(ownership.original().keySet())
                    + "; displays=" + screens.stream().map(screen -> displayDetail(screen, false))
                    .collect(Collectors.toList()) + "; " + error, error);
        }
        String detail = recoveryDetail(current, ownership.original().keySet());
        if (current.saved().isEmpty() || !current.saved().containsKey(current.primary())) {
            return new Recovery(RecoveryState.PENDING, "No verifiable primary pointer display; " + detail);
        }

        var surviving = new LinkedHashMap<String, Tile>();
        for (var tile : current.saved().values()) {
            var screen = current.observed().get(tile.id());
            if (screen == null || screen.uniqueId() == null || screen.uniqueId().isEmpty()) {
                return new Recovery(RecoveryState.PENDING, "Unidentified pointer topology member #" + tile.id() + "; " + detail);
            }
            String identity = stableIdentity(screen);
            boolean originalDisplay = ownership.original().containsKey(identity)
                    && (!"dexweb:internal".equals(identity) || journalContainsDisplay(ownership.revision(), screen.uniqueId()));
            if (originalDisplay) {
                if (!current.editable(tile.id()) || surviving.putIfAbsent(identity, tile) != null) {
                    return new Recovery(RecoveryState.PENDING, "Ambiguous or mirrored journal display #" + tile.id() + "; " + detail);
                }
            }
        }
        if (surviving.size() < 2) {
            return confirmWithoutWrite(platform, current, RecoveryState.DETACHED,
                    "No surviving pointer relationship from the journal; " + detail);
        }

        String anchor = surviving.entrySet().stream()
                .filter(entry -> entry.getValue().id() == current.primary())
                .map(Map.Entry::getKey).findFirst().orElse(surviving.keySet().iterator().next());
        var original = ownership.original();
        var applied = journalPositions(ownership.revision(), current.observed().values(), original.keySet());
        var prior = journalPositions(ownership.priorRevision(), current.observed().values(), original.keySet());
        if (!applied.keySet().containsAll(surviving.keySet())
                || ownership.priorRevision() != null && !prior.keySet().containsAll(surviving.keySet())) {
            return new Recovery(RecoveryState.PENDING, "Journal cannot identify the surviving applied arrangement; " + detail);
        }

        var desired = new LinkedHashMap<>(current.saved());
        Tile anchorTile = surviving.get(anchor);
        var originalOffsets = projectOffsets(applied, original, surviving, anchor);
        var appliedOffsets = projectOffsets(applied, Map.of(), surviving, anchor);
        var priorOffsets = prior.isEmpty() ? Map.<String, PointerLayoutStore.Position>of()
                : projectOffsets(prior, Map.of(), surviving, anchor);
        boolean otherArrangement = false;
        for (var entry : surviving.entrySet()) {
            String identity = entry.getKey();
            Tile tile = entry.getValue();
            var actual = new PointerLayoutStore.Position(tile.x() - anchorTile.x(), tile.y() - anchorTile.y());
            var originalOffset = originalOffsets.get(identity);
            if (sameOffset(actual, originalOffset)) continue;

            boolean owned = sameOffset(actual, appliedOffsets.get(identity))
                    || !priorOffsets.isEmpty() && sameOffset(actual, priorOffsets.get(identity));
            if (owned) {
                if (current.observed().get(tile.id()).state() != Display.STATE_ON
                        || current.observed().get(anchorTile.id()).state() != Display.STATE_ON) {
                    return new Recovery(RecoveryState.PENDING, "An owned pointer relationship still exists on an inactive display; " + detail);
                }
                desired.put(tile.id(), tile.at(anchorTile.x() + originalOffset.x(), anchorTile.y() + originalOffset.y()));
            } else {
                otherArrangement = true;
            }
        }
        if (otherArrangement && ownership.priorRevision() != null) {
            return new Recovery(RecoveryState.PENDING, "The interrupted pointer write cannot be matched to its prior or applied arrangement; " + detail);
        }
        if (desired.equals(current.saved())) {
            return confirmWithoutWrite(platform, current, otherArrangement ? RecoveryState.SUPERSEDED : RecoveryState.RESTORED,
                    (otherArrangement ? "Current pointer offsets are no longer owned by Multi Monitor; "
                            : "Original pointer offsets are already active; ") + detail);
        }
        try {
            platform.rearrangeTopology(current.topology(), desired);
            if (!sameArrangement(desired, tiles(current.topology()), current.primary())) {
                return new Recovery(RecoveryState.PENDING, "Firmware would move unrelated displays or change the requested geometry; " + detail);
            }
            if (!writeVerified(platform, current, current.topology(), current.saved(), current.primary(), false, null)) {
                throw new IllegalStateException("Android has not restored the original pointer layout");
            }
            Layout recovered = inspect(platform, platform.screens());
            if (current.primary() != recovered.primary() || !current.observed().equals(recovered.observed())
                    || !sameArrangement(desired, recovered.saved(), current.primary())) {
                throw new IllegalStateException("Display identity or topology changed during pointer restoration");
            }
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Could not verify pointer restoration; " + detail + "; " + error, error);
        }
        return new Recovery(RecoveryState.RESTORED, "Verified restoration of offsets still owned by Multi Monitor; " + detail);
    }

    private static Recovery confirmWithoutWrite(Backend platform, Layout current, RecoveryState state,
                                                 String detail) throws Exception {
        for (int read = 0; read < 2; read++) {
            Thread.sleep(100);
            Layout verification = inspect(platform, platform.screens());
            if (!current.revision().equals(verification.revision()) || !current.observed().equals(verification.observed())) {
                return new Recovery(RecoveryState.PENDING, "Pointer topology changed during verification; " + detail);
            }
        }
        return new Recovery(state, detail);
    }

    private static boolean sameOffset(PointerLayoutStore.Position first, PointerLayoutStore.Position second) {
        return close(first.x(), second.x()) && close(first.y(), second.y());
    }

    private enum Edge { LEFT, RIGHT, ABOVE, BELOW }

    private static Edge touchingEdge(float x, float y, Tile oldTile, Tile oldAnchor) {
        boolean overlapsVertically = Math.min(y + oldTile.height(), oldAnchor.height()) - Math.max(y, 0f) > EPSILON;
        boolean overlapsHorizontally = Math.min(x + oldTile.width(), oldAnchor.width()) - Math.max(x, 0f) > EPSILON;
        if (overlapsVertically && close(x, oldAnchor.width())) return Edge.RIGHT;
        if (overlapsVertically && close(x, -oldTile.width())) return Edge.LEFT;
        if (overlapsHorizontally && close(y, oldAnchor.height())) return Edge.BELOW;
        if (overlapsHorizontally && close(y, -oldTile.height())) return Edge.ABOVE;
        return null;
    }

    private static Map<String, PointerLayoutStore.Position> projectOffsets(Map<String, Tile> historical,
            Map<String, PointerLayoutStore.Position> positions, Map<String, Tile> current, String anchor) {
        var locations = new LinkedHashMap<String, Tile>();
        for (String identity : current.keySet()) {
            Tile tile = historical.get(identity);
            var position = positions.get(identity);
            locations.put(identity, position == null ? tile : tile.at(position.x(), position.y()));
        }
        var projected = new LinkedHashMap<String, PointerLayoutStore.Position>();
        var placed = new ArrayList<String>();
        projected.put(anchor, new PointerLayoutStore.Position(0f, 0f));
        placed.add(anchor);
        // Walk touching edges so a resized intermediate display also shifts the displays attached to it.
        for (int i = 0; i < placed.size(); i++) {
            String parent = placed.get(i);
            Tile oldParent = locations.get(parent);
            Tile newParent = current.get(parent);
            var parentOffset = projected.get(parent);
            for (var entry : locations.entrySet()) {
                String identity = entry.getKey();
                if (projected.containsKey(identity)) continue;
                Tile oldTile = entry.getValue();
                float x = oldTile.x() - oldParent.x();
                float y = oldTile.y() - oldParent.y();
                Edge side = touchingEdge(x, y, oldTile, oldParent);
                if (side == null) continue;
                Tile newTile = current.get(identity);
                switch (side) {
                    case LEFT -> x = -newTile.width();
                    case RIGHT -> x = newParent.width();
                    case ABOVE -> y = -newTile.height();
                    case BELOW -> y = newParent.height();
                }
                projected.put(identity, new PointerLayoutStore.Position(parentOffset.x() + x, parentOffset.y() + y));
                placed.add(identity);
            }
        }
        Tile origin = locations.get(anchor);
        locations.forEach((identity, tile) -> projected.putIfAbsent(identity,
                new PointerLayoutStore.Position(tile.x() - origin.x(), tile.y() - origin.y())));
        return projected;
    }

    private static boolean journalContainsDisplay(String revision, String rawId) {
        if (revision == null) return false;
        String[] sections = revision.split("\\|", -1);
        var tiles = JOURNAL_TILE.matcher(sections[0]);
        var ids = new java.util.HashSet<String>();
        while (tiles.find()) ids.add(tiles.group(1));
        for (int i = 1; i < sections.length; i++) {
            var display = JOURNAL_DISPLAY.matcher(sections[i]);
            if (display.matches() && ids.contains(display.group(1))
                    && Integer.parseInt(display.group(3)) == MiracastPlatform.TYPE_WIFI
                    && sameWirelessReceiver(rawId, display.group(2))) return true;
        }
        return false;
    }

    private static Map<String, Tile> journalPositions(String revision,
            java.util.Collection<MiracastPlatform.Screen> observed, Set<String> identities) {
        if (revision == null) return Map.of();
        String[] sections = revision.split("\\|", -1);
        var tiles = new LinkedHashMap<Integer, Tile>();
        try {
            var matcher = JOURNAL_TILE.matcher(sections[0]);
            while (matcher.find()) {
                float x = Float.parseFloat(matcher.group(2));
                float y = Float.parseFloat(matcher.group(3));
                float width = Float.parseFloat(matcher.group(4));
                float height = Float.parseFloat(matcher.group(5));
                if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(width) || !Float.isFinite(height)
                        || width <= 0 || height <= 0) return Map.of();
                int id = Integer.parseInt(matcher.group(1));
                tiles.put(id, new Tile(id, x, y, width, height));
            }
            var positions = new LinkedHashMap<String, Tile>();
            for (int i = 1; i < sections.length; i++) {
                var display = JOURNAL_DISPLAY.matcher(sections[i]);
                if (!display.matches()) continue;
                var position = tiles.get(Integer.parseInt(display.group(1)));
                if (position == null) continue;
                String rawId = display.group(2);
                int type = Integer.parseInt(display.group(3));
                String identity = pointerIdentity(rawId, type == MiracastPlatform.TYPE_WIFI, "");
                // The legacy revision lacks the DeX Web display name. Only match that identity
                // when the same raw display is still visible and the live name verifies it.
                for (var screen : observed) {
                    if (type == MiracastPlatform.TYPE_WIFI && screen.uniqueId() != null
                            && "dexweb:internal".equals(stableIdentity(screen))
                            && sameWirelessReceiver(rawId, screen.uniqueId())) {
                        identity = "dexweb:internal";
                        break;
                    }
                }
                if (identities.contains(identity) && positions.putIfAbsent(identity, position) != null) return Map.of();
            }
            return positions;
        } catch (NumberFormatException invalid) {
            return Map.of();
        }
    }

    private static String recoveryDetail(Layout layout, Set<String> identities) {
        var displays = new ArrayList<String>();
        var seen = new java.util.HashSet<String>();
        for (var screen : new TreeMap<>(layout.observed()).values()) {
            String identity = stableIdentity(screen);
            seen.add(identity);
            displays.add(displayDetail(screen, layout.saved().containsKey(screen.id())));
        }
        var missing = new java.util.HashSet<>(identities);
        missing.removeAll(seen);
        return "journal=" + identityTokens(identities) + "; missing=" + identityTokens(missing)
                + "; displays=" + displays + "; primary=" + layout.primary() + "; topology=" + new TreeMap<>(layout.saved());
    }

    private static String displayDetail(MiracastPlatform.Screen screen, boolean inTopology) {
        return "#" + screen.id() + "{" + identityToken(stableIdentity(screen)) + ",type=" + screen.type()
                + ",state=" + screen.state() + ",layer=" + screen.layerStack() + ",group=" + screen.displayGroup()
                + ",mode=" + screen.width() + "x" + screen.height() + "@" + screen.dpi()
                + ",topology=" + inTopology + "}";
    }

    private static List<String> identityTokens(Set<String> identities) {
        return identities.stream().map(PointerLayout::identityToken).sorted().collect(Collectors.toList());
    }

    private static String identityToken(String identity) {
        if (identity.isEmpty()) return "unrecognized";
        return identity.substring(0, identity.indexOf(':') + 1) + Integer.toHexString(identity.hashCode());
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
        result.putInt("primaryDisplayId", layout.primary());
        result.putBoolean("sizeChanged", layout.resized());
        result.putParcelableArrayList("tiles", rows);
        result.putIntegerArrayList("excluded", new ArrayList<>(screens.stream().filter(screen ->
                screen.id() != 0 && !screen.virtual() && !layout.screens().containsKey(screen.id()))
                .map(MiracastPlatform.Screen::id).collect(java.util.stream.Collectors.toList())));
        return result;
    }

    static String topologySignature(MiracastPlatform platform, List<MiracastPlatform.Screen> screens) throws Exception {
        return topologySignature(Backend.of(platform), screens);
    }

    static String topologySignature(Backend platform, List<MiracastPlatform.Screen> screens) throws Exception {
        Layout layout = inspect(platform, screens);
        if (layout.saved().isEmpty() || !layout.saved().containsKey(layout.primary())) return "";
        var entries = new TreeMap<Integer, String>();
        for (int id : layout.saved().keySet()) {
            var screen = layout.observed().get(id);
            String identity = screen == null ? "" : stableIdentity(screen);
            entries.put(id, id + ":" + identity);
        }
        return layout.primary() + "|" + String.join(",", entries.values());
    }

    static Boolean phoneInTopology(Backend platform, List<MiracastPlatform.Screen> screens) {
        return displayInTopology(platform, screens, Display.DEFAULT_DISPLAY);
    }

    static Boolean displayInTopology(Backend platform, List<MiracastPlatform.Screen> screens, int displayId) {
        try {
            Layout layout = inspect(platform, screens);
            if (layout.saved().isEmpty()) return null;
            return layout.saved().containsKey(displayId);
        } catch (Exception | LinkageError ex) {
            return null;
        }
    }

    record TopologySnapshot(int primaryDisplayId, List<Tile> tiles) {}

    static TopologySnapshot readTopologySnapshot(Backend platform, List<MiracastPlatform.Screen> screens) {
        try {
            Layout layout = inspect(platform, screens);
            if (layout.saved().isEmpty()) return new TopologySnapshot(-1, List.of());
            return new TopologySnapshot(layout.primary(), new ArrayList<>(layout.live().values()));
        } catch (Exception | LinkageError ex) {
            return new TopologySnapshot(-1, List.of());
        }
    }

    static boolean apply(MiracastPlatform platform, String revision, int movedId, float x, float y,
                          Integer connectedDisplayId, PointerLayoutStore store) throws Exception {
        return apply(Backend.of(platform), revision, movedId, x, y, connectedDisplayId, store);
    }

    static boolean apply(Backend backend, String revision, int movedId, float x, float y,
                          Integer connectedDisplayId, PointerLayoutStore store) throws Exception {
        Layout layout = inspect(backend, backend.screens());
        boolean refresh = movedId == REFRESH;
        boolean refreshCurrent = refresh && (revision == null || revision.isEmpty());
        String initialRevision = layout.revision();
        if (!refreshCurrent && !initialRevision.equals(revision)) throw stale();
        if (!refresh && layout.screens().size() < 2) throw stale();

        Object topology = layout.topology();
        var expected = refresh && !backend.systemManagesPointerGeometry()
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
            backend.rearrangeTopology(topology, positions);
        }

        if (!writeVerified(backend, layout, topology, expected, primary, geometryChanged, refresh ? null : store)) {
            return apply(backend, revision, movedId, x, y, connectedDisplayId, store);
        }
        return true;
    }

    private static boolean writeVerified(Backend platform, Layout layout, Object topology,
                                         Map<Integer, Tile> expected, int primary, boolean geometryChanged,
                                         PointerLayoutStore store) throws Exception {
        var candidate = tiles(topology);
        if (!sameSizes(expected, candidate) || primary(topology) != primary) {
            throw new IllegalStateException("Android could not preserve the displays in the mouse layout");
        }
        if (!inspect(platform, platform.screens()).revision().equals(layout.revision())) throw stale();
        Ownership previous = store == null ? null : store.ownership();
        var original = new LinkedHashMap<String, PointerLayoutStore.Position>();
        if (store != null) {
            var positions = byIdentity(layout);
            if (positions.isEmpty() || positions.size() != candidate.size()) {
                throw new IllegalStateException("Could not verify the ownership of every display in the pointer layout");
            }
            String phoneId = phoneIdentity(layout);
            var outcome = evaluateTransition(previous, layout.revision(), layout.observed().values(), positions, primary, phoneId);
            if (outcome.original() == null) {
                throw new IllegalStateException("Restore the pointer layout for the original displays first: " + outcome.reason());
            }
            original.putAll(outcome.original());
            var candidateRevision = new Layout(topology, primary, candidate, layout.live(), layout.screens(), layout.observed());
            store.saveOwnership(new Ownership(candidateRevision.revision(), original, layout.revision()));
        }
        if (!platform.writeTopology(topology, geometryChanged)) {
            if (store != null) store.saveOwnership(previous);
            return false;
        }

        Object readback = platform.readTopology();
        if (primary(readback) != primary || !sameArrangement(candidate, tiles(readback), primary)) {
            throw new IllegalStateException("Firmware did not retain the requested mouse layout");
        }
        if (store != null) {
            var after = inspect(platform, platform.screens());
            if (!layout.observed().equals(after.observed()) || primary != after.primary()
                    || !sameArrangement(candidate, after.saved(), primary)) throw stale();
            store.saveOwnership(new Ownership(after.revision(), original, null));
        }
        return true;
    }

    record TransitionOutcome(
            Map<String, PointerLayoutStore.Position> original,
            String reason,
            RecoveryState recoveryState
    ) {}

    static String phoneIdentity(Layout layout) {
        var screen = layout.observed().get(Display.DEFAULT_DISPLAY);
        if (screen != null) {
            String identity = stableIdentity(screen);
            if (!identity.isEmpty()) return identity;
        }
        return "";
    }

    static String journalPhoneIdentity(String revision) {
        if (revision == null) return "";
        String[] sections = revision.split("\\|", -1);
        for (int i = 1; i < sections.length; i++) {
            var display = JOURNAL_DISPLAY.matcher(sections[i]);
            if (display.matches() && Integer.parseInt(display.group(1)) == Display.DEFAULT_DISPLAY) {
                return pointerIdentity(display.group(2), false, "");
            }
        }
        return "";
    }

    static boolean isPhoneOnlyDifference(Set<String> first, Set<String> second, String phoneId) {
        if (first.isEmpty() || second.isEmpty() || first.equals(second) || phoneId == null || phoneId.isEmpty()) {
            return false;
        }
        var diff = new java.util.HashSet<>(first);
        for (String id : second) {
            if (!diff.add(id)) diff.remove(id);
        }
        return diff.size() == 1 && diff.contains(phoneId);
    }

    static Map<String, PointerLayoutStore.Position> transitionOriginal(
            Ownership previous,
            String currentRevision,
            java.util.Collection<MiracastPlatform.Screen> observed,
            Map<String, Tile> livePositions,
            int primary,
            String phoneId
    ) {
        return evaluateTransition(previous, currentRevision, observed, livePositions, primary, phoneId).original();
    }

    /**
     * Evaluates whether a previous recovery journal can safely transition to the current display
     * membership (identified strictly by {@code stableIdentity}, never by transient display ID).
     *
     * <p>Preserves original baselines for surviving displays still at our applied offset, adopts
     * external Samsung Settings edits instead of overwriting them, allows detached old journals to
     * transition, and fails closed on interrupted writes ({@code priorRevision != null}) or
     * unverifiable surviving entries while reporting detailed diagnostics.
     */
    static TransitionOutcome evaluateTransition(
            Ownership previous,
            String currentRevision,
            java.util.Collection<MiracastPlatform.Screen> observed,
            Map<String, Tile> livePositions,
            int primary,
            String phoneId
    ) {
        if (previous == null) {
            return new TransitionOutcome(toRelativePositions(livePositions, primary),
                    "fresh_journal", RecoveryState.RESTORED);
        }
        var oldSet = previous.original().keySet();
        var newSet = livePositions.keySet();
        var surviving = new LinkedHashMap<String, Tile>();
        for (var entry : livePositions.entrySet()) {
            if (oldSet.contains(entry.getKey())) {
                surviving.put(entry.getKey(), entry.getValue());
            }
        }
        if (previous.priorRevision() != null) {
            String diag = transitionDiagnostic("interrupted_write", oldSet, newSet, surviving.keySet(), RecoveryState.PENDING);
            throw new IllegalStateException("Restore the interrupted pointer layout before applying another change: " + diag);
        }
        if (oldSet.equals(newSet)) {
            if (previous.revision().equals(currentRevision)) {
                return new TransitionOutcome(new LinkedHashMap<>(previous.original()),
                        "same_membership_owned_revision", RecoveryState.RESTORED);
            }
            return new TransitionOutcome(toRelativePositions(livePositions, primary),
                    "same_membership_external_revision", RecoveryState.SUPERSEDED);
        }
        if (surviving.size() < 2) {
            String diag = transitionDiagnostic("old_journal_detached", oldSet, newSet, surviving.keySet(), RecoveryState.DETACHED);
            return new TransitionOutcome(toRelativePositions(livePositions, primary), diag, RecoveryState.DETACHED);
        }

        var applied = journalPositions(previous.revision(), observed, oldSet);
        if (!applied.keySet().containsAll(surviving.keySet())) {
            String diag = transitionDiagnostic("unverifiable_surviving_applied", oldSet, newSet, surviving.keySet(), RecoveryState.PENDING)
                    + ", appliedKeys=" + identityTokens(applied.keySet());
            return new TransitionOutcome(null, diag, RecoveryState.PENDING);
        }

        String resolvedPhoneId = phoneId != null && !phoneId.isEmpty()
                ? phoneId : journalPhoneIdentity(previous.revision());
        boolean phoneOnly = isPhoneOnlyDifference(oldSet, newSet, resolvedPhoneId);
        String survivingAnchor = surviving.entrySet().stream()
                .filter(entry -> entry.getValue().id() == primary)
                .map(Map.Entry::getKey).findFirst().orElse(surviving.keySet().iterator().next());
        Tile anchorLive = surviving.get(survivingAnchor);
        var originalOffsets = projectOffsets(applied, previous.original(), surviving, survivingAnchor);
        var appliedOffsets = projectOffsets(applied, Map.of(), surviving, survivingAnchor);

        var candidateTiles = new LinkedHashMap<Integer, Tile>();
        boolean anyOwnedStillMoved = false;
        boolean anyExternalMove = false;
        for (var entry : surviving.entrySet()) {
            String identity = entry.getKey();
            Tile tile = entry.getValue();
            var actual = new PointerLayoutStore.Position(tile.x() - anchorLive.x(), tile.y() - anchorLive.y());
            var originalOffset = originalOffsets.get(identity);
            var appliedOffset = appliedOffsets.get(identity);
            if (sameOffset(actual, originalOffset)) {
                candidateTiles.put(tile.id(), tile.at(originalOffset.x(), originalOffset.y()));
            } else if (sameOffset(actual, appliedOffset)) {
                anyOwnedStillMoved = true;
                candidateTiles.put(tile.id(), tile.at(originalOffset.x(), originalOffset.y()));
            } else {
                anyExternalMove = true;
                candidateTiles.put(tile.id(), tile.at(actual.x(), actual.y()));
            }
        }
        // Attach newly added displays (phone #0 or replacement Miracast/wired) at their live offset relative to anchor.
        for (var entry : livePositions.entrySet()) {
            if (surviving.containsKey(entry.getKey())) continue;
            Tile added = entry.getValue();
            candidateTiles.put(added.id(), added.at(added.x() - anchorLive.x(), added.y() - anchorLive.y()));
        }

        RecoveryState state;
        String reasonTag;
        if (!anyOwnedStillMoved && anyExternalMove) {
            state = RecoveryState.SUPERSEDED;
            reasonTag = phoneOnly ? "phone_transition_superseded" : "membership_transition_superseded";
            return new TransitionOutcome(toRelativePositions(livePositions, primary),
                    transitionDiagnostic(reasonTag, oldSet, newSet, surviving.keySet(), state), state);
        }
        if (!isConnectedNonOverlapping(candidateTiles)) {
            state = RecoveryState.SUPERSEDED;
            reasonTag = phoneOnly ? "phone_transition_overlap_fallback" : "membership_transition_overlap_fallback";
            return new TransitionOutcome(toRelativePositions(livePositions, primary),
                    transitionDiagnostic(reasonTag, oldSet, newSet, surviving.keySet(), state), state);
        }
        Tile primaryTile = candidateTiles.get(primary);
        if (primaryTile == null) {
            state = RecoveryState.SUPERSEDED;
            reasonTag = "membership_transition_primary_fallback";
            return new TransitionOutcome(toRelativePositions(livePositions, primary),
                    transitionDiagnostic(reasonTag, oldSet, newSet, surviving.keySet(), state), state);
        }
        var result = new LinkedHashMap<String, PointerLayoutStore.Position>();
        for (var entry : livePositions.entrySet()) {
            Tile placed = candidateTiles.get(entry.getValue().id());
            if (placed == null) {
                return new TransitionOutcome(toRelativePositions(livePositions, primary),
                        transitionDiagnostic("membership_transition_incomplete_fallback", oldSet, newSet, surviving.keySet(), RecoveryState.SUPERSEDED),
                        RecoveryState.SUPERSEDED);
            }
            result.put(entry.getKey(), new PointerLayoutStore.Position(
                    placed.x() - primaryTile.x(), placed.y() - primaryTile.y()));
        }
        state = anyOwnedStillMoved ? RecoveryState.RESTORED : RecoveryState.SUPERSEDED;
        reasonTag = phoneOnly ? "phone_transition_preserved" : "membership_transition_preserved";
        return new TransitionOutcome(result,
                transitionDiagnostic(reasonTag, oldSet, newSet, surviving.keySet(), state), state);
    }

    private static String transitionDiagnostic(
            String reason,
            Set<String> oldSet,
            Set<String> newSet,
            Set<String> surviving,
            RecoveryState state
    ) {
        return "reason=" + reason
                + ", recoveryState=" + state
                + ", old=" + identityTokens(oldSet)
                + ", new=" + identityTokens(newSet)
                + ", surviving=" + identityTokens(surviving);
    }

    private static Map<String, PointerLayoutStore.Position> toRelativePositions(Map<String, Tile> positions, int primary) {
        Tile anchor = positions.values().stream()
                .filter(tile -> tile.id() == primary)
                .findFirst().orElse(positions.values().iterator().next());
        var result = new LinkedHashMap<String, PointerLayoutStore.Position>();
        positions.forEach((id, tile) -> result.put(id,
                new PointerLayoutStore.Position(tile.x() - anchor.x(), tile.y() - anchor.y())));
        return result;
    }

    static boolean isConnectedNonOverlapping(Map<Integer, Tile> tiles) {
        if (tiles.isEmpty()) return false;
        var list = List.copyOf(tiles.values());
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                if (overlaps(list.get(i), list.get(j))) return false;
            }
        }
        var visited = new java.util.HashSet<Integer>();
        var queue = new ArrayList<Tile>();
        queue.add(list.get(0));
        visited.add(list.get(0).id());
        for (int i = 0; i < queue.size(); i++) {
            Tile current = queue.get(i);
            for (Tile other : list) {
                if (visited.contains(other.id())) continue;
                float dx = other.x() - current.x();
                float dy = other.y() - current.y();
                if (touchingEdge(dx, dy, other, current) != null) {
                    visited.add(other.id());
                    queue.add(other);
                }
            }
        }
        return visited.size() == list.size();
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

    /**
     * Captures layout edits performed externally (e.g. Samsung DeX Settings) on an already-settled
     * topology so future reconnects or toggles preserve the user's newest arrangement instead of
     * overwriting it with an older saved profile.
     */
    static boolean syncExternalEdit(MiracastPlatform platform, PointerLayoutStore store, Ownership ownership)
            throws Exception {
        return syncExternalEdit(Backend.of(platform), store, ownership);
    }

    static boolean syncExternalEdit(Backend platform, PointerLayoutStore store, Ownership ownership)
            throws Exception {
        Layout layout = inspect(platform, platform.screens());
        Map<String, Tile> displays = byIdentity(layout);
        if (displays.size() < 2) return false;
        if (displays.values().stream().anyMatch(tile -> layout.observed().get(tile.id()).state() != Display.STATE_ON)) {
            return false;
        }
        String anchor = displays.entrySet().stream()
                .filter(entry -> entry.getValue().id() == layout.primary())
                .map(Map.Entry::getKey).findFirst().orElse(null);
        if (anchor == null) return false;
        Tile currentAnchor = displays.get(anchor);

        var saved = store.find(displays.keySet());
        if (!saved.isEmpty()) {
            var savedOffsets = projectOffsets(displays, saved, displays, anchor);
            var savedTiles = new LinkedHashMap<Integer, Tile>();
            displays.forEach((identity, tile) -> {
                var offset = savedOffsets.get(identity);
                savedTiles.put(tile.id(), tile.at(currentAnchor.x() + offset.x(), currentAnchor.y() + offset.y()));
            });
            if (sameArrangement(savedTiles, layout.live(), layout.primary())) {
                return false;
            }
            remember(layout, displays, store);
            return true;
        }

        if (ownership != null && ownership.priorRevision() == null
                && ownership.original().keySet().equals(displays.keySet())
                && !ownership.revision().equals(layout.revision())) {
            remember(layout, displays, store);
            return true;
        }
        return false;
    }

    record Restore(String membership, boolean changed) {}

    static Restore restoreSaved(MiracastPlatform platform, PointerLayoutStore store, String previous,
                                Ownership ownership, Set<Integer> connectedDisplays) throws Exception {
        return restoreSaved(Backend.of(platform), store, previous, ownership, connectedDisplays);
    }

    static Restore restoreSaved(Backend platform, PointerLayoutStore store, String previous,
                                Ownership ownership, Set<Integer> connectedDisplays) throws Exception {
        Layout layout = inspect(platform, platform.screens());
        Map<String, Tile> displays = byIdentity(layout);
        if (!canRestoreProfile(ownership, store.isRestorePaused()) || displays.size() < 2) {
            return new Restore("", false);
        }
        if (displays.values().stream().anyMatch(tile -> layout.observed().get(tile.id()).state() != Display.STATE_ON)) {
            return new Restore("", false);
        }
        String phoneId = phoneIdentity(layout);
        if (phoneId.isEmpty()) phoneId = journalPhoneIdentity(ownership.revision());
        boolean sameMembership = displays.keySet().equals(ownership.original().keySet());
        boolean phoneTransition = !sameMembership
                && isPhoneOnlyDifference(ownership.original().keySet(), displays.keySet(), phoneId);
        boolean connected = displays.values().stream().anyMatch(tile -> connectedDisplays.contains(tile.id()));
        String membership = new TreeMap<>(displays).entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue().id())
                .collect(java.util.stream.Collectors.joining("|"));
        if (!sameMembership && !phoneTransition) {
            // Non-phone membership change (e.g. switching Miracast receiver A -> B):
            // only apply an exact profile saved for this specific display combination on connect.
            if (!connected) return new Restore(membership, false);
            var exactSaved = store.find(displays.keySet());
            if (exactSaved.isEmpty()) return new Restore(membership, false);
        }
        if (membership.equals(previous) && !connected) {
            return new Restore(membership, false);
        }

        String anchor = displays.entrySet().stream().filter(entry -> entry.getValue().id() == layout.primary())
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        Tile currentAnchor = displays.get(anchor);
        var restored = new LinkedHashMap<Integer, Tile>();

        if (sameMembership) {
            var saved = store.find(displays.keySet());
            if (saved.isEmpty()) return new Restore(membership, false);
            var applied = journalPositions(ownership.revision(), layout.observed().values(), ownership.original().keySet());
            if (!reconnectedAtOriginalOffsets(displays, applied, ownership.original(), connectedDisplays)) {
                return new Restore(membership, false);
            }
            var savedOffsets = projectOffsets(applied, saved, displays, anchor);
            displays.forEach((identity, tile) -> {
                var offset = savedOffsets.get(identity);
                restored.put(tile.id(), tile.at(currentAnchor.x() + offset.x(), currentAnchor.y() + offset.y()));
            });
        } else {
            var exactSaved = store.find(displays.keySet());
            if (!exactSaved.isEmpty()) {
                var savedOffsets = projectOffsets(displays, exactSaved, displays, anchor);
                displays.forEach((identity, tile) -> {
                    var offset = savedOffsets.get(identity);
                    restored.put(tile.id(), tile.at(currentAnchor.x() + offset.x(), currentAnchor.y() + offset.y()));
                });
            } else if (phoneTransition && displays.size() < ownership.original().size()) {
                // 3 -> 2 (phone removed): preserve DeX pair relative offsets if they were touching in a saved profile.
                var superset = store.findContaining(displays.keySet());
                if (superset.isEmpty()) return new Restore(membership, false);
                var savedOffsets = projectOffsets(displays, superset, displays, anchor);
                displays.forEach((identity, tile) -> {
                    var offset = savedOffsets.get(identity);
                    restored.put(tile.id(), tile.at(currentAnchor.x() + offset.x(), currentAnchor.y() + offset.y()));
                });
            } else if (phoneTransition) {
                // 2 -> 3 (phone added): keep saved DeX pair relative offsets and attach phone without overlap.
                var dexDisplays = new LinkedHashMap<>(displays);
                dexDisplays.remove(phoneId);
                if (dexDisplays.size() < 2 || !displays.containsKey(phoneId)) {
                    return new Restore(membership, false);
                }
                var dexSaved = store.find(dexDisplays.keySet());
                if (dexSaved.isEmpty()) return new Restore(membership, false);
                String dexAnchor = dexDisplays.entrySet().stream()
                        .filter(entry -> entry.getValue().id() == layout.primary())
                        .map(Map.Entry::getKey).findFirst()
                        .orElse(dexDisplays.keySet().iterator().next());
                Tile liveDexAnchor = dexDisplays.get(dexAnchor);
                var dexOffsets = projectOffsets(dexDisplays, dexSaved, dexDisplays, dexAnchor);
                var dexPlaced = new LinkedHashMap<Integer, Tile>();
                dexDisplays.forEach((identity, tile) -> {
                    var offset = dexOffsets.get(identity);
                    dexPlaced.put(tile.id(), tile.at(liveDexAnchor.x() + offset.x(), liveDexAnchor.y() + offset.y()));
                });
                if (sameArrangement(dexPlaced, liveSubset(layout.live(), dexPlaced.keySet()), liveDexAnchor.id())) {
                    return new Restore(membership, false);
                }
                Tile phoneLive = displays.get(phoneId);
                restored.putAll(dexPlaced);
                var withLivePhone = new LinkedHashMap<>(restored);
                withLivePhone.put(phoneLive.id(), phoneLive);
                if (isConnectedNonOverlapping(withLivePhone)) {
                    restored.put(phoneLive.id(), phoneLive);
                } else {
                    restored.put(phoneLive.id(), snap(phoneLive, List.copyOf(dexPlaced.values())));
                }
            } else {
                return new Restore(membership, false);
            }
        }

        if (!isConnectedNonOverlapping(restored)) {
            return new Restore(membership, false);
        }
        if (sameArrangement(restored, layout.live(), layout.primary())) {
            return new Restore(membership, false);
        }
        platform.rearrangeTopology(layout.topology(), restored);
        if (!sameArrangement(restored, tiles(layout.topology()), layout.primary())) {
            return new Restore(membership, false);
        }
        boolean changed = writeVerified(platform, layout, layout.topology(), layout.live(), layout.primary(), false, store);
        return new Restore(membership, changed);
    }

    private static Map<Integer, Tile> liveSubset(Map<Integer, Tile> live, Set<Integer> ids) {
        var result = new LinkedHashMap<Integer, Tile>();
        for (int id : ids) {
            Tile tile = live.get(id);
            if (tile != null) result.put(id, tile);
        }
        return result;
    }

    static boolean canRestoreProfile(Ownership ownership, boolean paused) {
        return !paused && ownership != null && ownership.priorRevision() == null;
    }

    static boolean reconnectedAtOriginalOffsets(Map<String, Tile> displays, Map<String, Tile> applied,
                                                Map<String, PointerLayoutStore.Position> original,
                                                Set<Integer> connectedDisplays) {
        if (!applied.keySet().equals(displays.keySet())) return false;
        if (displays.entrySet().stream().noneMatch(entry -> connectedDisplays.contains(entry.getValue().id())
                || entry.getValue().id() != applied.get(entry.getKey()).id())) return false;
        String anchor = displays.keySet().iterator().next();
        Tile origin = displays.get(anchor);
        var originals = projectOffsets(applied, original, displays, anchor);
        return displays.entrySet().stream().allMatch(entry -> {
            Tile tile = entry.getValue();
            var actual = new PointerLayoutStore.Position(tile.x() - origin.x(), tile.y() - origin.y());
            return sameOffset(actual, originals.get(entry.getKey()));
        });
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
            return pointerIdentity(uniqueId, false, "");
        }
        if (screen.type() != MiracastPlatform.TYPE_WIFI) return "";
        return pointerIdentity(uniqueId, true, screen.name());
    }

    private static String pointerIdentity(String uniqueId, boolean wireless, String name) {
        if (!wireless) return uniqueId.startsWith("local:") ? uniqueId : "";
        String id = uniqueId.toLowerCase(Locale.ROOT);
        String prefix = id.startsWith("wifi:desktop:") ? "wifi:desktop:" : "wifi:";
        if (!id.startsWith(prefix)) return "";
        String receiver = MiracastPlatform.receiverKey(id.substring(prefix.length()));
        if (receiver.isEmpty()) return "";
        if (name != null && name.matches("DeX Web [0-9a-f]{10}")
                && receiver.replace(":", "").equals("02" + name.substring("DeX Web ".length()))) {
            return "dexweb:internal";
        }
        return "wifi:" + receiver;
    }

    private static boolean sameWirelessReceiver(String first, String second) {
        String receiver = pointerIdentity(first, true, "");
        return !receiver.isEmpty() && receiver.equals(pointerIdentity(second, true, ""));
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
        return inspect(Backend.of(platform), screens);
    }

    private static Layout inspect(Backend platform, List<MiracastPlatform.Screen> screens) throws Exception {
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
