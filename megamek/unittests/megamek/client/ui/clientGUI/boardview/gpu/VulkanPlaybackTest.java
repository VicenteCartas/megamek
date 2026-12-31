/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import megamek.common.Hex;
import megamek.common.ResolvedAttack;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.planetaryConditions.Atmosphere;
import org.junit.jupiter.api.Test;

class VulkanPlaybackTest {
    /**
     * A shot that leaves the ground as it is but brings a building down waits before it lands until a board is ready on
     * which that can fall. Otherwise the building stood on after the blast, for seconds on a large map. Other shots go on.
     */
    @Test
    void aShotWaitsUntilTheBuildingItBringsDownCanFall() throws Exception {
        var at = new Coords(4, 4);
        var hexes = new Hex[64];
        java.util.Arrays.setAll(hexes, index -> new Hex(0));
        hexes[4 * 8 + 4] = new Hex(0, "building:2;bldg_elev:4;bldg_cf:40;pavement:1", "");
        var board = new Board();
        board.newData(8, 8, hexes, null);
        var gunner = UnitPlaybackFixture.unit(1, 0);
        var target = UnitPlaybackFixture.unit(2, 3);
        var scene = BoardScenes.scene(board).withUnits(List.of(gunner, target));
        var shot = UnitPlaybackFixture.attack(gunner, target, ResolvedAttack.Kind.SHOT, true);
        for (boolean falls : new boolean[] { true, false }) {
            var quiet = new BoardSource.Frame(scene, List.of(), null, List.of(), "", null, 0, "", GpuBlastCloudsTest.air(Atmosphere.STANDARD));
            var source = mock(BoardSource.class);
            when(source.takeFrame()).thenReturn(quiet, quiet.withTimeline(List.of(new BoardScene.SceneUpdate(scene),
                  falls ? UnitPlaybackTest.bringsDown(shot, at) : shot)), quiet);
            var ready = new AtomicBoolean();
            Predicate<BoardScene> atHand = wanted -> ready.get() || wanted.tiles().equals(scene.tiles());
            var timeline = new VulkanPlayback();
            for (int i = 0; i < 300; i++) { timeline.take(source, 1 / 60.0, atHand); }
            assertEquals(falls, timeline.busy());
            if (falls) {
                var waiting = timeline.playback.attacks().getFirst();
                assertTrue(waiting.seconds < waiting.contactSeconds, "It waits before it lands");
                ready.set(true);
                for (int i = 0; i < 300; i++) { timeline.take(source, 1 / 60.0, atHand); }
                assertFalse(timeline.busy());
            }
        }
    }
}
