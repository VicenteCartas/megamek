/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Quaternion;
import org.megamek.render.math.Vector3;

/** A structure's fall as the terrain sees it: standing until it gives way, lying until the rubble shows, then gone. */
class FallFormTest {
    @Test
    void aTreeTurnsAtItsFootWhenTheFrontReachesItsTrunk() {
        var form = new FallForm();
        var slot = new float[FallForm.MOTION_FLOATS];
        slot[7] = 30;
        slot[8] = 2;
        slot[11] = .01f;
        var trunk = new Matrix4().setToTranslation(50, 0, 0);
        form.uproot(slot, trunk);
        assertFalse(form.topple(.5f));
        assertTrue(form.topple(1.5f));
        assertEquals(new Vector3(50, 0, 0), form.position);
        var crown = form.turn.transform(new Vector3(0, 0, 30));
        assertTrue(crown.x > 26 && crown.z < 5);
        var held = new Quaternion(form.turn);
        assertTrue(form.topple(2 + FallForm.SINK_SECONDS));
        assertTrue(form.position.z < -20);
        assertTrue(form.topple(1.5f));
        assertEquals(held, form.turn);
    }

    @Test
    void mirroredPieceRetainsItsPivotAndReplaysItsFlight() {
        var form = new FallForm();
        var pose = new Matrix4().setToTranslation(12, -7, 30).rotateRad(Vector3.Z, .7f).scale(1.5f, -1.5f, 1.2f);
        var box = new BoundingBox(new Vector3(-3, 1, 11), new Vector3(9, 3, 29));
        form.place(pose, box);
        assertEquals(new Vector3(3, 2, 20).mul(pose), form.centre);
        form.board(FallForm.GRAVITY, 0, 0);
        float[] slot = { 0, FallForm.BLAST, .6f, .3f, 0, 0, 0, 90, 3, 0, 0, .01f };
        form.start(slot);
        assertTrue(form.begins >= .01f * Math.hypot(form.centre.x, form.centre.y));
        assertFalse(form.at(form.begins));
        float clock = form.begins + .8f * form.landing;
        assertTrue(form.at(clock));
        var middle = new Vector3(form.position);
        var rotation = new Quaternion(form.turn);
        assertTrue(form.at(4));
        assertTrue(form.scale < .01f);
        form.start(slot);
        assertTrue(form.at(clock));
        assertEquals(middle, form.position);
        assertEquals(rotation, form.turn);
        assertEquals(1, form.scale);
    }

    /** A blast's front breaks a tower into lumps of some storeys, and each goes as one before it falls to pieces. */
    @Test
    void aBlastBreaksATowerIntoLumpsAndAllOfItIsDownInTime() {
        float level = BoardGeometry.level(), roof = 12 * level;
        var box = new BoundingBox(new Vector3(-.2f * level, -.02f * level, -.5f * level), new Vector3(.2f * level, .02f * level, .5f * level));
        float sinks = FallForm.settleTime(roof, FallForm.GRAVITY, false) + FallForm.REST_SECONDS;
        float[] slot = { 0, FallForm.BLAST, 1.5f, 0, 0, 0, 0, roof, sinks, -500, 0, 0 };
        var panels = new ArrayList<FallForm>();
        for (int i = 0; i < 12 * 48; i++) {
            float angle = (float) Math.PI * (i % 48) / 24;
            var form = new FallForm();
            form.board(FallForm.GRAVITY, 0, 0);
            form.place(new Matrix4().setToTranslation(2 * level * (float) Math.cos(angle), 2 * level * (float) Math.sin(angle), (i / 48 + .5f) * level), box);
            form.start(slot);
            panels.add(form);
            assertTrue(form.begins >= 0 && form.begins <= 1.2f * FallForm.RELEASE_SPAN);
            assertTrue(form.at(sinks));
            assertEquals(1, form.scale);
            assertTrue(form.position.z < 2.5f * level, "At rest on the pile: " + form.position.z / level);
        }
        var starts = panels.stream().map(form -> form.begins).distinct().toList();
        assertTrue(starts.size() > 2 && starts.size() < 12, starts.size() + " lumps of one storey or more");
        int held = 0;
        for (var first : panels) {
            for (var second : panels) {
                if (first == second || first.begins != second.begins || first.centre.z < 6 * level || second.centre.z < 6 * level) { continue; }
                float time = first.begins + .08f;
                assertTrue(first.at(time) && second.at(time));
                assertEquals(first.centre.dst(second.centre), first.position.dst(second.position), .01f * level);
                held++;
            }
        }
        assertTrue(held > 100);
    }

    /** The ground floor has nowhere to fall and must not stay as an empty box, nor a tower's floors as a row of walls. */
    @Test
    void storeysAreCrushedAndNeverStandOnTheirSide() {
        float level = BoardGeometry.level(), roof = 6 * level;
        float sinks = FallForm.settleTime(roof, FallForm.GRAVITY, false) + FallForm.REST_SECONDS;
        for (int storeys : new int[] { 1, 6 }) {
            for (int site = 0; site < 40; site++) {
                var form = new FallForm();
                form.board(FallForm.GRAVITY, 0, 0);
                form.place(new Matrix4().setToTranslation(500 + site, 0, 0), new BoundingBox(new Vector3(-level, -level, 0), new Vector3(level, level, storeys * level)));
                form.start(new float[] { 0, FallForm.BLAST, 3, 0, 500 + site, 0, 0, roof, sinks, 0, 0, 0 });
                assertTrue(form.at(sinks));
                assertTrue(storeys * level * form.upright < 1.6f * level, storeys + " storeys are left " + storeys * form.upright + " high");
                assertTrue(Math.abs(form.turn.transform(new Vector3(0, 0, 1)).z) > .85f, "They lie on top of one another");
            }
        }
    }

    @Test
    void eachStoreySettlesOnItsFlattestSideBeforeSinkingEvenWithZeroGravity() {
        var box = new BoundingBox(new Vector3(-6, -1, -4), new Vector3(6, 1, 4));
        for (float gravity : new float[] { FallForm.GRAVITY, 0 }) {
            var form = new FallForm();
            form.board(gravity, 0, 0);
            float sinks = FallForm.settleTime(90, gravity, false) + FallForm.REST_SECONDS;
            float[] slot = { 0, 0, 0, 0, 0, 0, 0, 90, sinks, 0, 0, 0 };
            for (int floor = 0; floor < 3; floor++) {
                form.place(new Matrix4().setToTranslation(4 * floor, -3, 20 + 30 * floor), box);
                form.start(slot);
                assertTrue(form.at(sinks));
                assertEquals(1, form.scale);
                assertTrue(form.position.z > .9f && form.position.z < 12);
                assertEquals(1, Math.abs(form.turn.transform(new Vector3(0, 1, 0)).z), .01f);
                assertTrue(form.at(sinks + FallForm.SINK_SECONDS));
                assertTrue(form.position.z < 0);
                assertTrue(form.scale < .01f);
            }
        }
    }
}
