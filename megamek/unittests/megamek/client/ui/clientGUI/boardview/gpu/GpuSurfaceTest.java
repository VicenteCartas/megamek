/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import megamek.client.ui.Messages;
import megamek.client.ui.clientGUI.boardview.BoardHexText;
import megamek.common.board.Board;
import megamek.common.board.BuildingVolumes;
import megamek.common.board.Coords;
import megamek.common.board.HexTile;
import megamek.common.board.SurfaceDemo;
import megamek.common.loaders.MapSettings;
import megamek.common.units.Terrain;
import megamek.common.units.Terrains;
import megamek.common.util.BoardUtilities;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Vector3;
import org.megamek.render.vulkan.VulkanIndexedBatch;

/** The 3D board's view of an authored building with a walkable surface ({@link SurfaceDemo}). */
class GpuSurfaceTest {
    private static final Coords ANCHOR = new Coords(8, 8), TOWER = SurfaceDemo.tower(ANCHOR);
    private static final Coords NORTH = SurfaceDemo.deck(ANCHOR).get(1), EAST = SurfaceDemo.deck(ANCHOR).get(3);

    /** The shares of the model: one of the building in each of its hexes, one of the surface in each of that one's. */
    private record Shares(Map<Coords, GpuAuthoredBuilding.Prepared> building, Map<Coords, GpuAuthoredBuilding.Prepared> deck) {
        static Shares of(BoardScene scene) {
            var result = new Shares(new HashMap<>(), new HashMap<>());
            GpuAuthoredBuilding.prepare(scene, scene.tiles()).forEach((layout, share) ->
                  assertNull((layout.surface() > 0 ? result.deck : result.building).put(layout.cell(), share), "One share each"));
            return result;
        }

        Function<Coords, BoardBridge.Shape> bridges() { return at -> deck.containsKey(at) ? deck.get(at).shape() : null; }
    }

    private static double area(GpuAuthoredBuilding.Prepared share) {
        double area = 0;
        for (var part : AuthoredBoardClipTest.mesh(share.levels().getFirst()).parts.values()) {
            for (int i = 0; i < part.size; i += 3 * RigidGlb.STRIDE) {
                Vector3 a = point(part.items, i), b = point(part.items, i + RigidGlb.STRIDE), c = point(part.items, i + 2 * RigidGlb.STRIDE);
                area += b.sub(a).crs(c.sub(a)).len() / 2;
            }
        }
        return area;
    }

    private static float edge(GpuAuthoredBuilding.Prepared share, boolean top) {
        float result = top ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY;
        for (var part : AuthoredBoardClipTest.mesh(share.levels().getFirst()).parts.values()) {
            for (int i = 0; i < part.size; i += RigidGlb.STRIDE) {
                result = top ? Math.max(result, part.items[i + 2]) : Math.min(result, part.items[i + 2]);
            }
        }
        return result / HexTile.LEVEL_HEIGHT;
    }

    /** How far the share of a hex reaches past the edge to the hex beside it. */
    private static float over(GpuAuthoredBuilding.Prepared share, Coords hex, Coords beside) {
        float x = HexTile.centerX(beside, HexTile.MODEL_WIDTH) - HexTile.centerX(hex, HexTile.MODEL_WIDTH);
        float y = HexTile.centerY(beside, HexTile.HEIGHT) - HexTile.centerY(hex, HexTile.HEIGHT), length = (float) Math.hypot(x, y), result = 0;
        for (var part : AuthoredBoardClipTest.mesh(share.levels().getFirst()).parts.values()) {
            for (int i = 0; i < part.size; i += RigidGlb.STRIDE) {
                result = Math.max(result, (part.items[i] * x + part.items[i + 1] * y) / length - length / 2);
            }
        }
        return result;
    }

    private static Vector3 point(float[] vertices, int at) { return new Vector3(vertices[at], vertices[at + 1], vertices[at + 2]); }

