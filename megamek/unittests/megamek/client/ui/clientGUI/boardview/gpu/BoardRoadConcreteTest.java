/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.geom.Line2D;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import megamek.common.board.ConcreteFit;
import megamek.common.board.Coords;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.megamek.render.math.Vector3;

class BoardRoadConcreteTest {
    private static BoardScene scene() {
        return BoardScenes.scene(new File(
              "data/boards/unofficial/SimonLandmine/32x34/32x34 DesertCity1 NE.board"));
    }

    @ParameterizedTest
    @EnumSource(TerrainLod.class)
    void desertCityRoadsStayPaintedAcrossTheirMovedBorders(TerrainLod lod) {
        var scene = scene();
        var at = new Coords(23, 2);
        var center = BoardGeometry.center(at, 0);
        var roads = List.of(road(scene, at.translated(0), lod), road(scene, at, lod),
              road(scene, at.translated(3), lod));
        float scale = BoardGeometry.hexScale();
        for (int direction : new int[] { 0, 3 }) {
            float borderY = (center.y + BoardGeometry.centerY(at.translated(direction))) / 2;
            for (float across = -6; across <= 6; across += 1.5f) {
                for (float along = -8; along <= 8; along += .5f) {
                    float x = center.x + across * scale, y = borderY + along * scale;
                    assertTrue(roads.stream().anyMatch(road -> road.covers(x, y)),
                          lod + " road gap at 2403 direction " + direction + ": " + x + ", " + y);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(TerrainLod.class)
    void desertCityRoadMeetsTheFullWidthOfTheDiagonalConcreteEdge(TerrainLod lod) {
        var scene = scene();
        var at = new Coords(24, 9);
        var center = BoardGeometry.center(at, 0);
        var road = road(scene, at, lod);
        var concrete = new BoardSurface(scene, scene.tile(at.translated(3)), lod);
        assertEquals(BoardScene.Surface.CONCRETE, concrete.tile.surface());
        float scale = BoardGeometry.hexScale();
        for (float across = -6; across <= 6; across += 1.5f) {
            for (float along = 24; along <= 60; along += .5f) {
                float x = center.x + across * scale, y = center.y - along * scale;
                boolean paved = Float.isFinite(BoardSurface.sampleHeight(concrete.groundFaces(), x, y, Float.NaN));
                assertTrue(paved || road.covers(x, y), lod + " road must reach concrete at 2511: " + x + ", " + y);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5 })
    void roadsReachFittedConcreteFromEveryDirection(int direction) {
        var at = BoardScenes.CENTER;
        var receiver = at.translated(direction);
        var paving = new HashSet<Coords>();
        for (int i = -2; i <= 2; i++) {
            paving.add(receiver.translated((direction + (i < 0 ? 4 : 1)) % 6, Math.abs(i)));
        }
        var scene = BoardScenes.scene(c -> BoardScenes.tile(c,
              c.equals(at) ? BoardRoad.Kind.PAVED : BoardRoad.Kind.NONE, c.equals(at) ? 1 << direction : 0, 0,
              paving.contains(c) ? BoardScene.Surface.CONCRETE : BoardScene.Surface.SAND));
        var concrete = new BoardSurface(scene, scene.tile(receiver));
        float scale = BoardGeometry.hexScale();
        assertTrue(BoardConcrete.of(scene).corners(receiver).stream()
              .anyMatch(shift -> Math.hypot(shift.x(), shift.y()) > scale), "Exercise a fitted concrete edge");
        assertMeetsConcrete(scene, at, direction, TerrainLod.FULL);
        assertTrue(BoardRoad.nearby(scene, concrete.tile).isEmpty(),
              "The fitted concrete edge must end the approaching asphalt, shoulder and centre line");
        assertFalse(BoardRoad.nearbyWays(scene, concrete.tile).isEmpty(),
              "Paint ownership must not remove the approaching carriageway from placement clearance");
    }

    /** Paving fitted to its building leaves the hex beside a road the corner that road's lane crosses. */
    @ParameterizedTest
    @EnumSource(TerrainLod.class)
    void aLaneOntoFittedPavingLeavesNoHoleInTheCornerItCrosses(TerrainLod lod) {
        var scene = BoardScenes.scene(new File(
              "data/boards/unofficial/SimonLandmine/32x34/32x34 Coastal A Swamp.board"));
        BoardRoadSlopeTest.assertClosed(scene, new Coords(12, 6), lod);
        BoardRoadSlopeTest.assertClosed(scene, new Coords(13, 6), lod);
    }

    private static void assertMeetsConcrete(BoardScene scene, Coords at, int direction, TerrainLod lod) {
        var receiver = at.translated(direction);
        var concrete = new ArrayList<BoardSurface>();
        for (int d = 0; d < 6; d++) {
            var next = scene.neighbor(scene.tile(at), d);
            if (next != null && next.surface() == BoardScene.Surface.CONCRETE
                  && next.elevation() == scene.tile(at).elevation()) {
                concrete.add(new BoardSurface(scene, next, lod));
            }
        }
        var road = road(scene, at, lod);
        var center = BoardGeometry.center(at, 0);
        var along = BoardGeometry.center(receiver, 0).sub(center).nor();
        var across = new Vector3(-along.y, along.x, 0);
        float scale = BoardGeometry.hexScale();
        for (float lateral = -BoardRoad.Kind.PAVED.halfWidth + 1.5f;
              lateral <= BoardRoad.Kind.PAVED.halfWidth - 1.5f; lateral += 1.5f) {
            boolean joined = false;
            for (float distance = 24; distance <= 65; distance += .5f) {
                var point = new Vector3(center).mulAdd(along, distance * scale).mulAdd(across, lateral * scale);
                if (concrete.stream().anyMatch(apron -> Float.isFinite(
                      BoardSurface.sampleHeight(apron.groundFaces(), point.x, point.y, Float.NaN)))) {
                    joined = true;
                    break;
                }
                assertTrue(road.covers(point.x, point.y),
                      at.getBoardNum() + " " + lod + " road gap before concrete, direction " + direction + ": " + point);
            }
            assertTrue(joined, "Every part of the carriageway must reach the concrete");
        }
    }

    @Test
    void militaryBaseConcreteApronsDoNotReceiveRoundedRoadCaps() throws Exception {
        var scene = BoardScenes.installedScene("buildingsnobasement/militarybase2.board");
        for (var at : List.of(new Coords(5, 6), new Coords(7, 15), new Coords(7, 16),
              new Coords(8, 15), new Coords(8, 16), new Coords(14, 8), new Coords(15, 8), new Coords(15, 9))) {
            var apron = scene.tile(at);
            assertEquals(BoardScene.Surface.CONCRETE, apron.surface(), at.getBoardNum());
            assertEquals(BoardRoad.Kind.NONE, apron.road(), at.getBoardNum());
            assertFalse(BoardRoad.nearbyWays(scene, apron).isEmpty(), "Road approach at " + at.getBoardNum());
            var paint = BoardRoad.nearby(scene, apron);
            int entrances = 0;
            for (int direction = 0; direction < 6; direction++) {
                var source = scene.neighbor(apron, direction);
                if (source == null || !BoardRoad.rendered(source) || source.elevation() != apron.elevation()
                      || (source.roadExits() & 1 << ((direction + 3) % 6)) == 0) { continue; }
                var owner = BoardRoad.of(scene, source).owner();
                assertFalse(paint.stream().anyMatch(road -> road.owner().equals(owner)),
                      "Concrete " + at.getBoardNum() + " must end the incoming road cap from "
                            + source.coords().getBoardNum());
                entrances++;
            }
            assertTrue(entrances > 0, "Exercise an actual entrance at " + at.getBoardNum());
        }
    }

    @Test
    void militaryBaseRoadsMeetConcreteAcrossTheirFullCarriageways() throws Exception {
        var scene = BoardScenes.installedScene("buildingsnobasement/militarybase2.board");
        for (var lod : TerrainLod.values()) {
            for (int direction : new int[] { 1, 2 }) { assertMeetsConcrete(scene, new Coords(6, 16), direction, lod); }
            for (int direction : new int[] { 4, 5 }) { assertMeetsConcrete(scene, new Coords(9, 15), direction, lod); }
        }
    }

    @Test
    void militaryBaseConcreteEntrancesHaveNoLinesAndRetainPaintFartherAlongTheRoad() throws Exception {
        var scene = BoardScenes.installedScene("buildingsnobasement/militarybase2.board");
        for (var at : List.of(new Coords(6, 16), new Coords(9, 15))) {
            var tile = scene.tile(at);
            var road = BoardRoad.of(scene, tile);
            assertTrue(road.stopApproaches(tile.roadExits()).isEmpty(),
                  "The open apron entrance is not a stopped road junction at " + at.getBoardNum());
            var paint = GpuRoads.patches(tile, road).stream().filter(patch -> patch.texture().equals(GpuRoads.MARKINGS))
                  .map(patch -> GpuRoads.mask(road, patch)).toList();
            var edges = new ArrayList<Vector3[]>();
            var concrete = BoardConcrete.of(scene);
            for (int direction = 0; direction < 6; direction++) {
                var next = scene.neighbor(tile, direction);
                if ((tile.roadExits() & 1 << direction) == 0 || next == null
                      || next.surface() != BoardScene.Surface.CONCRETE || next.road() != BoardRoad.Kind.NONE) { continue; }
                int edge = Math.floorMod(1 - direction, 6);
                edges.add(new Vector3[] { concrete.corner(at, edge), concrete.corner(at, edge + 1) });
            }
            assertEquals(2, edges.size(), "Both arms meet the same open apron at " + at.getBoardNum());
            int entrance = 0, retained = 0;
            float scale = BoardGeometry.hexScale();
            for (float x = -60; x <= 60; x++) {
                for (float y = -60; y <= 60; y++) {
                    if (!road.footprint(-2).contains(x, y)) { continue; }
                    float wx = BoardGeometry.centerX(at) + x * scale, wy = BoardGeometry.centerY(at) + y * scale;
                    double distance = edges.stream().mapToDouble(edge -> Line2D.ptSegDist(
                          edge[0].x, edge[0].y, edge[1].x, edge[1].y, wx, wy)).min().orElseThrow() / scale;
                    final float px = x, py = y;
                    float alpha = (float) paint.stream().mapToDouble(mask -> BoardScenes.maskAlpha(mask, px, py))
                          .max().orElse(0);
                    if (distance < 12) {
                        assertEquals(0, alpha, .001f, "No stop bar or divider beside the fitted apron: "
                              + at.getBoardNum() + " " + x + "," + y);
                        entrance++;
                    } else if (distance > 20 && alpha > .9f) { retained++; }
                }
            }
            assertTrue(entrance > 50, "Exercise the full mouth rather than a single paint gap");
            assertTrue(retained > 5, "Markings remain beyond the apron entrance");
        }
    }

    @Test
    void aRampMeetsABuildingOnSolidGround() throws Exception {
        // From a level below, the road at 1509 turns back up to the junction at 1508 and to the building at 1408.
        var scene = BoardScenes.installedScene("Map Pack City/City Districts/16x17 Business District.board");
        var at = new Coords(13, 7);
        var tile = scene.tile(at);
        float[] floor = BoardConcrete.pad(scene, tile);
        float scale = BoardGeometry.hexScale();
        assertEquals(tile.elevation(), BoardSurface.roadEdgeElevation(scene.neighbor(tile, 2), tile, 5));
        for (var lod : List.of(TerrainLod.FULL, TerrainLod.DISTANT)) {
            var ground = new ArrayList<BoardSurface.Face>();
            for (var near : at.allAtDistanceOrLess(1)) {
                ground.addAll(new BoardSurface(scene, scene.tile(near), lod).foundation());
            }
            int inside = 0;
            for (float dx = -60; dx <= 60; dx++) {
                for (float dy = -60; dy <= 60; dy++) {
                    float x = BoardGeometry.centerX(at) + dx * scale, y = BoardGeometry.centerY(at) + dy * scale;
                    if (BoardConcrete.signed(floor, x, y) > 0) { continue; }
                    // Its corner stands past the hex, between the ends of the two ramps.
                    assertEquals(BoardGeometry.groundZ(tile), BoardSurface.sampleHeight(ground, x, y, Float.NaN),
                          .05f * BoardGeometry.level(), () -> lod + " no ground under the building at " + x + "," + y);
                    inside++;
                }
            }
            assertTrue(inside > 1000, "Exercise the whole floor: " + inside);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { -2, -1, 1, 2 })
    void aRoadThroughABuildingRampsOutsideItsGround(int rise) {
        // Beyond the building the road runs on to the north, and to the south into another building, both off its level.
        var at = BoardScenes.CENTER;
        var other = at.translated(3);
        var structure = List.of(new BoardScene.Feature("building", 0, 0, 0, 1, 3, 0, BoardScene.FeatureKind.BUILDING));
        var scene = BoardScenes.scene(c -> {
            boolean road = c.equals(at) || c.equals(at.translated(0)) || c.equals(other);
            return BoardScenes.newTile(c, c.equals(at) ? 0 : rise, -1, false, road ? 9 : 0, BoardScene.Surface.CONCRETE,
                  c.equals(at) || c.equals(other) ? structure : List.of(), List.of(), BoardLiquid.NONE, null,
                  road ? BoardRoad.Kind.PAVED : BoardRoad.Kind.NONE);
        });
        for (var hex : List.of(at, other)) {
            var tile = scene.tile(hex);
            for (var surface : List.of(new BoardSurface(scene, tile), BoardSurface.columns(scene, tile, TerrainLod.FULL))) {
                for (var face : surface.groundFaces()) {
                    if (face.finish() != BoardSurface.Finish.TOP) { continue; }
                    for (var p : List.of(face.a(), face.b(), face.c())) {
                        assertEquals(BoardGeometry.groundZ(tile), p.z, .001f, "Level ground under " + hex.getBoardNum());
                    }
                }
            }
        }
        assertEquals(0, BoardSurface.roadEdgeElevation(scene.tile(at.translated(0)), scene.tile(at), 3),
              "The road beyond carries the whole ramp");
        // Natural ground has no cast wall to close a step across the road.
        var soil = BoardScenes.newTile(at, 0, -1, false, 9, BoardScene.Surface.GRASS, structure, List.of(), BoardLiquid.NONE,
              null, BoardRoad.Kind.PAVED);
        var beyond = BoardScenes.newTile(other, rise, -1, false, 9, BoardScene.Surface.GRASS, structure, List.of(),
              BoardLiquid.NONE, null, BoardRoad.Kind.PAVED);
        assertEquals(rise / 2f, BoardRoadGrade.edgeLevel(soil, beyond, 3), "Two buildings on natural ground share the ramp");
    }

    @Test
    void aRampFromNaturalGroundEndsAtTheBuildingsWall() throws Exception {
        // The road at 2121 climbs two levels to the building at 2021, whose straightened wall stood off their edge.
        var scene = BoardScenes.installedScene("unofficial/Derv_Maps/60x60 Sandhurst.board");
        var at = new Coords(19, 20);
        assertEquals(2, BoardSurface.roadEdgeElevation(scene.tile(20, 20), scene.tile(at), 4));
        var corners = BoardConcrete.of(scene).corners(at);
        for (int k : new int[] { 0, 1 }) { assertEquals(ConcreteFit.Shift.ZERO, corners.get(k), "Corner " + k); }
    }

    @Test
    void aReturnTurnToABuildingKeepsItsOtherRampClear() throws Exception {
        // The road at 1409 climbs to the building at 1410 by itself, and shares its ramp to 1510 with the road there.
        var scene = BoardScenes.installedScene("Map Pack City/City Districts/16x17 Shopping District.board");
        var next = scene.tile(new Coords(14, 9));
        var grade = BoardRoadGrade.of(scene, next, true);
        float limit = .02f * BoardGeometry.level();
        for (var face : new BoardSurface(scene, next).walls(scene, BoardGeometry.floor(scene))) {
            for (float t : new float[] { .1f, .3f, .5f, .7f, .9f }) {
                var p = new Vector3(face.a()).lerp(face.b(), t).lerp(face.c(), .1f);
                assertTrue(!grade.onCarriageway(p.x, p.y) || p.z <= grade.height(p.x, p.y) + limit,
                      () -> "A wall stands on the road at " + p);
            }
        }
    }

    @Test
    void anExplicitRoadOnConcreteRetainsItsOwnPaint() {
        var at = BoardScenes.CENTER;
        var scene = BoardScenes.scene(c -> BoardScenes.tile(c,
              c.equals(at) || c.equals(at.translated(0)) ? BoardRoad.Kind.PAVED : BoardRoad.Kind.NONE,
              c.equals(at) || c.equals(at.translated(0)) ? 9 : 0, 0,
              c.equals(at) ? BoardScene.Surface.CONCRETE : BoardScene.Surface.SAND));
        var roads = BoardRoad.nearby(scene, scene.tile(at));
        assertEquals(List.of(at, at.translated(0)), roads.stream().map(BoardRoad::coords).toList());
        assertFalse(GpuRoads.patches(scene.tile(at), roads.getFirst()).isEmpty());
        var approach = scene.tile(at.translated(0));
        var paint = GpuRoads.patches(approach, BoardRoad.of(scene, approach)).stream()
              .filter(patch -> patch.texture().equals(GpuRoads.MARKINGS)).toList();
        boolean marked = false;
        for (int y = -20; y >= -34; y--) {
            for (var patch : paint) { marked |= patch.shape().contains(0, y); }
        }
        assertTrue(marked, "A road continuing across concrete retains markings near the shared border");
    }

    /**
     * A fitted corner does not stand in the course of a way that does not run on this pavement (a road, a rail or a
     * bridge deck beside or below it): there it goes back on its hex, and its run stays as fitted. A way that runs on
     * the pavement moves with it. Checks the moved corners of {@code paved} against the ways beside it, each course
     * the widest its exits allow; returns how many it examined.
     */
    static int fittedCornersKeepOutOfWaysBeside(BoardScene scene, Coords paved) {
        var tile = scene.tile(paved);
        var beside = new ArrayList<BoardRoad>();
        for (int direction = 0; direction < 6; direction++) {
            var source = scene.neighbor(tile, direction);
            if (source == null || !BoardRoad.carriageway(source)) { continue; }
            boolean own = source.surface() == BoardScene.Surface.CONCRETE && !source.liquid().present()
                  && source.groundLevel() == tile.groundLevel();
            if (!own) { beside.add(BoardRoad.clearance(source.coords(), source.wayExits())); }
        }
        var concrete = BoardConcrete.of(scene);
        int examined = 0;
        for (int k = 0; k < 6 && !beside.isEmpty(); k++) {
            var shift = concrete.corners(paved).get(k);
            if (shift.x() == 0 && shift.y() == 0) { continue; }
            Vector3 fitted = concrete.corner(paved, k);
            assertTrue(BoardRoad.distance(beside, fitted.x, fitted.y) >= BoardRoad.SHOULDER,
                  "A fitted corner keeps out of the way beside its pavement: " + paved.getBoardNum() + " corner " + k);
            examined++;
        }
        return examined;
    }

    @Test
    void parkDistrictThroughRoadsAndRoundaboutsStayPaintedAcrossFittedConcrete() throws Exception {
        var scene = BoardScenes.installedScene("Map Pack City/City Districts/16x17 Park District.board");
        int examined = 0;
        for (var tile : scene.tiles()) {
            if (tile.surface() == BoardScene.Surface.CONCRETE && !tile.liquid().present()) {
                examined += fittedCornersKeepOutOfWaysBeside(scene, tile.coords());
            }
        }
        assertTrue(examined > 30, "Exercise fitted concrete corners beside roads: " + examined);
        record Crossing(Coords road, Coords concrete) { }
        for (var crossing : List.of(
              new Crossing(new Coords(13, 7), new Coords(14, 7)),
              new Crossing(new Coords(14, 6), new Coords(14, 5)),
              new Crossing(new Coords(14, 6), new Coords(14, 7)),
              new Crossing(new Coords(15, 7), new Coords(15, 6)))) {
            var source = scene.tile(crossing.road());
            var receiver = scene.tile(crossing.concrete());
            var course = BoardRoad.of(scene, source);
            assertEquals(BoardScene.Surface.CONCRETE, receiver.surface());
            assertTrue(BoardRoad.nearby(scene, receiver).stream().anyMatch(road -> road.owner().equals(course.owner())),
                  "Concrete must carry the adjacent through-route " + crossing);
            for (var lod : List.of(TerrainLod.FULL, TerrainLod.DISTANT)) {
                var surface = new BoardSurface(scene, receiver, lod);
                var painted = road(scene, crossing.road(), lod);
                var bounds = course.footprint(0).getBounds2D();
                float scale = BoardGeometry.hexScale();
                // Fitted concrete can move well outside its nominal hex; sample the actual road footprint. No fitted
                // corner stands in this road's course any more, so there may be no asphalt across fitted concrete to
                // sample.
                for (int x = (int) Math.floor(bounds.getMinX()); x <= Math.ceil(bounds.getMaxX()); x++) {
                    for (int y = (int) Math.floor(bounds.getMinY()); y <= Math.ceil(bounds.getMaxY()); y++) {
                        if (BoardScenes.maskAlpha(painted.mask(), x, y) < .99f) { continue; }
                        float px = BoardGeometry.centerX(crossing.road()) + x * scale;
                        float py = BoardGeometry.centerY(crossing.road()) + y * scale;
                        if (!Float.isFinite(BoardSurface.sampleHeight(surface.groundFaces(), px, py, Float.NaN))) { continue; }
                        assertTrue(painted.covers(px, py), "Concrete must not hide asphalt at "
                              + crossing + " " + lod + ": " + px + "," + py);
                    }
                }
            }
        }
    }

    private static Road road(BoardScene scene, Coords at, TerrainLod lod) {
        var tile = scene.tile(at);
        var road = BoardRoad.of(scene, tile);
        var asphalt = GpuRoads.patches(tile, road).stream()
              .filter(patch -> patch.texture().equals("roads/asphalt") && patch.lift() == GpuRoads.SURFACE_LIFT)
              .findFirst().orElseThrow();
        var triangles = new ArrayList<BoardTacticalGeometry.Triangle>();
        for (int direction = -1; direction < 6; direction++) {
            var receiver = direction < 0 ? tile : scene.neighbor(tile, direction);
            if (BoardRoad.nearby(scene, receiver).stream().anyMatch(source -> source.owner().equals(road.owner()))) {
                // The renderer supports widened/fitted approaches on adjoining dry terrain too.
                triangles.addAll(GpuRoads.drape(tile, new BoardSurface(scene, receiver, lod), asphalt));
            }
        }
        return new Road(at, GpuRoads.mask(road, asphalt), triangles);
    }

    private record Road(Coords at, GpuRoads.MaskData mask, List<BoardTacticalGeometry.Triangle> triangles) {
        boolean covers(float x, float y) {
            float scale = BoardGeometry.hexScale();
            if (BoardScenes.maskAlpha(mask, (x - BoardGeometry.centerX(at)) / scale,
                  (y - BoardGeometry.centerY(at)) / scale) < .99f) { return false; }
            // Use terrain's border tolerance: a float ray can reject both triangles of an exact shared edge.
            return triangles.stream().anyMatch(t -> Float.isFinite(new BoardSurface.Face(t.a(), t.b(), t.c(), BoardSurface.Finish.TOP)
                  .height(x, y)));
        }
    }
}
