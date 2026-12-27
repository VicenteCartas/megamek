/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import megamek.common.board.Coords;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.Ray;
import org.megamek.render.math.Vector3;

/** The free-form ground of the Realistic hill outline: the game's heights, a closed surface, picking and its reach. */
class BoardLandformTest {
    private static final Coords POOL = new Coords(5, 5), PAVING = new Coords(2, 6), MIDDLE = new Coords(4, 4);

    private static void with(BoardRelief.StepOutline outline, Runnable check) {
        var previous = BoardRelief.tuning();
        BoardRelief.tune(new BoardRelief.Tuning(previous.cliffsIntoWater(), previous.containmentWalls(), outline));
        try {
            check.run();
        } finally {
            BoardRelief.tune(previous);
        }
    }

    /** Steps of every height up to nine levels beside each other, with a pool, a paved hex and a road through them. */
    private static BoardScene country(BoardScene.Surface family) {
        int[] levels = { 0, 1, 0, 2, 3, 1, 6, 0, 9, 1, 4 };
        return BoardScenes.scene(c -> {
            if (c.equals(POOL)) { return BoardScenes.tile(c, family, 0, 1, 0); }
            if (c.equals(PAVING)) { return BoardScenes.tile(c, BoardScene.Surface.CONCRETE, 1, -1, 0); }
            if (c.getX() == 7) { return BoardScenes.tile(c, BoardRoad.Kind.PAVED, 9, c.getY() / 3, family); }
            return BoardScenes.tile(c, family, levels[(c.getX() * 5 + c.getY() * 3 + c.getX() * c.getY()) % levels.length], -1, 0);
        });
    }

    private static List<BoardScene.Surface> grounds() {
        return BoardScene.Surface.FAMILIES.stream().filter(family -> family != BoardScene.Surface.CONCRETE).toList();
    }

    private static Map<Coords, BoardSurface> surfaces(BoardScene scene, TerrainLod... levels) {
        Map<Coords, BoardSurface> surfaces = new HashMap<>();
        for (var tile : scene.tiles()) {
            int chunk = tile.coords().getX() / TerrainLod.CHUNK_SIZE + tile.coords().getY() / TerrainLod.CHUNK_SIZE;
            surfaces.put(tile.coords(), new BoardSurface(scene, tile, levels[chunk % levels.length]));
        }
        return surfaces;
    }

    /** The ground and the walls of a board, without the rocks and plants that stand on them. */
    private static List<BoardSurface.Face> ground(BoardScene scene, Map<Coords, BoardSurface> surfaces) {
        List<BoardSurface.Face> faces = new ArrayList<>();
        float floor = BoardGeometry.floor(scene);
        for (var surface : surfaces.values()) {
            faces.addAll(surface.faces);
            faces.addAll(surface.walls(scene, floor, surfaces));
        }
        faces.removeIf(face -> face.scatter() || face.finish() == BoardSurface.Finish.OUTCROP
              || face.finish() == BoardSurface.Finish.DRESSING);
        return faces;
    }

