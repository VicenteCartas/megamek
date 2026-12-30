/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import megamek.common.Hex;
import org.junit.jupiter.api.Test;

class BuildingSurfacesTest {
    private static final Coords ANCHOR = new Coords(8, 8);

    @Test void aSurfaceIsReadApartFromTheVolumesAndNeverDrawn() {
        var definition = BuildingVolumes.of(SurfaceDemo.ASSET);
        assertTrue(definition.present());
        assertEquals(2, definition.solids().size());
        assertEquals(1, definition.surfaces().size());
        for (String helper : List.of("building_volumes", "building_volume-base", "building_surface-deck",
              "building_deck-mast", "building_mast-boom")) {
            assertTrue(BuildingVolumes.helper(helper), helper);
        }
        assertFalse(BuildingVolumes.helper("debug-surface-lod0-shell"));
        assertTrue(BuildingVolumes.of("buildings/debug/debug-authored").surfaces().isEmpty());
        // A surface is no roof: nothing beneath it is a building.
        assertEquals(Map.of(ANCHOR, 2, SurfaceDemo.tower(ANCHOR), 4), covers(object(0, false, 1, 1), 0).entrySet().stream()
              .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().height())));
    }

    /** The volumes round what goes with the surface: the boom's with its foot, then the deck's and its mast's. */
    @Test void whatGoesWithASurfaceTurnsWithTheModel() {
        for (var object : List.of(object(0, false, 1, 1), object(120, true, 1, 1))) {
            var carried = BuildingVolumes.carried(ANCHOR, object, 0);
            assertEquals(3, carried.size());
            var boom = carried.getFirst();
            assertTrue(carried.stream().skip(1).allMatch(volume -> volume.foot() == null));
            Coords foot = object.mirror() ? ANCHOR.translated(3) : ANCHOR.translated(1);
            var at = new java.awt.geom.Point2D.Double(boom.foot().x(), boom.foot().y());
            assertTrue(BuildingVolumes.hex(foot).contains(at), at + " in " + foot);
            assertTrue(boom.contains(at.x, at.y, boom.foot().z() + 1));
            assertFalse(boom.contains(at.x, at.y, boom.foot().z() + 60));
            assertTrue(carried.stream().skip(1).noneMatch(volume -> volume.contains(at.x, at.y, boom.foot().z() + 10)), "Over the deck");
            var top = BuildingVolumes.sheet(BuildingVolumes.surfaces(ANCHOR, object, 0), ANCHOR).triangles().getFirst();
            assertTrue(carried.get(1).contains((top.a().x() + top.b().x() + top.c().x()) / 3, (top.a().y() + top.b().y() + top.c().y()) / 3,
                  (top.a().z() + top.b().z() + top.c().z()) / 3 - 1), "Just under the deck's top");
        }
    }

    @Test void aHexTakesTheSurfacesMeanHeightWhenHalfOfItIsCovered() {
        assertEquals(SurfaceDemo.deckHeights(ANCHOR), decks(object(0, false, 1, 1), 0));
        // The heights are over each hex's own ground; the placement stands on its anchor's.
        assertEquals(SurfaceDemo.deckHeights(ANCHOR), decks(object(0, false, 1, 1), 3));
        var object = object(0, false, 1, 1);
        var east = SurfaceDemo.deck(ANCHOR).get(3);
        var uneven = new HashMap<>(SurfaceDemo.deckHeights(ANCHOR)); uneven.put(east, 11);
        assertEquals(uneven, BuildingVolumes.decks(ANCHOR, object, Map.of(), at -> new Hex(at.equals(east) ? -3 : 0)));
    }

    @Test void turnsMirrorsAndScalesCarryTheSurfaceAlong() {
        for (boolean mirror : new boolean[] { false, true }) {
            for (int side = 0; side < 6; side++) {
                int turn = side;
                // A rotation is counterclockwise; the deck's hexes lie to directions 1 and 2, or 5 and 4 when mirrored.
                var expected = new HashMap<Coords, Integer>();
                Coords a = ANCHOR.translated(Math.floorMod((mirror ? 5 : 1) - turn, 6)), b = ANCHOR.translated(Math.floorMod((mirror ? 4 : 2) - turn, 6));
                expected.put(ANCHOR, 5); expected.put(a, 7); expected.put(b, 7);
                expected.put(a.translated(ANCHOR.direction(b)), 8);
                assertEquals(expected, decks(object(60 * turn, mirror, 1, 1), 0), "side " + turn + (mirror ? " mirrored" : ""));
            }
        }
        assertEquals(List.of(10, 13, 13, 16), decks(object(0, false, 1, 2), 0).values().stream().sorted().toList(), "Twice as high");
        assertTrue(decks(object(0, false, 2, 1), 0).size() > 10, "Twice as large in every direction");
        assertTrue(decks(object(0, false, .5, 1), 0).size() < 3);
    }

    @Test void aSurfaceNoHigherThanTheRoofOfItsHexIsLeftOut() {
        var object = object(0, false, 1, 1);
        for (int roof : new int[] { 4, 5, 6 }) {
            var decks = BuildingVolumes.decks(ANCHOR, object, Map.of(ANCHOR, new BuildingVolumes.Cover(roof, 1)), at -> new Hex(0));
            assertEquals(roof < 5, decks.containsKey(ANCHOR), "roof " + roof);
            assertEquals(roof < 5 ? 4 : 3, decks.size());
        }
        assertTrue(BuildingVolumes.decks(ANCHOR, object, Map.of(), at -> at.equals(ANCHOR) ? new Hex(0) : new Hex(9)).keySet().stream()
              .allMatch(ANCHOR::equals), "Ground above the surface has none");
    }

    @Test void theHigherOfTwoSurfacesCoversAHexAndHalfAHexIsEnough() {
        double x = HexTile.centerX(ANCHOR, HexTile.MODEL_WIDTH), y = HexTile.centerY(ANCHOR, HexTile.HEIGHT);
        var low = sheet(x - 60, x + 60, y, 40, 50); var high = sheet(x - 60, x + .01, y, 80, 80);
        assertEquals(80, BuildingVolumes.sheet(List.of(low, high), ANCHOR).height(), 1e-6);
        assertEquals(45, BuildingVolumes.sheet(List.of(low, sheet(x - 60, x - 1, y, 80, 80)), ANCHOR).height(), 1e-6);
        assertNull(BuildingVolumes.sheet(List.of(sheet(x - 60, x - 1, y, 80, 80), sheet(x, x + 1, y, 80, 80)), ANCHOR));
    }

    /** A sheet 200 deep whose height runs from {@code a} at {@code west} to {@code b} at {@code east}. */
    private static BuildingVolumes.Solid sheet(double west, double east, double y, double a, double b) {
        var p = List.of(new BuildingVolumes.Point(west, y - 100, a), new BuildingVolumes.Point(east, y - 100, b),
              new BuildingVolumes.Point(east, y + 100, b), new BuildingVolumes.Point(west, y + 100, a));
        return new BuildingVolumes.Solid("", IntStream.of(1, 2).mapToObj(i -> new BuildingVolumes.Triangle(p.get(0), p.get(i), p.get(i + 1))).toList());
    }

    private static Map<Coords, BuildingVolumes.Cover> covers(BoardDecoration object, int level) {
        return BuildingVolumes.covers(ANCHOR, object, 17, 17, at -> new Hex(level));
    }

    private static Map<Coords, Integer> decks(BoardDecoration object, int level) {
        return BuildingVolumes.decks(ANCHOR, object, covers(object, level), at -> new Hex(level));
    }

    private static BoardDecoration object(double rotation, boolean mirror, double scale, double height) {
        return new BoardDecoration("demo", "prop", SurfaceDemo.ASSET, null, 0, 0, rotation, mirror, scale,
              BoardDecoration.Placement.surface("ground", "top", 0), 0, false, 0, 0, null, false, 0, new BoardDecoration.Stretch(1, 1, height));
    }
}
