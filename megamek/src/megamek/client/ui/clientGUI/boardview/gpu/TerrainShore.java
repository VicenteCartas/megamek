/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import megamek.common.board.Coords;
import org.megamek.render.FloatArray;
import org.megamek.render.math.Color;
import org.megamek.render.math.Vector3;

/** Shoreline selection and the water heights, depths and tints carried by terrain vertices. */
final class TerrainShore {
    private TerrainShore() { }

    static final String BEACH_MATERIAL = "beach-ground";
    /**
     * What a shore record is for, in its last component (terrain-beach.glsl): an edge of a beach holds its slope alone
     * (-1, 0 or 1), one of the sandy floor's border or of a wet hex's shore adds this to it, and FLOOR marks the floor.
     */
    private static final int FLOOR = 2, FLOOR_EDGE = 4, WET_EDGE = 8;

    /** The tile itself when it holds open water that can cover a face; frozen, molten and dry tiles do not. */
    static BoardScene.Tile openWater(BoardScene.Tile tile) {
        return tile != null && tile.liquid().present() && !tile.liquid().molten() && !tile.frozen() ? tile : null;
    }

    /** Open clear water (neither frozen nor molten, the clear palette): what a beach and a body of open water are of. */
    static boolean clearWater(BoardScene.Tile tile) {
        return openWater(tile) != null && WaterField.palette(tile.liquid()) == WaterField.CLEAR;
    }

    /**
     * Whether a hex holds still water: open clear water whose surface current (WaterField#surfaceCurrents, in hex
     * widths a second) is slower than .05, where the surface's own measure of running water (water-pool.glsl's flowing)
     * crosses one half.
     */
    private static boolean stillWater(BoardScene.Tile tile, Map<Coords, BoardFlow.Current> currents) {
        if (!clearWater(tile)) { return false; }
        BoardFlow.Current current = currents.getOrDefault(tile.coords(), BoardFlow.Current.STILL);
        // A river's tail passes through exactly .05 (surfaceCurrents' fade): that hex runs, whatever the rounding.
        return WaterField.speed(current) < .0499f;
    }

    /** The hexes of open water, {@link #openBodies} and their {@link #cutCorners}. */
    static BitSet openWaters(BoardScene scene) {
        BitSet open = openBodies(scene);
        open.or(cutCorners(scene, open));
        return open;
    }

    /**
     * The hexes of every connected body of clear water at one level that holds a hex three or more hex
     * steps from the nearest hex that is not its water (land, another liquid, ice, another level). Beyond the board
     * the water runs on. A sea or a large lake is open water; a river arm, a pond and a small lake are not.
     */
    static BitSet openBodies(BoardScene scene) {
        // Only the first two rings from land disqualify a seed. No distance field is needed offshore.
        BitSet coastal = new BitSet(scene.tiles().size());
        for (var tile : scene.tiles()) {
            if (!clearWater(tile)) { continue; }
            for (int direction = 0; direction < 6; direction++) {
                var next = scene.neighbor(tile, direction);
                if (next == null || (next.elevation() == tile.elevation() && clearWater(next))) { continue; }
                coastal.set(scene.index(tile.coords()));
                for (int side = 0; side < 6; side++) {
                    var inner = scene.neighbor(tile, side);
                    if (clearWater(inner) && inner.elevation() == tile.elevation()) {
                        coastal.set(scene.index(inner.coords()));
                    }
                }
                break;
            }
        }
        // One offshore seed opens its entire connected body, including any narrow inlets.
        BitSet open = new BitSet(scene.tiles().size());
        for (var seed : scene.tiles()) {
            int start = scene.index(seed.coords());
            if (clearWater(seed) && !coastal.get(start) && !open.get(start)) { body(scene, seed, open); }
        }
        return open;
    }

    /** The connected clear water at the seed's level, which joins what has been seen. */
    private static List<BoardScene.Tile> body(BoardScene scene, BoardScene.Tile seed, BitSet seen) {
        List<BoardScene.Tile> body = new ArrayList<>(List.of(seed));
        seen.set(scene.index(seed.coords()));
        for (int i = 0; i < body.size(); i++) {
            for (int direction = 0; direction < 6; direction++) {
                var next = scene.neighbor(body.get(i), direction);
                if (!clearWater(next) || next.elevation() != seed.elevation()) { continue; }
                int index = scene.index(next.coords());
                if (!seen.get(index)) {
                    seen.set(index);
                    body.add(next);
                }
            }
        }
        return body;
    }

    /**
     * The corners of the open water that the map cuts off. Most of the clear water at their level is open, and they
     * leave the board by one mouth and reach no further inland than it is wide: a river is longer or crosses the board.
     */
    static BitSet cutCorners(BoardScene scene, BitSet open) {
        var levels = new HashMap<Integer, Integer>();   // open hexes less the others, by level
        for (var tile : scene.tiles()) {
            if (clearWater(tile)) { levels.merge(tile.elevation(), open.get(scene.index(tile.coords())) ? 1 : -1, Integer::sum); }
        }
        BitSet corners = new BitSet(scene.tiles().size()), seen = (BitSet) open.clone();
        for (var tile : scene.tiles()) {
            if (!clearWater(tile) || levels.get(tile.elevation()) < 0 || !BoardFlow.edge(scene, tile.coords())
                  || seen.get(scene.index(tile.coords()))) { continue; }
            var body = body(scene, tile, seen);
            var rim = body.stream().filter(water -> BoardFlow.edge(scene, water.coords())).toList();
            if (body.size() <= rim.size() * rim.size() && BoardFlow.mouths(rim).size() == 1) {
                body.forEach(water -> corners.set(scene.index(water.coords())));
            }
        }
        return corners;
    }

