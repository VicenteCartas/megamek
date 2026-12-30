/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import megamek.common.board.Board;
import megamek.common.board.BoardDecoration;
import megamek.common.board.Coords;
import org.junit.jupiter.api.Test;

class RoofPlanTest {
    private static final RoofPlan STRIP = plan(1, false), FIELDS = plan(2, true);
    private static final Coords MIDDLE = new Coords(2, 3);

    private static RoofPlan plan(int courts, boolean fields) {
        Map<String, Map<String, List<double[]>>> layouts = new HashMap<>();
        for (String name : ends()) { if (fields || name.startsWith("strip")) { layouts.put(name, Map.of()); } }
        for (String piece : List.of("court-0", "court-1", "joint-0", "wall-0", "alone-0")) { layouts.put(piece, Map.of()); }
        if (fields) { layouts.put("bay-0", Map.of()); }
        return new RoofPlan(courts, 2, layouts);
    }

    /** Every way a half of a hex can end, of one strip and of two fields. */
    private static List<String> ends() {
        List<String> names = new ArrayList<>(), whole = List.of("on", "cut", "edge"), open = List.of("notch", "slant");
        for (var ends : List.of(whole, open)) {
            for (String right : ends) {
                for (String left : ends == whole ? List.of(right) : open) {
                    names.add("strip-0-" + right + "-" + left);
                    for (String side : List.of("wide", "wall")) {
                        for (String other : List.of("wide", "wall")) {
                            // No next row lies beside a side that is not linked.
                            if ((right + side).equals("slantwide") || (left + other).equals("slantwide")) { continue; }
                            for (int field = 0; field < 2; field++) {
                                names.add("field-%d-%s-%s-%s-%s".formatted(field, right, side, left, other));
                            }
                        }
                    }
                }
            }
        }
        return names;
    }

    /** A row of six hexes with a wing of two off its middle; a taller neighbour of the same design ends the row. */
    private static Board board() {
        var tower = new Coords(2, 7);
        return board(List.of(new Coords(2, 1), new Coords(2, 2), MIDDLE, new Coords(2, 4), new Coords(2, 5), new Coords(2, 6),
              new Coords(3, 3), new Coords(4, 4), tower), tower);
    }

    /** Seven rows of five hexes side by side: the run and three to a side at most. */
    private static Board block() {
        List<Coords> building = new ArrayList<>();
        for (int x = 0; x < 7; x++) { for (int y = 2; y < 7; y++) { building.add(new Coords(x, y)); } }
        return board(building, null);
    }

    private static Board board(List<Coords> building, Coords tower) {
        var text = new StringBuilder("size 7 9\n");
        for (int y = 0; y < 9; y++) {
            for (int x = 0; x < 7; x++) {
                var at = new Coords(x, y);
                int exits = 0;
                for (int side = 0; side < 6; side++) { exits |= building.contains(at.translated(side)) ? 1 << side : 0; }
                text.append("hex 0%d0%d 0 \"%s\" \"\"\n".formatted(x + 1, y + 1, building.contains(at)
                      ? "building:2:%d;bldg_elev:%d;bldg_cf:40".formatted(exits, at.equals(tower) ? 5 : 3) : ""));
            }
        }
        var board = new Board();
        board.load(text + "end\n", null);
        return board;
    }

    private static BoardScene scene(Board board) {
        return new BoardScene(0, board.getWidth(), board.getHeight(), BoardTiles.captureAll(board), List.of(), List.of(), -1, "", List.of());
    }

    private static Map<Coords, RoofPlan.Roof> lay(Board board, Coords at) { return lay(STRIP, board, at); }

    private static Map<Coords, RoofPlan.Roof> lay(RoofPlan plan, Board board, Coords at) { return lay(plan, scene(board), at); }

    private static Map<Coords, RoofPlan.Roof> lay(RoofPlan plan, BoardScene scene, Coords at) {
        var tile = scene.tile(at);
        String asset = tile.features().stream().filter(f -> f.kind() == BoardScene.FeatureKind.BUILDING).findFirst().orElseThrow().asset();
        return plan.lay(scene, tile, asset, false);
    }

    private static void decorate(Board board, Coords at, BoardDecoration.Placement placement) {
        board.getHex(at).setDecorations(List.of(new BoardDecoration("mast", "prop", "scenery/vehicles/car", null, 0, 0, 0,
              false, 1, placement, 0)));
    }

