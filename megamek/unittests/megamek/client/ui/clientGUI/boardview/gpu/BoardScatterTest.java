/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import megamek.common.Hex;
import megamek.common.board.Coords;
import megamek.common.units.Terrain;
import megamek.common.units.Terrains;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.Intersector;
import org.megamek.render.math.MathUtils;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Ray;
import org.megamek.render.math.Vector3;

class BoardScatterTest {
    @Test
    void wildBushesHaveOpenSilhouettesAndSeparateWoodAndLeaves() {
        for (var surface : List.of(BoardScene.Surface.GRASS, BoardScene.Surface.SAND, BoardScene.Surface.ROCK)) {
            for (int variant = 0; variant < BoardScatter.BUSHES / 2; variant++) {
                var bush = BoardScatter.bush(surface, variant);
                assertTrue(bush.polygons().size() <= 3000, "Keep these full-detail decorations bounded");
                assertTrue(bush.polygons().stream().anyMatch(p -> p.material().equals("bark")), "Woody stems");
                float low = Float.POSITIVE_INFINITY;
                for (var face : bush.polygons()) {
                    for (var point : face.points()) {
                        assertTrue(Math.hypot(point.x, point.y) <= BoardScatter.BUSH_RADIUS, "Stay within placement clearance");
                        low = Math.min(low, point.z);
                    }
                }
                assertEquals(0, low, .00001f, "Rooted at ground level");
                assertEquals(2.4f, bush.height(), .00001f);
                // An overhead view must see past the bush rather than find another solid green rock. A leaf card counts whole.
                int hits = 0;
                for (int x = 0; x < 30; x++) {
                    for (int y = 0; y < 30; y++) {
                        Ray ray = new Ray(new Vector3(((x + .5f) / 30 - .5f) * 3,
                              ((y + .5f) / 30 - .5f) * 3, 3),
                              new Vector3(0, 0, -1));
                        if (bush.polygons().stream().anyMatch(p -> Intersector.intersectRayTriangle(ray,
                              p.points()[0], p.points()[1], p.points()[2], null))) { hits++; }
                    }
                }
                assertTrue(hits > 15 && hits < 750, surface + " overhead coverage: " + hits + "/900");
            }
        }
    }

    @Test
    void bothBushPathsStandAboveGrassButBelowHalfALevel() {
        var original = BoardGeometry.tuning();
        try {
            for (int level : new int[] { 1, 6, 18, 48 }) {
                for (float hexScale : new float[] { .5f, 1, 2 }) {
                    BoardGeometry.tune(new BoardGeometry.Tuning(hexScale, 1, 1, level, .8f));
                    for (var surface : List.of(BoardScene.Surface.GRASS, BoardScene.Surface.SAND, BoardScene.Surface.ROCK)) {
                        for (var shape : List.of(BoardScatter.bush(surface, 0),
                              BoardScatter.plant(surface, 0).shape())) {
                            for (float variation : new float[] { .7f, 1, 1.2f }) {
                                float scale = BoardScatter.bushScale(shape, variation);
                                float height = shape.height() * scale;
                                assertTrue(height <= BoardGeometry.level() * .45001f);
                                if (level >= BoardGeometry.MODEL_LEVEL_HEIGHT) {
                                    float grass = BoardGeometry.width() * GroundCoverPlan.MAX_HEIGHT_FRACTION;
                                    assertTrue(height - .02f * scale > grass * 1.1f,
                                          "An ordinary rooted bush stands above the tallest grass");
                                    assertTrue(height <= grass * 1.551f, "Keep bushes low beside the trees");
                                }
                            }
                        }
                    }
                }
            }
        } finally { BoardGeometry.tune(original); }
    }

