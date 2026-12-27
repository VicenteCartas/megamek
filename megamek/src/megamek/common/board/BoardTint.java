/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import java.io.Serializable;
import java.util.Locale;

/**
 * The colours a whole board's natural ground and clear water are tinted with: sRGB {@code #rrggbb} values, or null
 * where they keep their own. Middle grey ({@code #808080}) changes nothing; a lighter tint lightens, a darker one
 * darkens. Appearance only: no rule reads it.
 */
public record BoardTint(String terrain, String water) implements Serializable {
    public static final BoardTint NONE = new BoardTint(null, null);

    public BoardTint {
        terrain = colour(terrain);
        water = colour(water);
    }

    private static String colour(String value) {
        if (value == null) { return null; }
        String colour = value.toLowerCase(Locale.ROOT);
        if (!colour.matches("#[0-9a-f]{6}")) { throw new IllegalArgumentException("A tint is #rrggbb: " + value); }
        return colour;
    }
}