    private static long count(RoofPlan.Roof roof, String kind) {
        return roof.fittings().stream().filter(f -> f.name().startsWith(kind)).count();
    }

    @Test
    void everyHexOfABuildingFindsTheSamePlan() {
        // A whole build asks from its first hex, the update of one hex from any.
        var whole = lay(board(), new Coords(2, 1));
        assertEquals(8, whole.size(), "The taller hex has a roof of its own");
        for (var at : whole.keySet()) { assertEquals(whole, lay(board(), at), "From " + at); }
    }

    @Test
    void theStripTakesTheLongestStraightRun() {
        var plan = lay(board(), MIDDLE);
        plan.forEach((at, roof) -> {
            assertEquals(0, roof.way(), "The deck of every hex lies along the run");
            assertEquals(at.getX() == 2 ? 2 : 0, count(roof, "strip"), "Strips at " + at);
            assertTrue(roof.fittings().stream().filter(f -> f.name().startsWith("strip")).allMatch(f -> f.turn() % 3 == 0));
        });
        assertEquals(10, plan.values().stream().mapToLong(roof -> count(roof, "court")).sum(), "One on either side of each joint");
        // It stops at the taller neighbour and between the two unlinked sides of the other end.
        assertEquals(1, count(plan.get(new Coords(2, 6)), "strip-0-edge"));
        assertEquals(1, count(plan.get(new Coords(2, 1)), "strip-0-edge"), "A wing with one link has a straight front");
    }

    @Test
    void aFallenHexChangesNothingBesideIt() {
        // It falls as it is hit, while its neighbours stand as they were built, first without a trace on its tile (VulkanFallClock).
        for (var plan : List.of(STRIP, FIELDS)) {
            for (var fresh : List.<Supplier<Board>>of(RoofPlanTest::board, RoofPlanTest::block)) {
                var before = lay(plan, fresh.get(), MIDDLE);
                var board = fresh.get();
                var scene = scene(board);
                var tiles = new ArrayList<>(scene.tiles());
                tiles.replaceAll(tile -> !tile.coords().equals(MIDDLE) ? tile : tile.withStanding(tile.features().stream()
                      .filter(feature -> feature.kind() != BoardScene.FeatureKind.BUILDING).toList()));
                assertEquals(before, lay(plan, scene.withTerrain(tiles, scene.ground()), new Coords(2, 4)));
                board.collapseBuilding(MIDDLE);
                assertEquals(before, lay(plan, board, new Coords(2, 4)));
            }
        }
    }

    @Test
    void anObjectPlacedByHandKeepsTheRoofToItself() {
        for (var placement : List.of(BoardDecoration.Placement.on("building", 0), BoardDecoration.Placement.ground())) {
            var board = board();
            decorate(board, MIDDLE, placement);
            var plan = lay(board, new Coords(2, 1));
            if (placement.receiver().terrain().equals("ground")) {
                assertEquals(lay(board(), MIDDLE), plan, "What stands beside the building changes nothing");
                continue;
            }
            assertEquals(List.of(), plan.get(MIDDLE).fittings());
            for (int y : new int[] { 2, 4 }) {
                var beside = plan.get(new Coords(2, y));
                assertEquals(2, count(beside, "strip"));
                assertEquals(1, count(beside, "strip-0-edge"), "The strip ends at the object and goes on beyond it");
            }
            board.collapseBuilding(MIDDLE);
            assertEquals(plan, lay(board, new Coords(2, 1)), "Its fall gives the roof to no one else");
        }
    }