    @Test
    void naturalSurfacesKeepVariedClustersAndStayStableAcrossSnapshots() {
        for (String theme : List.of("grass", "lunar", "desert", "dirt", "snow", "mars", "volcanic")) {
            Hex hex = new Hex(0);
            hex.setTheme(theme);
            int occupied = 0;
            Set<Integer> sizes = new HashSet<>();
            Set<String> shapes = new HashSet<>();
            Set<Float> rotations = new HashSet<>();
            for (int x = 0; x < 64; x++) {
                for (int y = 0; y < 64; y++) {
                    Coords coords = new Coords(x, y);
                    var features = scatter(hex, coords);
                    assertTrue(features.size() <= 6);
                    assertEquals(features, scatter(hex, coords));
                    // Collectable limbs must not change the cosmetic ground layout.
                    hex.addTerrain(new Terrain(Terrains.ARMS, 1));
                    assertEquals(features, scatter(hex, coords));
                    hex.removeTerrain(Terrains.ARMS);
                    if (!features.isEmpty()) {
                        occupied++;
                        sizes.add(features.size());
                    }
                    for (var feature : features) {
                        shapes.add(feature.asset());
                        rotations.add(feature.rotation());
                        assertTrue(Math.hypot(feature.x(), feature.y()) + 4 * feature.scale() < 33,
                              "The entire detail stays clear of hex edges and cliffs");
                        assertTrue(Math.hypot(feature.x(), feature.y()) - 4 * feature.scale() > 10,
                              "Scatter leaves the unit standing area clear");
                        assertTrue(feature.height() < .24f, "Scatter cannot resemble gameplay-height obstacles");
                    }
                }
            }
            double baseline = switch (theme) {
                case "grass" -> .16;
                case "lunar", "volcanic" -> .18;
                case "dirt" -> .12;
                case "desert", "mars" -> .10;
                default -> .06;
            };
            double expected = Math.clamp(baseline * BoardScatter.DENSITY_MULTIPLIER, 0, 1);
            assertEquals(expected, occupied / 4096.0, expected * .2,
                  theme + ": " + occupied + " occupied of 4096 hexes");
            if (occupied == 0) {
                continue;
            }
            assertTrue(sizes.size() >= 3, "Clusters must vary in size");
            assertTrue(rotations.size() > occupied, "No small repeating rotation set");
            assertTrue(shapes.containsAll(List.of("scatter-rock", "scatter-slab")), theme);
            if (theme.equals("grass")) {
                assertTrue(shapes.contains("scatter-plant"));
            } else if (theme.equals("desert")) {
                assertTrue(shapes.contains("scatter-plant"));
            } else if (theme.equals("dirt")) {
                assertTrue(shapes.contains("scatter-dry-grass"));
            } else {
                assertEquals(Set.of("scatter-rock", "scatter-slab"), shapes);
            }
        }
    }

    @Test
    void coverGathersInPatchesWithOpenGroundBetweenThem() {
        for (boolean stones : new boolean[] { false, true }) {
            double sum = 0, apart = 0;
            int open = 0, dense = 0;
            for (int x = 0; x < 64; x++) {
                for (int y = 0; y < 64; y++) {
                    float patch = BoardScatter.patch(new Coords(x, y), stones);
                    sum += patch;
                    apart += Math.abs(patch - BoardScatter.patch(new Coords(x, y + 1), stones));
                    open += patch < .4f ? 1 : 0;
                    dense += patch > 1.6f ? 1 : 0;
                }
            }
            assertEquals(1, sum / 4096, .2, "Patches move the cover together rather than adding to it");
            assertTrue(open > 400 && dense > 400, "Both open ground and thickets: " + open + ", " + dense);
            assertTrue(apart / 4096 < .4, "Neighbouring hexes share a patch");
        }
    }

