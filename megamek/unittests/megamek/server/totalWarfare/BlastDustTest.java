/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.Vector;

import megamek.common.Player;
import megamek.common.SpecialHexDisplay;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.enums.GamePhase;
import megamek.common.net.packets.Packet;
import megamek.common.weapons.handlers.DamageFalloff;
import org.junit.jupiter.api.Test;

/** What a blast leaves for the board's picture: one saved record at its centre, never an icon. */
class BlastDustTest {
    private static List<SpecialHexDisplay> blasts(Board board, Coords at) {
        return board.getSpecialHexDisplay(at).stream().filter(one -> one.getType() == SpecialHexDisplay.Type.BLAST).toList();
    }

    @Test void everyGroundBlastLeavesItsReachAndRoundAndIsSavedWithTheBoard() throws Exception {
        var manager = new TWGameManager() {
            @Override public void send(Packet packet) { }
        };
        Board board = Board.createEmptyBoard(27, 27);
        manager.getGame().setBoard(board);
        var player = new Player(0, "test");
        manager.getGame().addPlayer(0, player);
        manager.getGame().setRoundCount(3);
        var nuke = new Coords(13, 13);
        manager.doNuclearExplosion(nuke, 10000, 1000, 10, 0, new Vector<>());
        var shell = new Coords(3, 3);
        var falloff = new DamageFalloff();
        falloff.damage = 20;
        falloff.falloff = 10;
        falloff.radius = 1;
        manager.artilleryDamageArea(shell, 0, null, -1, null, falloff, false, 0, new Vector<>(), false);
        var flak = new Coords(20, 3);
        manager.artilleryDamageArea(flak, 0, null, -1, null, falloff, true, 5, new Vector<>(), false);
        var orbital = new Coords(20, 22);
        manager.doOrbitalBombardment(orbital, 100, 4);
        assertEquals(1, blasts(board, nuke).size());
        assertEquals(10, blasts(board, nuke).getFirst().getReach());
        assertEquals(3, blasts(board, nuke).getFirst().getRound());
        assertEquals(4, blasts(board, orbital).getFirst().getReach());
        assertEquals(1, blasts(board, shell).getFirst().getReach());
        assertTrue(blasts(board, flak).isEmpty(), "A burst in the air raises no dust");

        var bytes = new ByteArrayOutputStream();
        try (var out = new ObjectOutputStream(bytes)) { out.writeObject(board); }
        Board loaded;
        try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) { loaded = (Board) in.readObject(); }
        var kept = blasts(loaded, nuke).getFirst();
        assertEquals(10, kept.getReach());
        assertFalse(kept.isObscured(player), "Everyone gets it, a player who connects later included");
        assertFalse(kept.drawNow(GamePhase.FIRING, 3, player, null), "It is never drawn as a marker");
    }
}
