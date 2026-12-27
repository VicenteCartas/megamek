/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.megamek.render.math.Vector3;

/** Closed terrain rocks for rough ground, rims, slopes and cliffs, with shared geology selection. */
final class BoardRocks {
    static final int BLOCKS = 8;
    static final int BOULDERS = 8;
    static final int OUTCROPS = 8;
    private static final int LEVELS = 4;
    /** Rough cover without gravity: bedrock rising from the ground instead of loose boulders (see BoardScene.Tile.lunar). */
    static final String OUTCROP = "rough-outcrop";
    /** Each rock's kit name, built once: relief and scatter look a rock up for every one they place. */
    private static final String[] BLOCK_NAMES = names("block-", BLOCKS), BOULDER_NAMES = names("boulder-", BOULDERS);
    private static final String[] WORN_NAMES = names("worn-", BOULDERS);
    private static final BoardKit<Map<String, List<BoardShape>>> ROCKS = new BoardKit<>(BoardRocks::loadRocks);

    private BoardRocks() { }

    /** Publish complete immutable geometry; terrain workers never observe a partially reloaded kit. */
    static void reload() { ROCKS.reload(); }

    /** One geology rule for rough, rim, slope, cliff and scattered rocks. */
    static BoardShape rock(BoardScene.Surface surface, int variant, TerrainLod detail, float width) {
        return rock(blocks(surface), variant, detail, width);
    }

    static boolean blocks(BoardScene.Surface surface) {
        return switch (surface) {
            case SAND, DESERT, MARS, VOLCANO, CONCRETE -> true;
            default -> false;
        };
    }

    static BoardShape rock(boolean block, int variant, TerrainLod detail, float width) {
        return ROCKS.get().get(name(block, variant)).get(level(detail, width));
    }

    /**
     * The kit's level for a rock this wide. FULL begins where a hex is 64 pixels wide and most fallen stones are three
     * or four: those take a plainer near shape. Each coarser sampling tier takes the next level.
     */
    private static int level(TerrainLod detail, float width) {
        return detail == TerrainLod.FULL ? width < BoardRelief.metres(2.5f) ? 1 : 0 : Math.min(LEVELS - 1, detail.ordinal() + 1);
    }

    /** Only the larger, water-worn rocks need the rounded close-up silhouette. */
    static BoardShape riverRock(int variant, TerrainLod detail, float width) {
        if (detail != TerrainLod.FULL || width < BoardRelief.metres(1.15f)) { return rock(false, variant, detail, width); }
        return ROCKS.get().get(WORN_NAMES[Math.floorMod(variant, BOULDERS)]).getFirst();
    }

    /** The kit's name for a rock, whichever of its levels this is. */
    static String name(BoardShape rock) {
        for (var entry : ROCKS.get().entrySet()) {
            for (var level : entry.getValue()) { if (level == rock) { return entry.getKey(); } }
        }
        throw new IllegalArgumentException("Not a rock of the kit");
    }

    static List<BoardShape> levels(String name) { return ROCKS.get().get(name); }

    static String name(boolean block, int variant) {
        return block ? BLOCK_NAMES[Math.floorMod(variant, BLOCKS)] : BOULDER_NAMES[Math.floorMod(variant, BOULDERS)];
    }

    private static String[] names(String prefix, int count) {
        String[] names = new String[count];
        for (int variant = 0; variant < count; variant++) { names[variant] = prefix + variant; }
        return names;
    }

    /** A bedrock formation, at the same rock level per sampling tier as the other rocks. */
    static BoardShape outcrop(int variant, TerrainLod detail, float width) {
        return ROCKS.get().get("outcrop-" + Math.floorMod(variant, OUTCROPS)).get(level(detail, width));
    }

    private static Map<String, List<BoardShape>> loadRocks() {
        Map<String, List<BoardShape>> rocks = new HashMap<>();
        for (int variant = 0; variant < BLOCKS; variant++) { load(rocks, name(true, variant)); }
        for (int variant = 0; variant < BOULDERS; variant++) {
            String key = BOULDER_NAMES[variant];
            load(rocks, key);
            rocks.put(WORN_NAMES[variant], List.of(worn(rocks.get(key).get(1))));
        }
        for (int variant = 0; variant < OUTCROPS; variant++) { load(rocks, "outcrop-" + variant); }
        return Map.copyOf(rocks);
    }

