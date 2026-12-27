/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.List;
import java.util.Map;

import org.megamek.render.FloatArray;
import org.megamek.render.math.Vector3;

/** One rock of {@link BoardRocks}' kit in one ground's stone, shared by every boulder of that shape on the board. */
record VulkanBoulder(BoardScene.Surface family, String shape) {
    /** From this width a rock is close enough to a hex's own size to need its finest level. */
    private static final float WIDE = BoardRelief.metres(2.5f);

    /** The placements each level of the kit draws, by the detail levels they show at. */
    record Runs(List<Map<Integer, FloatArray>> levels) {
        Runs() {
            this(List.of(Map.of(VulkanLod.FINE, new FloatArray()),
                  Map.of(VulkanLod.NEAR, new FloatArray(), VulkanLod.NEAR | VulkanLod.FINE, new FloatArray()),
                  Map.of(VulkanLod.MIDDLE, new FloatArray()),
                  Map.of(VulkanLod.FAR | VulkanLod.MACHINES, new FloatArray())));
        }

        void add(float[] record, float width) {
            boolean wide = width >= WIDE;
            if (wide) { levels.get(0).get(VulkanLod.FINE).addAll(record); }
            levels.get(1).get(wide ? VulkanLod.NEAR : VulkanLod.NEAR | VulkanLod.FINE).addAll(record);
            levels.get(2).get(VulkanLod.MIDDLE).addAll(record);
            levels.get(3).get(VulkanLod.FAR | VulkanLod.MACHINES).addAll(record);
        }
    }

    /** The repeat of a loose rock's material over the wall's own: a piece shows less of it. */
    static final float REPEAT = 1.25f;

    VulkanModel model(VulkanModel.Material material, float scale, int level) {
        var rock = BoardRocks.levels(shape).get(level);
        var solid = rock.solid();
        // On the Moon with the film of dust mesh.frag lays over its ground and the rocks that are part of it.
        float pigment = (family == BoardScene.Surface.LUNAR ? 1.75f : 1) * pigment(BoardRelief.hash(shape.hashCode(), family.ordinal()));
        var data = new FloatArray(solid.points().length * RigidGlb.STRIDE);
        var box = solid.bounds();
        var middle = box.getCenter(new Vector3());
        float radius = 0;
        for (int i = 0; i < solid.points().length; i++) {
            var p = solid.points()[i];
            var n = solid.normals()[i];
            radius = Math.max(radius, p.dst(middle));
            data.add(p.x, p.y, p.z);
            data.add(n.x, n.y, n.z);
            data.add(pigment, pigment, pigment, family.ordinal());
            // Negative occlusion marks rock for mesh.frag (VulkanScene.terrainPoint).
            data.add(scale * REPEAT, -solid.exposure()[i] * BoardRelief.rooted(p.z / rock.height()));
        }
        var sphere = new float[] { middle.x, middle.y, middle.z, radius };
        return new VulkanModel(data.shrink(), solid.indices(), sphere, box,
              List.of(new VulkanModel.Range(0, solid.points().length, material, null)));
    }

    /** The pigment of a rock that broke off, by {@code tint} from 0 to 1. Pieces of one cliff hardly differ. */
    static float pigment(float tint) { return .92f + .16f * tint; }
}
