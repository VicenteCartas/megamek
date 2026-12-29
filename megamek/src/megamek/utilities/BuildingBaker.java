/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.utilities;

import java.io.IOException;
import java.nio.file.Path;

import megamek.client.ui.boardeditor.BoardEditorSession;

/**
 * Bakes the authored buildings of board files again, as the board editor does when one is placed: their hexes, heights and
 * walkable surfaces. Run it on the boards of a building whose model has changed: {@code BuildingBaker FILE.board2...}
 */
public final class BuildingBaker {
    private BuildingBaker() { }

    public static void main(String[] files) throws IOException {
        for (String file : files) {
            var editor = new BoardEditorSession();
            editor.open(Path.of(file));
            int changed = editor.bakeBuildings();
            if (changed > 0) { editor.save(Path.of(file)); }
            System.out.println(file + ": " + changed + " hexes changed");
        }
    }
}