    /**
     * The sea: the hexes of open water ({@link #openWaters}) that hold still. Its shore is a beach, its floor sand and
     * its water blue. Running water, a pond and a small lake keep the soil bank's earth and gravel under clear, greener
     * water.
     */
    static BitSet sea(BoardScene scene, BitSet still) {
        BitSet sea = openWaters(scene);
        sea.and(still);
        return sea;
    }

    /** The hexes of still water: seas, lakes and ponds, but no river. */
    static BitSet stillWaters(BoardScene scene, Map<Coords, BoardFlow.Current> currents) {
        BitSet still = new BitSet(scene.tiles().size());
        for (var tile : scene.tiles()) {
            if (stillWater(tile, currents)) { still.set(scene.index(tile.coords())); }
        }
        return still;
    }

    /** Only the first ring can contribute a sandy shore to this tile. */
    static boolean nearBeach(BoardScene scene, BoardScene.Tile tile, BitSet sea) {
        for (int direction = -1; direction < 6; direction++) {
            var next = direction < 0 ? tile : scene.neighbor(tile, direction);
            if (next != null && sea.get(scene.index(next.coords()))) { return true; }
        }
        return false;
    }

    /** Append the same centre and first ring as Coords.allAtDistanceOrLess(1), starting northwest. */
    static void appendBeach(BoardScene scene, BoardScene.Tile tile, BitSet sea, FloatArray edges) {
        appendBank(scene, tile, sea, edges);
        for (int side = 0; side < 6; side++) {
            appendBank(scene, scene.neighbor(tile, (side + 5) % 6), sea, edges);
        }
    }

    static void appendBank(BoardScene scene, BoardScene.Tile land, BitSet sea, FloatArray edges) {
        if (!BoardSurfaceBlend.natural(land)
              || (land.surface() != BoardScene.Surface.GRASS && land.surface() != BoardScene.Surface.DIRT
              && land.surface() != BoardScene.Surface.TROPICAL && land.surface() != BoardScene.Surface.DESERT
              && land.groundCover().sand() == 0)) { return; }
        int kind = BoardBiome.wet(BoardBiome.kind(land)) ? WET_EDGE : 0;
        for (int edge = 0; edge < 6; edge++) {
            BoardScene.Tile water = scene.neighbor(land, BoardGeometry.edgeDirection(edge));
            if (water == null || !sea.get(scene.index(water.coords())) || land.elevation() < water.elevation()
                  || land.elevation() > water.elevation() + 1) { continue; }
            appendEdge(land, edge, water.elevation(), kind, edges);
        }
    }

    /** A record of the sea's sandy floor under this tile, then its edges against water whose bed is not sand. */
    static void appendFloor(BoardScene scene, BoardScene.Tile tile, BitSet sea, FloatArray edges) {
        if (!sea.get(scene.index(tile.coords()))) { return; }
        edges.add(0, 0, tile.elevation(), FLOOR);
        for (int edge = 0; edge < 6; edge++) {
            BoardScene.Tile next = scene.neighbor(tile, BoardGeometry.edgeDirection(edge));
            if (next == null || !next.liquid().present() || sea.get(scene.index(next.coords()))) { continue; }
            appendEdge(tile, edge, tile.elevation(), FLOOR_EDGE, edges);
        }
    }

    /** Store the midpoint in metres, water level and edge slope, with what the record is for added to the slope. */
    private static void appendEdge(BoardScene.Tile tile, int edge, float level, float kind, FloatArray edges) {
        float metre = BoardRelief.metres(1);
        Vector3 a = BoardGeometry.corner(tile.coords(), 0, edge);
        Vector3 b = BoardGeometry.corner(tile.coords(), 0, edge + 1);
        edges.add((a.x + b.x) / (2 * metre), (a.y + b.y) / (2 * metre), level,
              kind + Math.signum((b.x - a.x) * (b.y - a.y)));
    }

    /** Depth-zero ownership in the sign of an otherwise nonnegative shore distance; no extra vertex channel. */
    static float shoreRim(float distance, BoardScene.Tile water) {
        return water.waterDepth() == 0 ? -1 - distance : distance;
    }

    /** Ground's otherwise unused blue range holds the fractional water level, preserving sloped-bed optics. */
    static Color waterColor(float occlusion, float waterHeight, float tint) {
        float level = (waterHeight + BoardGeometry.hexScale()) / BoardGeometry.level();
        return setWaterLevel(new Color(occlusion, 0, 0, tint), level);
    }

    static Color setWaterLevel(Color data, float level) {
        float whole = (float) Math.floor(level);
        data.g = Math.clamp((whole + 64) / 255f, 0, 1);
        data.b = (level - whole) / 8;
        return data;
    }

    /**
     * The tint of a water hex's ground: below a quarter, which tells the shader to wet it and tint it under the hex's
     * water. It packs the water's palette with the nearest step's height in levels, up to seven, as terrain-sculpt.frag
     * unpacks them; packed colours keep only even alpha bytes.
     */
    static float shoreTint(float palette, float levels) {
        return (16 * palette + 1 + 2 * Math.clamp(levels, 0, 7)) / 255f;
    }
}