    @Test
    void everyHexStandsAtItsLevelWhereItsUnitsStand() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            for (var family : grounds()) {
                // Each ground at the next detail level: every one of both is seen without building all pairs.
                var detail = TerrainLod.values()[grounds().indexOf(family) % TerrainLod.values().length];
                surfaces(country(family), detail).forEach((coords, surface) -> {
                    if (coords.equals(POOL)) { return; }
                    assertEquals(surface.tile.elevation() * BoardGeometry.level(), BoardSurface.sampleHeight(surface.faces,
                          BoardGeometry.centerX(coords), BoardGeometry.centerY(coords), Float.NaN),
                          .05f * BoardRelief.metres(1), family + " " + detail + " at " + coords);
                });
            }
        });
    }

    @Test
    void theGroundIsClosedAtEveryDetailLevelAndWhereTwoOfThemMeet() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            TerrainLod[][] details = { { TerrainLod.FULL }, { TerrainLod.MEDIUM }, { TerrainLod.COARSE },
                  { TerrainLod.FULL, TerrainLod.DISTANT } };
            for (var family : grounds()) {
                var scene = country(family);
                var detail = details[grounds().indexOf(family) % details.length];
                var open = open(ground(scene, surfaces(scene, detail)), BoardGeometry.floor(scene));
                assertTrue(open.isEmpty(), family + " " + List.of(detail) + " stands open at " + open.stream().limit(6).toList());
            }
        });
    }

    /** The middles of the edges that no other face meets, within two centimetres. Only the board's floor may stay open. */
    private static List<Vector3> open(List<BoardSurface.Face> faces, float floor) {
        Map<List<Vector3>, Integer> uses = new HashMap<>();
        for (var face : faces) {
            Vector3[] points = { face.a(), face.b(), face.c() };
            for (int i = 0; i < 3; i++) {
                uses.merge(List.of(points[i], points[(i + 1) % 3]), 1, Integer::sum);
                uses.merge(List.of(points[(i + 1) % 3], points[i]), -1, Integer::sum);
            }
        }
        List<Vector3[]> single = new ArrayList<>();
        uses.forEach((edge, count) -> { if (count > 0) { single.add(edge.toArray(Vector3[]::new)); } });
        float m = BoardRelief.metres(1);
        Map<Long, List<Vector3[]>> near = new HashMap<>();
        for (var edge : single) {
            int steps = 1 + (int) (edge[0].dst(edge[1]) / m);
            for (int i = 0; i <= steps; i++) {
                near.computeIfAbsent(cell(new Vector3(edge[0]).lerp(edge[1], i / (float) steps), 0, 0), key -> new ArrayList<>()).add(edge);
            }
        }
        List<Vector3> open = new ArrayList<>();
        for (var edge : single) {
            Vector3 middle = new Vector3(edge[0]).lerp(edge[1], .5f);
            boolean met = edge[0].z <= floor + .01f && edge[1].z <= floor + .01f || edge[0].dst(edge[1]) < .03f * m;
            for (int i = 0; i < 9 && !met; i++) {
                for (var other : near.getOrDefault(cell(middle, i % 3 - 1, i / 3 - 1), List.of())) {
                    met |= other != edge && gap(middle, other[0], other[1]) < .02f * m;
                }
            }
            if (!met) { open.add(middle); }
        }
        return open;
    }

    private static long cell(Vector3 p, int dx, int dy) {
        float m = BoardRelief.metres(1);
        return (long) (int) Math.floor(p.x / m + dx) << 32 ^ (int) Math.floor(p.y / m + dy) & 0xffffffffL;
    }

    private static float gap(Vector3 p, Vector3 a, Vector3 b) {
        Vector3 along = new Vector3(b).sub(a);
        float t = Math.clamp(new Vector3(p).sub(a).dot(along) / along.len2(), 0, 1);
        return new Vector3(a).mulAdd(along, t).dst(p);
    }

    /** Rock may overhang, but along a plumb line a closed surface faces up, down and up again in turn. */
    @Test
    void theGroundNeverPassesThroughItself() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            for (var family : grounds()) {
                var scene = country(family);
                var detail = grounds().indexOf(family) % 3 == 2 ? TerrainLod.COARSE : TerrainLod.FULL;
                Map<Long, List<float[]>> lines = new HashMap<>();
                for (var face : ground(scene, surfaces(scene, detail))) { cross(face, lines); }
                int crossed = 0;
                for (var hits : lines.values()) {
                    hits.sort(Comparator.comparingDouble(hit -> -hit[0]));
                    for (int i = 0; i < hits.size(); i++) {
                        boolean up = hits.get(i)[1] > 0;
                        if (up != (i % 2 == 0) && (i == 0 || hits.get(i - 1)[0] - hits.get(i)[0] > BoardRelief.metres(.5f))) {
                            crossed++;
                            break;
                        }
                    }
                }
                // A sample exactly on an edge counts for both faces or neither.
                assertTrue(crossed <= lines.size() / 5000, family + " " + detail + ": " + crossed + " of " + lines.size());
            }
        });
    }

    /** The heights at which a face crosses the plumb lines of a grid, and whether it faces up there. */
    private static void cross(BoardSurface.Face face, Map<Long, List<float[]>> lines) {
        float grid = BoardRelief.metres(1);
        Vector3 a = face.a(), b = face.b(), c = face.c();
        double area = (double) (b.x - a.x) * (c.y - a.y) - (double) (b.y - a.y) * (c.x - a.x);
        if (Math.abs(area) < 1e-5) { return; }
        for (int i = (int) Math.ceil(Math.min(a.x, Math.min(b.x, c.x)) / grid); i * grid <= Math.max(a.x, Math.max(b.x, c.x)); i++) {
            for (int j = (int) Math.ceil(Math.min(a.y, Math.min(b.y, c.y)) / grid); j * grid <= Math.max(a.y, Math.max(b.y, c.y)); j++) {
                double x = i * grid, y = j * grid;
                double u = ((b.x - x) * (c.y - y) - (b.y - y) * (c.x - x)) / area, v = ((c.x - x) * (a.y - y) - (c.y - y) * (a.x - x)) / area;
                if (u < 0 || v < 0 || u + v > 1) { continue; }
                lines.computeIfAbsent((long) i << 32 ^ j & 0xffffffffL, key -> new ArrayList<>())
                      .add(new float[] { (float) (u * a.z + v * b.z + (1 - u - v) * c.z), area > 0 ? 1 : -1 });
            }
        }
    }

    @Test
    void aClickOnAHexCentrePicksTheHexFromAnySide() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            var scene = country(BoardScene.Surface.GRASS);
            for (var tile : scene.tiles()) {
                Vector3 centre = BoardGeometry.center(tile.coords(), tile.elevation());
                assertEquals(tile.coords(), BoardGeometry.pick(scene, new Ray(new Vector3(centre).add(0, 0, 900), new Vector3(0, 0, -1))));
            }
            // The highest hexes are in nobody's shadow.
            for (var tile : scene.tiles()) {
                if (tile.elevation() < 9) { continue; }
                for (int turn = 0; turn < 8; turn++) {
                    double angle = Math.PI * turn / 4;
                    var away = new Vector3((float) Math.cos(angle), (float) Math.sin(angle), .8f).nor();
                    Vector3 centre = BoardGeometry.center(tile.coords(), tile.elevation());
                    assertEquals(tile.coords(), BoardGeometry.pick(scene, new Ray(new Vector3(centre).mulAdd(away, 900), away.scl(-1))));
                }
            }
        });
    }

    @Test
    void aHexIsTheSameWhateverLiesBeyondTheDeclaredReach() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            var before = BoardScenes.scene(c -> BoardScenes.tile(c, BoardScene.Surface.DESERT, (c.getX() * 3 + c.getY() * 5) % 7, -1, 0));
            var after = BoardScenes.replace(before, BoardScenes.tile(MIDDLE, BoardScene.Surface.DESERT, 12, -1, 0));
            int reach = TerrainEdits.editReach(before, after, MIDDLE);
            int moved = 0;
            for (var tile : before.tiles()) {
                boolean same = heights(before, tile.coords()).equals(heights(after, tile.coords()));
                if (tile.coords().distance(MIDDLE) > reach) { assertTrue(same, tile.coords() + " lies beyond the reach"); }
                moved += same ? 0 : 1;
            }
            assertTrue(moved > 1, "A new peak changes the slopes round it");
        });
    }

    private static List<Vector3> heights(BoardScene scene, Coords coords) {
        List<Vector3> points = new ArrayList<>();
        for (var face : new BoardSurface(scene, scene.tile(coords)).faces) { points.addAll(List.of(face.a(), face.b(), face.c())); }
        return points;
    }

    @Test
    void theGroundClosesAroundRoadsThatEndUnderACliffOrClimbTwoLevels() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            for (int direction = 0; direction < 6; direction++) {
                int out = direction;
                Coords end = MIDDLE.translated(direction);
                var scene = BoardScenes.scene(c -> BoardScenes.tile(c, c.equals(end) ? BoardRoad.Kind.PAVED : BoardRoad.Kind.NONE,
                      c.equals(end) ? 1 << out : 0, c.equals(MIDDLE) ? 4 : 0, BoardScene.Surface.GRASS));
                BoardRoadSlopeTest.assertClosed(scene, MIDDLE, TerrainLod.FULL);
            }
            for (int[] rises : new int[][] { { -2, -2, -2, -2, -2, -2 }, { -2, 1, 2, -1, 0, 2 } }) {
                BoardRoadSlopeTest.assertClosed(BoardRoadSlopeTest.junction(MIDDLE, rises), MIDDLE, TerrainLod.FULL);
            }
        });
    }

    /** Every bend of a road on a high rim, with fitted ground far below on all its other sides. */
    @Test
    void aRimCarriesTheWholeOfARoadHighAboveFittedGround() {
        with(BoardRelief.StepOutline.REALISTIC, () -> {
            for (int direction = 0; direction < 6; direction++) {
                for (int turn = 2; turn <= 3; turn++) {
                    int from = direction, to = (direction + turn) % 6;
                    Coords before = MIDDLE.translated(from), after = MIDDLE.translated(to);
                    var scene = BoardScenes.scene(c -> {
                        int exits = c.equals(MIDDLE) ? 1 << from | 1 << to : c.equals(before) ? 1 << (from + 3) % 6
                              : c.equals(after) ? 1 << (to + 3) % 6 : 0;
                        return exits == 0 ? BoardScenes.tile(c, BoardScene.Surface.CONCRETE, 0, -1, 0)
                              : BoardScenes.tile(c, BoardRoad.Kind.PAVED, exits, 6, BoardScene.Surface.DESERT);
                    });
                    BoardRoadSlopeTest.assertClosed(scene, MIDDLE, TerrainLod.FULL);
                }
            }
        });
    }

    @Test
    void cornersThatShoresAndWallsCarryAwayLeaveTheGroundWhole() {
        var ground = new BoardLandform(List.of(new BoardLandform.Hex(0, 0, 2, 0, 0, true, new float[0], new float[0]),
              new BoardLandform.Hex(0, 26, 0, 1, 0, false, new float[0], new float[0])), List.of());
        // A shore takes a corner out to where no free ground is heard.
        var spot = new BoardLandform.Spot();
        ground.at(9, 26, spot);
        assertTrue(Float.isFinite(spot.x) && Float.isFinite(spot.y) && Float.isFinite(spot.z));
        // Two fitted walls meet on one corner, which leaves a side without length.
        float m = BoardRelief.metres(1), level = 2 * BoardGeometry.level();
        float[][] corners = { { 15, 0 }, { 15, 0 }, { -7.5f, 13 }, { -15, 0 }, { -7.5f, -13 }, { 7.5f, -13 } };
        var sides = new BoardLandformMesh.Side[6];
        for (int e = 0; e < 6; e++) {
            float[] from = corners[e], to = corners[(e + 1) % 6];
            sides[e] = new BoardLandformMesh.Side(List.of(new Vector3(from[0] * m, from[1] * m, e == 0 ? level : Float.NaN),
                  new Vector3(to[0] * m, to[1] * m, e == 5 ? level : Float.NaN)), true, null, null, 2);
        }
        float area = 0;
        for (var t : new BoardLandformMesh(ground, new Vector3(0, 0, level), sides, 2).triangles) {
            Vector3 a = t.a().place, b = t.b().place, c = t.c().place;
            area += ((b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)) / 2 / m / m;
        }
        // Its rock may stand out over the sides a little.
        assertEquals(487.5f, area, 25);
    }

    @Test
    void onlyThisOutlineLeavesTheHexes() {
        var scene = country(BoardScene.Surface.GRASS);
        for (var outline : BoardRelief.StepOutline.values()) {
            with(outline, () -> {
                var relief = new BoardSurface(scene, scene.tile(MIDDLE)).relief;
                assertEquals(outline == BoardRelief.StepOutline.REALISTIC, relief.freeForm(), outline.name());
                for (var fitted : List.of(POOL, PAVING)) {
                    assertFalse(new BoardSurface(scene, scene.tile(fitted)).relief.freeForm(), fitted + " keeps its fitted ground");
                }
            });
        }
    }
}