    @Test
    void tundraReplacesOnlyPlantsAndPreservesLooseStonePlacement() {
        Hex plain = new Hex(0);
        Hex tundra = new Hex(0);
        tundra.addTerrain(new Terrain(Terrains.TUNDRA, 1));
        int stones = 0;
        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                var coords = new Coords(x, y);
                var expected = scatter(plain, coords).stream().filter(f -> BoardScatter.stone(f.asset())).toList();
                var actual = scatter(tundra, coords);
                assertEquals(expected, actual, "Keep loose stone positions, scales and rotations; replace only plants");
                stones += actual.size();
            }
        }
        assertTrue(stones > 0, "Retain the existing sparse rock and slab clusters");
    }

    @Test
    void structuresRoadsWaterAndExistingVegetationStayClear() {
        // Check every protected type over many coordinates, including hexes that would otherwise get scatter.
        for (int type : new int[] { Terrains.WATER, Terrains.ICE, Terrains.ROAD, Terrains.PAVEMENT, Terrains.BRIDGE,
              Terrains.BUILDING, Terrains.FUEL_TANK, Terrains.INDUSTRIAL, Terrains.FIELDS, Terrains.WOODS, Terrains.JUNGLE,
              Terrains.SPACE, Terrains.SKY, Terrains.MAGMA, Terrains.FIRE, Terrains.GEYSER, Terrains.SWAMP, Terrains.MUD,
              Terrains.HAZARDOUS_LIQUID, Terrains.FORTIFIED }) {
            Hex hex = new Hex(0);
            hex.addTerrain(new Terrain(type, 1));
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    assertTrue(scatter(hex, new Coords(x, y)).isEmpty(), "Protected terrain " + type);
                }
            }
        }
    }

    @Test
    void shallowWaterCanCaptureBushesWhileDeeperWaterStaysClear() {
        Hex shallow = new Hex(0);
        shallow.setTheme("grass");
        shallow.addTerrain(new Terrain(Terrains.WATER, 0));
        Hex deep = new Hex(0);
        deep.setTheme("grass");
        deep.addTerrain(new Terrain(Terrains.WATER, 1));
        Set<String> shapes = new HashSet<>();
        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                Coords coords = new Coords(x, y);
                scatter(shallow, coords).forEach(feature -> shapes.add(feature.asset()));
                assertTrue(scatter(deep, coords).isEmpty(), "Positive-depth water rejects cosmetics during capture");
            }
        }
        assertTrue(BoardScatter.DENSITY_MULTIPLIER <= 0 || shapes.contains("scatter-plant"),
              "Depth-zero water remains eligible for the ordinary bush population");
    }

    @Test
    void dryGrassAndLooseStoneUseTheirOwnMaterialsOnDirt() {
        var scene = BoardScenes.scene(c -> BoardScenes.tile(c, BoardRoad.Kind.NONE, 0, 0, BoardScene.Surface.DIRT));
        var tile = scene.tile(new Coords(4, 2));
        var surface = new BoardSurface(scene, tile);
        var vertices = new ArrayList<TerrainVertex>();
        var grass = new BoardScene.Feature("scatter-dry-grass", 17, 0, 40, 1, .19f, 0, BoardScene.FeatureKind.SCATTER);
        GpuScatter.grass((material, a, b, c) -> {
            assertEquals("vegetation/dry-grass", material);
            vertices.addAll(List.of(a, b, c));
        }, tile, surface, grass);
        assertFalse(vertices.isEmpty());
        for (var vertex : vertices) {
            assertTrue(vertex.uv.x >= 0 && vertex.uv.x <= 1 && vertex.uv.y >= 0 && vertex.uv.y <= 1);
        }
        assertEquals("terrain/surfaces/temperate-cliff", GpuScatter.stoneMaterial(tile.surface()));
    }

    @Test
    void looseStoneUsesTheLocalRockAndPreservesItsPose() {
        for (var family : List.of(BoardScene.Surface.GRASS, BoardScene.Surface.DIRT, BoardScene.Surface.SAND,
              BoardScene.Surface.DESERT, BoardScene.Surface.ROCK, BoardScene.Surface.LUNAR, BoardScene.Surface.FUNGUS,
              BoardScene.Surface.MARS, BoardScene.Surface.SNOW, BoardScene.Surface.TROPICAL,
              BoardScene.Surface.VOLCANO)) {
            var tile = BoardScenes.newTile(new Coords(0, 0), 0, -1, false, 0, family, List.of(), List.of());
            var scene = new BoardScene(0, 1, 1, List.of(tile), List.of(), List.of(), -1, "", List.of());
            var surface = new BoardSurface(scene, tile);
            // A loose stone broke off the cliffs beside it. Another rock would look brought here.
            assertEquals("terrain/surfaces/" + family.wallMaterial(), GpuScatter.stoneMaterial(family));
            for (int rotation : new int[] { 0, 137, 359 }) {
                for (String asset : List.of("scatter-rock", "scatter-slab")) {
                    var feature = new BoardScene.Feature(asset, 0, 0, rotation, 1, .15f, 0, BoardScene.FeatureKind.SCATTER);
                    var stone = GpuScatter.stone(surface, surface.foundation(), feature);
                    assertNotNull(stone, family + " " + asset);
                    assertEquals(Math.toRadians(rotation), stone.turn(), 1e-5);
                    assertEquals(rotation, stone.variant());
                    assertEquals(asset.equals("scatter-slab"), stone.slab());
                    assertEquals(3.25f * BoardGeometry.hexScale(), stone.radius());
                }
            }
        }
    }

    @Test
    void capturedBushesStandInTheScatterStandTurnedAndSizedAsCaptured() {
        // The shader uses the captured turn for shading. Scale and root clearance follow the source mesh.
        for (var family : List.of(BoardScene.Surface.GRASS, BoardScene.Surface.DESERT)) {
            var tile = BoardScenes.newTile(new Coords(0, 0), 0, -1, false, 0, family, List.of(), List.of());
            var scene = new BoardScene(0, 1, 1, List.of(tile), List.of(), List.of(), -1, "", List.of());
            var surface = new BoardSurface(scene, tile);
            float scale = BoardScatter.bushScale(BoardScatter.plant(family, 0).shape(), 1);
            for (int rotation : new int[] { 0, 137, 359 }) {
                var bush = new BoardScene.Feature("scatter-plant", 0, 0, rotation, 1, .15f, 0,
                      BoardScene.FeatureKind.SCATTER);
                Matrix4 placed = GpuScatter.bush(tile, surface, bush);
                assertNotNull(placed, family + " " + rotation + ": the bush stands");
                assertEquals(scale, placed.getScaleX(), 1e-5f, "Its captured size");
                assertEquals(scale, placed.getScaleZ(), 1e-5f, "Its captured size");
                float turn = (MathUtils.atan2(placed.val[Matrix4.M10], placed.val[Matrix4.M00])
                      * MathUtils.radiansToDegrees + 360) % 360;
                assertEquals(rotation, turn, 1e-3f, "Its captured turn, which shades it");
                var plant = BoardScatter.plant(family, rotation);
                float radius = 0, low = Float.POSITIVE_INFINITY;
                for (var polygon : plant.shape().polygons()) {
                    for (var p : polygon.points()) {
                        var moved = p.cpy().mul(placed);
                        radius = Math.max(radius, (float) Math.hypot(moved.x - placed.val[Matrix4.M03],
                              moved.y - placed.val[Matrix4.M13]));
                        low = Math.min(low, moved.z);
                    }
                }
                assertEquals(radius, plant.radius() * scale, 1e-4f);
                assertEquals(low, placed.val[Matrix4.M23] + plant.bottom() * scale, 1e-4f);
                Vector3 foot = placed.getTranslation(new Vector3());
                assertEquals(surface.height(foot.x, foot.y) - .02f * scale, foot.z, 1e-4f, "On the hex's ground");
            }
        }
    }

    private static List<BoardScene.Feature> scatter(Hex hex, Coords coords) {
        return BoardFeatures.capture(hex, coords, Map.of()).stream()
              .filter(feature -> feature.kind() == BoardScene.FeatureKind.SCATTER).toList();
    }
}
