/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import megamek.client.ui.boardeditor.BoardEditorSession;
import megamek.client.ui.boardeditor.BoardEditorSession.Action;
import megamek.client.ui.boardeditor.BoardEditorSession.Command;
import megamek.common.Hex;
import megamek.common.units.Terrains;

/**
 * The demo building with a walkable deck (mm-data {@code tools/buildings/debug_surface.py}), placed on a board by the
 * editor: a base of two levels in the anchor's hex, a tower of four northwest of it, and a deck 5, 7, 7 and 8 levels up
 * over the anchor and the three hexes east of it.
 */
public final class SurfaceDemo {
    public static final String ASSET = "buildings/debug/debug-surface";

    private SurfaceDemo() { }

    public static Coords tower(Coords anchor) { return anchor.translated(5); }

    /** The deck's hexes, from its lowest to its highest. */
    public static List<Coords> deck(Coords anchor) {
        return List.of(anchor, anchor.translated(1), anchor.translated(2), anchor.translated(1).translated(2));
    }

    public static Map<Coords, Integer> deckHeights(Coords anchor) {
        var deck = deck(anchor);
        return Map.of(deck.get(0), 5, deck.get(1), 7, deck.get(2), 7, deck.get(3), 8);
    }

    public static BoardEditorSession place(Board board, Coords anchor) {
        var editor = new BoardEditorSession();
        editor.open(board, null);
        editor.command(new Command(Action.ASSET, ASSET), null);
        editor.pointer(anchor, 0, 0, false);
        editor.finishStroke();
        return editor;
    }

    /** A board of {@code width} by {@code height} hexes at {@code level} with the demo at the anchor, its game structures built. */
    public static Board board(int width, int height, int level, Coords anchor) {
        Board flat = Board.createEmptyBoard(width, height);
        for (int x = 0; x < width; x++) { for (int y = 0; y < height; y++) { flat.getHex(x, y).setLevel(level); } }
        return playable(place(flat, anchor).board());
    }

    /** A copy of an editor's board as a game gets it. */
    public static Board playable(Board board) {
        Board copy = megamek.common.util.BoardUtilities.resize(board, 0, 0, 0, 0);
        copy.closeOffBoardBuildingExits();
        copy.newData(copy.getWidth(), copy.getHeight(), hexes(copy), null);
        return copy;
    }

    private static Hex[] hexes(Board board) {
        Hex[] result = new Hex[board.getWidth() * board.getHeight()];
        for (int i = 0; i < result.length; i++) { result[i] = board.getHex(i % board.getWidth(), i / board.getWidth()); }
        return result;
    }

    /** The heights of the board's surface decks over their ground. */
    public static Map<Coords, Integer> decks(Board board) {
        Map<Coords, Integer> result = new LinkedHashMap<>();
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Hex hex = board.getHex(x, y);
                if (hex.hasSurfaceDeck()) { result.put(new Coords(x, y), hex.terrainLevel(Terrains.BRIDGE_ELEV)); }
            }
        }
        return result;
    }
}
