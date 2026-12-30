/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import megamek.common.NuclearDetonation;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.board.RailRoute;
import org.megamek.render.math.Vector2;

/** Contact times belong to the playback, independent of which terrain revision the loader is preparing. */
final class VulkanFallClock {
    /** A null tree identifies the structure at this address: the deck, or what stands beneath it. A grove can lose only some of its trees. */
    record Key(Coords at, boolean deck, BoardScene.Feature tree) {
        Key(HexStructure structure) { this(structure.coords(), structure.deck(), null); }
        Key(Coords at, BoardScene.Feature tree) { this(at, false, tree); }
    }

    /** Whether the feature comes down with its hex's deck, else with the building or the fuel tank there. */
    static boolean part(BoardScene.Feature feature, boolean deck) {
        return deck ? "bridge".equals(feature.asset()) || GpuAuthoredBuilding.deck(feature)
                    || BoardRail.route(feature) && RailRoute.onDeck(feature.decoration())
              : feature.kind() == BoardScene.FeatureKind.BUILDING || feature.kind() == BoardScene.FeatureKind.FUEL_TANK;
    }

    record Start(double time, BoardScene.TileTransition.Collapse collapse, Coords from, float strength,
          float slowness, boolean burst, double cleared) {
        Start clearedAt(double now) { return new Start(time, collapse, from, strength, slowness, burst, now); }

        /** Supply the shared closed-form motion with a local origin in time to retain sub-frame precision. */
        void fill(float[] slot, Key key, float floor, float roof, float gravity) {
            var middle = BoardGeometry.center(key.at(), 0);
            var push = new Vector2();
            int flags = 0;
            if (collapse != null) {
                flags = FallForm.push(collapse, middle, roof, strength, push);
            } else if (from != null) {
                push.set(middle.x - BoardGeometry.centerX(from), middle.y - BoardGeometry.centerY(from));
                if (push.isZero(.001f)) { push.set(1, 0); }
                push.nor();
            }
            boolean shatter = burst || key.tree() != null && !BoardWind.sways(key.tree().asset());
            if (shatter) { flags |= FallForm.BURST; }
            if (slowness > 0) {
                flags |= FallForm.BLAST;
                slot[9] = BoardGeometry.centerX(from);
                slot[10] = BoardGeometry.centerY(from);
                slot[11] = slowness;
                slot[0] = -slowness * Vector2.dst(middle.x, middle.y, slot[9], slot[10]);
            }
            slot[1] = flags;
            slot[2] = push.x;
            slot[3] = push.y;
            slot[4] = middle.x;
            slot[5] = middle.y;
            slot[6] = floor;
            slot[7] = roof;
            float span = BoardGeometry.height() * slowness;
            float settle = key.tree() != null && !shatter ? FallForm.TREE_FALL_SECONDS
                  : FallForm.settleTime(roof - floor, gravity, shatter);
            slot[8] = Math.max(span + settle, (float) (cleared - time)) + FallForm.REST_SECONDS;
        }
    }

    private final Map<Key, Start> started = new HashMap<>();
    private final Set<HexStructure> condemned = new HashSet<>();
    private BoardScene.TileTransition transition;
    /** The tiles of a scene without some of its structures: one list, however often it is asked for. */
    private record Cleared(List<BoardScene.Tile> source, Set<HexStructure> gone, List<BoardScene.Tile> tiles) {
        boolean of(BoardScene scene, Set<HexStructure> structures) { return source == scene.tiles() && gone.equals(structures); }
    }
    private Cleared shown, ahead;
    private double clock, prune;

    double seconds() { return clock; }
    Start get(Key key) { return started.get(key); }

    void clear() {
        clock = prune = 0;
        transition = null;
        shown = ahead = null;
        started.clear();
        condemned.clear();
    }

    /** Skipped: nothing is seen to fall, but what an attack or a strike brought down stays gone. */
    void skip() { started.clear(); }

    void advance(double seconds, BoardScene.TileTransition change, float progress) {
        if (seconds > 0 && (change == null || progress > 0 || change.collapses().isEmpty())) {
            clock += seconds;
            if (!started.isEmpty() && clock >= prune) {
                started.values().removeIf(start -> clock - Math.max(start.time(), start.cleared()) > FallForm.MAX_DURATION);
                prune = clock + 1;
            }
        }
        if (change == transition) { return; }
        transition = change;
        if (change == null || change.collapses().isEmpty()) { return; }
        var first = FallForm.first(change.collapses());
        for (var fall : change.collapses()) {
            started.putIfAbsent(new Key(fall.structure()), collapse(first, fall, clock));
        }
    }

    /** A structure that gives way under its own weight or a hit, after those nearer to {@code first}. */
    private Start collapse(Coords first, BoardScene.TileTransition.Collapse fall, double cleared) {
        return new Start(clock + FallForm.delay(first, fall.coords()), fall, null, 0, 0, false, cleared);
    }

    /** The structures a shot brings down as it lands: a nuclear round's with its front. */
    void hit(BoardScene.Combat shot) {
        var stats = GpuArtilleryBlast.nuclearStats(shot.result().shot());
        var first = FallForm.first(shot.collapses());
        for (var fall : shot.collapses()) {
            condemn(fall, stats == null ? collapse(first, fall, Double.POSITIVE_INFINITY)
                  : front(GpuArtilleryBlast.impact(shot.result()), GpuArtilleryBlast.nuclearRadius(stats), false,
                        fall.coords(), fall));
        }
    }