    @Test
    void aLargeRoofLiesInPatchesBesideItsStrip() {
        var plan = lay(FIELDS, block(), MIDDLE);
        for (var at : plan.keySet()) { assertEquals(plan, lay(FIELDS, block(), at), "From " + at); }
        int bare = 0;
        for (var at : plan.keySet()) {
            var roof = plan.get(at);
            var halves = roof.fittings().stream().map(RoofPlan.Fitting::name).filter(name -> name.matches("(strip|field)-.*"))
                  .map(name -> name.split("-")).toList();
            if (halves.isEmpty()) {
                bare++;
                assertTrue(roof.fittings().stream().allMatch(f -> f.name().startsWith("wall")), "Bare deck at " + at);
                continue;
            }
            assertEquals(2, halves.size(), "Both halves of " + at);
            assertTrue(halves.stream().allMatch(half -> half[0].equals(halves.getFirst()[0]) && half[1].equals(halves.getFirst()[1])),
                  "One strip or field at " + at);
            // What stands on a field stands between its patch's two rows, on one side of the hex.
            var sides = roof.fittings().stream().filter(f -> f.name().startsWith("field")).flatMap(f -> {
                var ends = f.name().split("-");
                return Stream.of(ends[3].equals("wide") ? f.turn() + 1 : -1, ends[5].equals("wide") ? f.turn() + 5 : -1);
            }).filter(side -> side >= 0).map(side -> side % 6 / 3).distinct().toList();
            assertTrue(sides.size() < 2, "Both sides equipped at " + at + ": " + roof);
            // Each half that ends at a line has its own piece before it.
            assertEquals(halves.stream().filter(half -> half[2].equals("cut")).count(), count(roof, "court") + count(roof, "joint"), "At " + at);
        }
        assertTrue(bare >= 7 && bare <= 14, "About a third lies bare: " + bare);
    }

    @Test
    void eachArmOfABentBuildingLiesItsOwnWay() {
        // Two rows of seven hexes, and from their end two of six another way.
        List<Coords> building = new ArrayList<>();
        for (int x = 0; x < 2; x++) { for (int y = 1; y < 8; y++) { building.add(new Coords(x, y)); } }
        for (int y = 6; y < 8; y++) { for (var at = new Coords(2, y); at.getX() < 7; at = at.translated(1)) { building.add(at); } }
        var plan = lay(FIELDS, board(building, null), building.getFirst());
        for (var at : building) { assertEquals(plan, lay(FIELDS, board(building, null), at), "From " + at); }
        assertEquals(0, plan.get(new Coords(0, 1)).way());
        assertEquals(1, plan.get(new Coords(6, 4)).way());
        for (int way = 0; way < 2; way++) {
            int lies = way;
            assertTrue(plan.values().stream().filter(roof -> roof.way() == lies && count(roof, "strip") == 2).count() >= 5, "A strip along arm " + way);
        }
    }

    @Test
    void aRoofFullOfObjectsHasNoEquipment() {
        var board = board();
        for (int y = 1; y < 7; y++) { decorate(board, new Coords(2, y), BoardDecoration.Placement.on("building", 0)); }
        for (var at : List.of(new Coords(3, 3), new Coords(4, 4))) { decorate(board, at, BoardDecoration.Placement.on("building", 0)); }
        for (var roof : lay(FIELDS, board, MIDDLE).values()) { assertEquals(List.of(), roof.fittings()); }
    }

    @Test
    void aBuildingLiesAlongItsLongestWall() {
        for (int direction = 0; direction < 3; direction++) {
            List<Coords> building = new ArrayList<>(List.of(direction == 1 ? new Coords(0, 5) : new Coords(0, 2)));
            while (building.size() < 5) { building.add(building.getLast().translated(direction == 0 ? 3 : direction)); }
            for (var at : List.copyOf(building)) { building.add(at.translated(direction == 0 ? 2 : 3)); }
            var plan = lay(FIELDS, board(building, null), building.getFirst());
            assertEquals(building.size(), plan.size());
            for (var roof : plan.values()) { assertEquals(direction, roof.way()); }
        }
    }

    @Test
    void buildingsAsLongAsWideDoNotAllLieOneWay() {
        Set<Integer> ways = new HashSet<>();
        for (int x = 0; x < 6; x++) {
            for (int y = 1; y < 7; y++) {
                var first = new Coords(x, y);
                ways.add(lay(FIELDS, board(List.of(first, first.translated(3), first.translated(2)), null), first).get(first).way());
            }
        }
        assertEquals(Set.of(0, 1, 2), ways);
    }

    @Test
    void theShippedPlansHaveAPieceForEveryEnd() {
        for (String weight : List.of("medium", "heavy", "hard", "castle-brian")) {
            var layouts = GpuBuilding.kit("buildings/standard/building-" + weight).plan().layouts();
            for (String name : ends()) { assertTrue(layouts.containsKey(name) || name.contains("-1-"), weight + " lacks " + name); }
            for (String piece : List.of("court-0", "joint-0", "bay-0", "wall-0", "alone-0")) { assertTrue(layouts.containsKey(piece), weight + " lacks " + piece); }
        }
    }
}
