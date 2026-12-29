/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.awt.Font;
import java.util.List;

import megamek.client.Client;
import megamek.client.ui.clientGUI.tooltip.HexTooltip;
import megamek.common.Hex;
import megamek.common.board.Board;
import megamek.common.board.BoardConnectivityCheck;
import megamek.common.board.Coords;
import megamek.common.board.SurfaceDemo;
import megamek.common.game.Game;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Targetable;
import megamek.utilities.BoardsTagger;
import org.junit.jupiter.api.Test;

/** What the texts of a hex, of a target and of the board check say of a building's walkable surface ({@link SurfaceDemo}). */
class SurfaceTextTest {
    private static final Coords ANCHOR = new Coords(8, 8), EAST = SurfaceDemo.deck(ANCHOR).get(3);
    private final Board board = SurfaceDemo.board(18, 18, 0, ANCHOR);

    @Test void theHexLabelNamesTheSurfaceAndItsBuilding() {
        assertEquals(List.of("UPPER SURFACE\u25B25", "MEDIUM\u25B22"), labels(board.getHex(ANCHOR), ANCHOR));
        assertEquals(List.of("UPPER SURFACE\u25B28"), labels(board.getHex(EAST), EAST));
    }

    private List<String> labels(Hex hex, Coords at) {
        Font font = new Font(Font.SANS_SERIF, Font.PLAIN, 10);
        return BoardHexText.capture(at, hex, board, 1, font, font, false, true, false).stream().map(BoardHexText::text).toList();
    }

    @Test void theTooltipTellsTheSurfaceFromTheBuildingAndFromABridge() {
        Game game = new Game(); game.setBoard(board);
        Client client = mock(Client.class); when(client.getGame()).thenReturn(game);
        // In a game, and in the editor, which has no structures.
        for (Client player : new Client[] { client, null }) {
            String tip = HexTooltip.getHexTip(board.getHex(ANCHOR), player, 0);
            assertTrue(tip.toLowerCase().contains("upper surface"), tip); assertFalse(tip.contains("Bridge"), tip);
        }
        var targets = BuildingTarget.allAt(ANCHOR, board, Targetable.TYPE_BUILDING);
        assertFalse(HexTooltip.getBuildingTargetTip(targets.get(0), board).contains("Upper Surface"));
        assertTrue(HexTooltip.getBuildingTargetTip(targets.get(1), board).contains("Upper Surface"));
    }

    @Test void manySurfacesGiveABoardNoRoads() {
        var editor = SurfaceDemo.place(Board.createEmptyBoard(30, 30), new Coords(5, 8));
        for (Coords anchor : List.of(new Coords(14, 8), new Coords(23, 8))) { editor.pointer(anchor, 0, 0, false); editor.finishStroke(); }
        assertEquals(12, SurfaceDemo.decks(editor.board()).size());
        assertFalse(BoardsTagger.tagsFor(editor.board()).contains(BoardsTagger.Tags.TAG_ROADS.getName()));
    }

    @Test void theBoardCheckLooksForNoRoadAtItsRim() {
        assertEquals(List.of(), BoardConnectivityCheck.findProblems(board));
        assertEquals(List.of(), BoardConnectivityCheck.findNotes(board));
    }
}
