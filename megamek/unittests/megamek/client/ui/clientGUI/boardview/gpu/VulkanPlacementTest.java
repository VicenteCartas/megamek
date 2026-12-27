/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.megamek.render.InstancePass.INSTANCE_FLOATS;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.megamek.render.math.Matrix4;

class VulkanPlacementTest {
    @Test
    void editorConsumesObjectTagsWithoutChangingAdjacentBoulders() {
        var records = new float[2 * INSTANCE_FLOATS];
        records[8] = 1;
        records[12] = -(1 << 24);
        records[13] = 1;
        // The boulder's second column looks like the same object on a route.
        var boulder = new Matrix4();
        boulder.val[Matrix4.M21] = .25f;
        boulder.val[Matrix4.M02] = -.5f;
        VulkanPlacement.place(records, INSTANCE_FLOATS, boulder);
        records[INSTANCE_FLOATS + 13] = 1;
        var expected = records.clone();
        expected[8] = 0;

        var editor = new VulkanEditorInstances();
        editor.index(BoardScenes.scene(BoardScene.Surface.LUNAR), records, List.of("tower"), new VulkanTrees(), null);

        assertTrue(editor.contains("tower"));
        assertArrayEquals(expected, records);
    }

    @Test
    void affinePosePreservesOwnerPowerDissolveAndNeighbouringPieces() {
        var poses = new float[3 * INSTANCE_FLOATS];
        Arrays.fill(poses, 42);
        int at = INSTANCE_FLOATS;
        poses[at + 12] = -10;
        var pose = new Matrix4().setToTranslation(3, -5, 7).scale(2, -2, 4);
        VulkanPlacement.place(poses, at, pose);
        for (int i = 0; i < poses.length; i++) {
            if (i < at || i >= at + INSTANCE_FLOATS) { assertEquals(42, poses[i]); }
        }
        assertEquals(3, poses[at]);
        assertEquals(-5, poses[at + 1]);
        assertEquals(7, poses[at + 2]);
        assertEquals(2, poses[at + 3]);
        assertEquals(42, poses[at + 7]);
        assertEquals(-2, poses[at + 8]);
        assertTrue(VulkanPlacement.fullPose(poses[at + 12]));
        assertEquals(42, poses[at + 13]);
        assertEquals(4, poses[at + 14]);
        assertEquals(42, poses[at + 15]);
        float paint = poses[at + 12];
        VulkanPlacement.place(poses, at, pose);
        assertEquals(paint, poses[at + 12]);
    }
}
