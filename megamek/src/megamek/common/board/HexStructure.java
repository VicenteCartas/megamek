/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import java.io.Serializable;

/**
 * One of the two structures a hex can hold, each of which comes down by itself: its building or fuel tank, or the
 * {@code deck} over it, a bridge's span or a building's walkable surface.
 */
public record HexStructure(BoardLocation hex, boolean deck) implements Serializable {
    public HexStructure(Coords coords, int boardId, boolean deck) { this(BoardLocation.of(coords, boardId), deck); }

    public Coords coords() { return hex.coords(); }
}
