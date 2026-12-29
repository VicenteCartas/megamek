/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.clientGUI.boardview.gpu.GpuTestSupport.onSwing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import megamek.client.ui.clientGUI.boardview.gpu.GpuMovePlan.Mode;
import megamek.client.ui.clientGUI.boardview.gpu.GpuMovePlan.Snapshot;
import megamek.common.Hex;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.board.HexAppearance;
import megamek.common.enums.BasementType;
import megamek.common.units.BuildingTerrain;
import megamek.common.units.Terrains;
import org.junit.jupiter.api.Test;

/** What a click plans where a building's walkable surface lies over a roof and over open ground: the pointed height decides. */
class GpuSurfaceMoveTest {
    /** From north to south: open ground, the surface over open ground, the surface over a base of two levels, a hill of two levels. */
    private static final Coords BASE = GpuMovementFixture.START, DECK = BASE.translated(0), NORTH = DECK.translated(0), SOUTH = BASE.translated(3);

    /** The fixture's Mek (walk 3, jump 3) at the hex and elevation. */
    private static GpuMovePlan plan(GpuMovementFixture moving, Coords at, int elevation, int facing) throws Exception {
        onSwing(() -> {
            Board board = moving.board.game.getBoard();
            String deck = "bridge:2:63;bridge_elev:5;bridge_cf:60";
            for (var entry : Map.of(BASE, "building:2:0;bldg_elev:2;bldg_cf:60;bldg_basement_type:1;" + deck, DECK, deck, NORTH, "", SOUTH, "").entrySet()) {
                Hex hex = new Hex(entry.getKey().equals(SOUTH) ? 5 : 3, entry.getValue(), "");
                if (hex.hasBridge()) { hex.setAppearance(Map.of("bridge", HexAppearance.SURFACE_DECK)); }
                board.setHex(entry.getKey(), hex);
            }
            board.addBuildingToBoard(new BuildingTerrain(BASE, board, Terrains.BUILDING, BasementType.NONE));
            for (Coords coords : List.of(BASE, DECK)) {
                if (board.getBridgeAt(coords) == null) { board.addBuildingToBoard(new BuildingTerrain(coords, board, Terrains.BRIDGE, BasementType.NONE)); }
            }
            moving.unit.setPosition(at); moving.unit.setElevation(elevation); moving.unit.setFacing(facing); moving.unit.setSecondaryFacing(facing);
            moving.display.selectEntity(moving.unit.getId());
            return null;
        });
        moving.board.panel = moving.display;
        shown(moving);
        return moving.board.source.moves();
    }

    private static Snapshot shown(GpuMovementFixture moving) throws Exception {
        for (int pass = 0; pass < 3; pass++) { onSwing(() -> null); }
        return onSwing(() -> { moving.board.source.refresh(); return moving.board.source.takeFrame().panels().move(); });
    }

    private static float z(int elevation) { return (3 + elevation) * BoardGeometry.level(); }

    @Test void walkingOnTheSurfaceAndBeneathIt() throws Exception {
        try (var moving = GpuMovementFixture.create()) {
            plan(moving, BASE, 5, 0).planTo(DECK, 0, false, z(5));
            assertEquals(8, shown(moving).route().getLast().level(), "From deck to deck");
            assertTrue(shown(moving).legal());
        }
        for (int pointed : new int[] { 5, 0 }) {
            // The surface is out of reach from the ground: a click on it leads beneath, as a click on the ground does.
            try (var moving = GpuMovementFixture.create()) {
                plan(moving, NORTH, 0, 3).planTo(DECK, 0, false, z(pointed));
                assertEquals(3, shown(moving).route().getLast().level(), "Pointed at elevation " + pointed);
                assertTrue(shown(moving).legal());
            }
        }
    }

    @Test void jumpingOntoTheSurfaceAndToWhatIsBeneathIt() throws Exception {
        for (int pointed : new int[] { 5, 0 }) {
            // The surface over the roof is closed: from there a jump leads beneath, whatever is pointed at.
            try (var moving = GpuMovementFixture.create()) {
                GpuMovePlan plan = plan(moving, BASE, 2, 0);
                plan.setMode(Mode.JUMP);
                shown(moving);
                plan.planTo(DECK, 0, false, z(pointed));
                assertEquals(3, shown(moving).route().getLast().level(), "From the roof, pointed at elevation " + pointed);
                assertTrue(shown(moving).legal());
            }
        }
        for (int pointed : new int[] { 5, 2 }) {
            // From the hill: up onto the surface over the base, or onto the base's roof beneath it.
            try (var moving = GpuMovementFixture.create()) {
                GpuMovePlan plan = plan(moving, SOUTH, 0, 0);
                plan.setMode(Mode.JUMP);
                shown(moving);
                plan.planTo(BASE, 0, false, z(pointed));
                assertEquals(3 + pointed, shown(moving).route().getLast().level(), "From the hill to elevation " + pointed);
                assertTrue(shown(moving).legal());
            }
        }
    }
}