    @Test void theModelDrawsTheSurfaceOnceAndNoBridgeOfOurs() throws Exception {
        var scene = BoardScenes.scene(SurfaceDemo.board(18, 18, 3, ANCHOR));
        var shares = Shares.of(scene);
        assertEquals(Set.of(ANCHOR, TOWER), shares.building.keySet()); assertEquals(Set.copyOf(SurfaceDemo.deck(ANCHOR)), shares.deck.keySet());
        for (var tile : scene.tiles()) {
            assertTrue(tile.features().stream().noneMatch(feature -> "bridge".equals(feature.asset())), tile.coords() + " draws a bridge");
            assertEquals(SurfaceDemo.deckHeights(ANCHOR).getOrDefault(tile.coords(), 0), tile.cover().surface());
        }
        for (Coords at : SurfaceDemo.deck(ANCHOR)) {
            var shape = shares.deck.get(at).shape();
            float x = BoardGeometry.centerX(at), y = BoardGeometry.centerY(at);
            float level = 3 + SurfaceDemo.deckHeights(ANCHOR).get(at);
            assertEquals(level, BoardBridge.top(shape, x, y) / BoardGeometry.level(), 1, "The drawn surface is near its level at " + at);
        }
        shares.building.values().forEach(share -> assertNull(share.shape()));
        // Open ground stays open beneath the overhang; only the building's own hexes have its floor.
        assertFalse(scene.tile(EAST).building()); assertTrue(scene.tile(ANCHOR).building());
    }

    @Test void theTacticalViewShowsTheSurfaceInsteadOfTheRoofBeneathIt() throws Exception {
        Board board = SurfaceDemo.board(18, 18, 0, ANCHOR);
        board.getHex(EAST).addTerrain(new Terrain(Terrains.WOODS, 1));
        for (boolean stands : new boolean[] { true, false }) {
            var scene = BoardScenes.scene(board); var base = scene.tile(ANCHOR);
            var labels = BoardHexLabels.labels(base, true, false, false).stream().map(BoardHexText::text).toList();
            assertEquals(stands ? 0 : BoardHexGrid.BUILDING + base.cover().structure() - 1, BoardHexGrid.fill(base));
            assertEquals(stands, labels.contains(Messages.getString("BoardView1.HEIGHT") + " " + SurfaceDemo.deckHeights(ANCHOR).get(ANCHOR)),
                  labels.toString());
            assertEquals(!stands, labels.contains(Messages.getString("BoardView1.tacticalCfHeight", base.cover().cf(), base.cover().height())),
                  labels.toString());
            assertEquals(stands ? 0 : BoardHexGrid.WOODS, BoardHexGrid.fill(scene.tile(EAST)));
            for (Coords at : SurfaceDemo.deck(ANCHOR)) {
                if (stands) { board.collapseBuilding(board.getBridgeAt(at), at); }
            }
        }
    }

    @Test void theTacticalViewOpensTheSurfaceOnlyOverAUnitInItsHex() throws Exception {
        var scene = BoardScenes.scene(SurfaceDemo.board(18, 18, 3, ANCHOR));
        var picking = new VulkanScene.Picking(scene, Map.of(), Map.of(), List.of(), 0, null);
        Coords beside = EAST.translated(2);
        assertFalse(SurfaceDemo.deck(ANCHOR).contains(beside));
        assertTrue(opens(picking, EAST, 3), "Beneath the surface");
        assertFalse(opens(picking, EAST, 3 + SurfaceDemo.deckHeights(ANCHOR).get(EAST)), "On it");
        assertFalse(opens(picking, beside, 3), "Beside it, with an arm beneath it");
    }