    /** One Loop subdivision pass on the closed kit before placement. Each face contributes its opposite
     * corner to the new edge point. Preserve the full relief so the crown still breaks the current. */
    private static BoardShape worn(BoardShape source) {
        var solid = source.solid();
        var points = solid.points();
        var indices = solid.indices().clone();
        // The kit parts the faces that meet in a sharp corner by a hair. Water wore that corner round: join them.
        Map<List<Long>, Integer> corners = new HashMap<>();
        for (int i = 0; i < indices.length; i++) {
            int index = indices[i];
            var p = points[index];
            indices[i] = corners.computeIfAbsent(List.of(Math.round(p.x * 1e5), Math.round(p.y * 1e5), Math.round(p.z * 1e5)),
                  key -> index);
        }
        var vertices = new Vector3[points.length];
        int[] degree = new int[points.length];
        var mid = new Vector3[indices.length];
        Map<Long, Vector3> edges = new HashMap<>();
        for (int i = 0; i < points.length; i++) { vertices[i] = new Vector3(); }
        for (int i = 0; i < indices.length; i += 3) {
            for (int j = 0; j < 3; j++) {
                int a = indices[i + j], b = indices[i + (j + 1) % 3], c = indices[i + (j + 2) % 3];
                vertices[a].add(points[b]);
                degree[a]++;
                long edge = (long) Math.min(a, b) << 32 | Math.max(a, b);
                mid[i + j] = edges.computeIfAbsent(edge, key -> points[a].cpy().add(points[b]).scl(.375f))
                      .mulAdd(points[c], .125f);
            }
        }
        var all = new ArrayList<>(edges.values());
        for (int i : corners.values()) {
            float weight = degree[i] == 3 ? .5625f : .375f;
            all.add(vertices[i].scl(weight / degree[i]).mulAdd(points[i], 1 - weight));
        }
        float bottom = Float.POSITIVE_INFINITY, top = Float.NEGATIVE_INFINITY, radius = 0, span = 0;
        for (var p : all) {
            bottom = Math.min(bottom, p.z);
            top = Math.max(top, p.z);
            radius = Math.max(radius, (float) Math.hypot(p.x, p.y));
            span = Math.max(span, Math.max(Math.abs(p.x), Math.abs(p.y)));
        }
        float scale = Math.min(solid.radius(1, 1) / radius, .5f / span);
        for (var p : all) {
            p.x *= scale;
            p.y *= scale;
            p.z = (p.z - bottom) * source.height() / (top - bottom);
        }
        var result = new ArrayList<BoardShape.Polygon>(source.polygons().size() * 4);
        for (int i = 0; i < indices.length; i += 3) {
            var face = source.polygons().get(i / 3);
            for (int j = 0; j < 3; j++) {
                result.add(facet(face, vertices[indices[i + j]], mid[i + j], mid[i + (j + 2) % 3]));
            }
            result.add(facet(face, mid[i], mid[i + 1], mid[i + 2]));
        }
        return new BoardShape(List.copyOf(result), source.height()).indexedStone();
    }

    private static BoardShape.Polygon facet(BoardShape.Polygon face, Vector3 a, Vector3 b, Vector3 c) {
        Vector3 normal = b.cpy().sub(a).crs(c.cpy().sub(a)).nor();
        return new BoardShape.Polygon(new Vector3[] { a, b, c }, normal, face.color(), face.material());
    }

    private static void load(Map<String, List<BoardShape>> rocks, String shape) {
        Map<String, BoardShape> levels = BoardShape.loadKit("rocks/" + shape);
        for (String node : levels.keySet()) {
            if (!node.matches(shape + "-lod[0-3]")) {
                throw new IllegalArgumentException("Unexpected mesh in rock " + shape + ": " + node);
            }
        }
        rocks.put(shape, MeshLod.load(shape, LEVELS, levels::get).stream().map(BoardShape::indexedStone).toList());
    }
}