    /** The rules bring it down later, so the terrain loses it now and its debris lies there until then. */
    private void condemn(BoardScene.TileTransition.Collapse fall, Start start) {
        if (condemned.add(fall.structure())) { started.putIfAbsent(new Key(fall.structure()), start); }
    }

    /** Whether an attack or a strike brought down the structure, which the rules still have standing. */
    boolean condemned(HexStructure structure) { return condemned.contains(structure); }

    void broken(BoardScene.SceneUpdate hit) {
        if (hit.hit() == null || hit.hit().from() == null) { return; }
        var origin = hit.hit().from().coords();
        var event = new Start(clock, null, origin, 0, 0, true, clock);
        for (var grove : hit.broken()) {
            for (var tree : grove.trees()) { started.putIfAbsent(new Key(grove.coords(), tree), event); }
        }
    }

    void strike(BoardScene.Detonation event) {
        if (event.collapses().isEmpty() && event.felled().isEmpty()) { return; }
        var result = event.result();
        float radius = GpuArtilleryBlast.nuclearRadius(result.stats());
        boolean explosion = result.kind() == NuclearDetonation.Kind.EXPLOSION;
        for (var fall : event.collapses()) {
            condemn(fall, front(result.coords(), radius, explosion, fall.coords(), fall));
        }
        for (var grove : event.felled()) {
            var start = front(result.coords(), radius, explosion, grove.coords(), null);
            for (var tree : grove.trees()) { started.putIfAbsent(new Key(grove.coords(), tree), start); }
        }
    }

    private Start front(Coords origin, float radius, boolean explosion, Coords at, BoardScene.TileTransition.Collapse fall) {
        float distance = Vector2.dst(BoardGeometry.centerX(origin), BoardGeometry.centerY(origin),
              BoardGeometry.centerX(at), BoardGeometry.centerY(at));
        float speed = GpuArtilleryBlast.SECONDS_PER_PLAYBACK;
        float near = 1 - Math.clamp(distance / radius, 0, 1);
        boolean burst = explosion && fall != null && fall.before().cover().structure() == BoardScene.Cover.FUEL_TANK;
        return new Start(clock + GpuArtilleryBlast.shockArrival(distance, radius) / speed, fall, origin,
              explosion ? 0 : 1 + 3 * near * near, GpuArtilleryBlast.shockSlowness(distance, radius) / speed, burst,
              fall == null ? clock : Double.POSITIVE_INFINITY);
    }

    /**
     * The scene without what attacks and strikes brought down before the rules' checkpoint at the phase's end. Once a
     * scene shows it gone itself, that one's rubble takes the place of the debris.
     */
    BoardScene present(BoardScene scene) {
        if (condemned.isEmpty()) { return scene; }
        if (shown == null || !shown.of(scene, condemned)) {
            condemned.removeIf(structure -> {
                var tile = scene.tile(structure.coords());
                if (tile != null && BoardScene.TileTransition.structure(tile, structure.deck())) { return false; }
                // Keep settled fragments at rest until the gameplay checkpoint supplies real rubble.
                started.computeIfPresent(new Key(structure), (key, start) -> start.clearedAt(clock));
                return true;
            });
            shown = cleared(scene, condemned);
        }
        return scene.withTerrain(shown.tiles(), scene.ground());
    }

    /** A scene still to come as {@link #present} will show it, with the {@code doomed} structures down as well. */
    BoardScene forecast(BoardScene scene, Set<HexStructure> doomed) {
        var gone = new HashSet<>(condemned);
        gone.addAll(doomed);
        if (gone.isEmpty()) { return scene; }
        if (ahead == null || !ahead.of(scene, gone)) { ahead = cleared(scene, gone); }
        return scene.withTerrain(ahead.tiles(), scene.ground());
    }

    /** What a board built with {@code scene} shows once those of its {@code armed} structures that are down have fallen. */
    BoardScene fallen(BoardScene scene, Predicate<HexStructure> armed) {
        var gone = condemned.stream().filter(armed).collect(Collectors.toSet());
        return gone.isEmpty() ? scene : scene.withTerrain(cleared(scene, gone).tiles(), scene.ground());
    }

    /** Without the structures, on their original footing. */
    private static Cleared cleared(BoardScene scene, Set<HexStructure> gone) {
        List<BoardScene.Tile> tiles = new ArrayList<>(scene.tiles());
        boolean changed = false;
        for (var structure : gone) {
            if (scene.tile(structure.coords()) == null) { continue; }
            int index = scene.index(structure.coords());
            var tile = tiles.get(index);
            var standing = tile.features().stream().filter(feature -> !part(feature, structure.deck())).toList();
            if (standing.size() == tile.features().size()) { continue; }
            tiles.set(index, tile.withStanding(standing));
            changed = true;
        }
        return new Cleared(scene.tiles(), Set.copyOf(gone), changed ? List.copyOf(tiles) : scene.tiles());
    }
}