    /** Whether a unit wider than its hex, with its feet at a level in the middle of {@code at}, opens the share of the east hex. */
    private static boolean opens(VulkanScene.Picking picking, Coords at, int level) {
        var cutaways = new VulkanCutaways();
        cutaways.include(picking.scene().tile(EAST), box(EAST, 3, 12, .5f));
        return cutaways.apply(null, mock(VulkanIndexedBatch.class), picking, List.of(box(at, level, level + 2, .6f)));
    }

    private static BoundingBox box(Coords at, int bottom, int top, float reach) {
        float x = BoardGeometry.centerX(at), y = BoardGeometry.centerY(at), r = reach * BoardGeometry.width();
        return new BoundingBox(new Vector3(x - r, y - r, bottom * BoardGeometry.level()), new Vector3(x + r, y + r, top * BoardGeometry.level()));
    }

    /** Four map sheets with a placement of the model each draw what the whole map draws, no part twice, also after a fall. */
    @Test void joinedSheetsDrawEveryHexOnce() throws Exception {
        Coords anchor = new Coords(14, 17);
        Board whole = SurfaceDemo.place(Board.createEmptyBoard(32, 34), anchor).board();
        Board[] parts = new Board[4];
        for (int i = 0; i < 4; i++) { parts[i] = BoardUtilities.resize(whole, -17 * (i / 2), -16 * (1 - i % 2), -17 * (1 - i / 2), -16 * (i % 2)); }
        Board joined = BoardUtilities.combine(16, 17, 2, 2, parts, MapSettings.MEDIUM_GROUND, 1);
        assertTrue(BuildingVolumes.referenceIds(joined, joined::getHex).size() > 1, "Several placements");
        Board one = SurfaceDemo.playable(whole), other = SurfaceDemo.playable(joined);
        assertEquals(1, BuildingVolumes.referenceIds(other, other::getHex).size(), "One on the finished map");
        // The last deck hex is the only one of its sheet: with it, that sheet's part is gone.
        for (Coords fallen : new Coords[] { null, SurfaceDemo.deck(anchor).get(3) }) {
            if (fallen != null) { for (Board board : List.of(one, other)) { board.collapseBuilding(board.getBridgeAt(fallen), fallen); } }
            var expected = Shares.of(BoardScenes.scene(one)); var shares = Shares.of(BoardScenes.scene(other));
            same(expected.building, shares.building);
            same(expected.deck, shares.deck);
        }
    }

    private static void same(Map<Coords, GpuAuthoredBuilding.Prepared> expected, Map<Coords, GpuAuthoredBuilding.Prepared> shares) {
        assertEquals(expected.keySet(), shares.keySet());
        expected.forEach((at, share) -> {
            assertEquals(area(share), area(shares.get(at)), .01 * area(share), at.toString());
            assertEquals(edge(share, true), edge(shares.get(at), true), .01f); assertEquals(edge(share, false), edge(shares.get(at), false), .01f);
        });
    }

    @Test void aCollapsedSurfaceOrBuildingTakesItsPartOfTheModel() throws Exception {
        for (boolean surface : new boolean[] { true, false }) {
            Board board = SurfaceDemo.board(18, 18, 0, ANCHOR);
            var before = Shares.of(BoardScenes.scene(board));
            assertEquals(2, edge(before.building.get(ANCHOR), true), .01f, "The base up to its roof");
            assertEquals(2, edge(before.deck.get(ANCHOR), false), .1f, "The deck with its mast from there");
            board.collapseBuilding(surface ? board.getBridgeAt(ANCHOR) : board.getBuildingAt(ANCHOR), ANCHOR);
            var scene = BoardScenes.scene(board); var after = Shares.of(scene);
            assertEquals(surface ? -5 : 5, scene.tile(ANCHOR).cover().surface()); assertEquals(!surface, scene.tile(ANCHOR).cover().collapsed());
            assertNull((surface ? after.deck : after.building).get(ANCHOR));
            (surface ? before.deck : before.building).remove(ANCHOR);
            same(before.building, after.building);
            same(before.deck, after.deck);
        }
    }

    /** What leans over another hex goes with the hex that it stands in. */
    @Test void aMastFallsWithItsFoot() throws Exception {
        for (Coords fallen : List.of(NORTH, EAST)) {
            Board board = SurfaceDemo.board(18, 18, 0, ANCHOR);
            var deck = SurfaceDemo.deckHeights(ANCHOR);
            var before = Shares.of(BoardScenes.scene(board)).deck;
            assertTrue(edge(before.get(NORTH), true) > deck.get(NORTH) + 1, "The boom");
            assertTrue(over(before.get(NORTH), NORTH, EAST) > 10, "It leans over the hex beside its own");
            board.collapseBuilding(board.getBridgeAt(fallen), fallen);
            before.remove(fallen);
            same(before, Shares.of(BoardScenes.scene(board)).deck);
        }
    }

    @Test void unitsStandOnTheDrawnSurfaceAndBeneathItOnTheGround() throws Exception {
        var scene = BoardScenes.scene(SurfaceDemo.board(18, 18, 3, ANCHOR)); var bridges = Shares.of(scene).bridges();
        for (Coords at : SurfaceDemo.deck(ANCHOR)) {
            var tile = scene.tile(at);
            int deck = 3 + SurfaceDemo.deckHeights(ANCHOR).get(at);
            // Standing, and on the way to the next hex, which runs straight from level to level.
            for (Coords next : SurfaceDemo.deck(ANCHOR)) {
                if (at.distance(next) > 1) { continue; }
                for (float way : new float[] { 0, .2f, .4f }) {
                    var feet = BoardGeometry.center(at, deck).lerp(BoardGeometry.center(next, 3 + SurfaceDemo.deckHeights(ANCHOR).get(next)), way);
                    float top = BoardBridge.top(bridges.apply(at), feet.x, feet.y);
                    feet.z += UnitPlacement.ground(scene, tile, tile, feet, false, bridges);
                    assertEquals(top, feet.z, .01f, "Feet on the slope at " + at + ", " + way + " of the way to " + next);
                }
            }
            for (int floor : at.equals(ANCHOR) ? List.of(3, 4, 5) : List.of(3)) {
                var beneath = new Vector3(BoardGeometry.centerX(at), BoardGeometry.centerY(at), floor * BoardGeometry.level());
                assertEquals(0, BoardBridge.surfaceLift(tile, beneath, false, bridges), .001f, at + " floor " + floor);
            }
            // A VTOL well above it and one beneath it keep their heights.
            for (int height : new int[] { deck + 2, 4 }) {
                var flying = new Vector3(BoardGeometry.centerX(at), BoardGeometry.centerY(at), height * BoardGeometry.level());
                assertEquals(0, BoardBridge.surfaceLift(tile, flying, true, bridges), .001f, at + " flying at " + height);
            }
        }
    }

    @Test void thePointerTellsTheSurfaceFromWhatIsBeneathIt() throws Exception {
        var scene = BoardScenes.scene(SurfaceDemo.board(18, 18, 3, ANCHOR)); var shares = Shares.of(scene);
        for (Coords at : SurfaceDemo.deck(ANCHOR)) {
            int deck = 3 + SurfaceDemo.deckHeights(ANCHOR).get(at);
            for (Vector3 hit : shares.deck.get(at).deck()) {
                assertEquals(deck, GpuLosResult.pointedLevel(BoardBridge.pointedZ(scene.tile(at), hit.z * BoardGeometry.hexScale())),
                      "All of the slope is the surface's level at " + at);
            }
            assertEquals(3, GpuLosResult.pointedLevel(BoardBridge.pointedZ(scene.tile(at), 3 * BoardGeometry.level())));
        }
        assertEquals(5, GpuLosResult.pointedLevel(BoardBridge.pointedZ(scene.tile(ANCHOR), 5 * BoardGeometry.level())), "The roof");
    }
}
