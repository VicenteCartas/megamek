/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview;

import jakarta.annotation.Nullable;
import megamek.common.board.Coords;

/**
 * Immutable presentation of an already-visible point marker. Elevation is its absolute support height.
 *
 * @param density the density of the minefields in the hex, for a {@link Kind#MINEFIELD} marker, or how many hexes the
 *                blast reached, for a {@link Kind#BLAST_DUST} one; {@code 0} otherwise
 * @param driftTo where the round aimed at this hex came down, for a {@link Kind#ARTILLERY_DRIFT} marker; {@code null}
 *                otherwise
 * @param age     the rounds since the blast, for a {@link Kind#BLAST_DUST} marker; {@code 0} otherwise
 */
public record BoardMarker(Kind kind, Coords coords, float elevation, int rgb, String label, int density,
      @Nullable Coords driftTo, int age) {
    public enum Kind {
        SENSOR_CONTACT(0xE63D3D), COLLAPSE_WARNING(0xFFCC42), MINEFIELD(0xF0BB42),
        DEMOLITION_CHARGE(0xEF7750), ARTILLERY_INCOMING(0xF36B58), ARTILLERY_TARGET(0xEAA654),
        ARTILLERY_ADJUSTED(0x6CC5F2), ARTILLERY_AUTO_HIT(0x85DA85), ORBITAL_INCOMING(0xCE8EF2),
        NUKE_INCOMING(0xF7D54B), OBJECTIVE(0x81B9FA), PLAYER_NOTE(0xEFE5B1),
        FLARE(0xFFF1A0), SAW_CLEARING(0xBCC8D5), BRIDGE_REPAIRED(0xE19623),
        BRIDGE_BUILD(0xE7B862), FORTIFY_BUILD(0xD2BC81), RUBBLE_CLEAR(0xBDB1A3), DUG_IN(0xB1C18D),
        TAGGED(0xFF2A2A),
        /** An artillery round that missed: drawn as a line from the hex it was aimed at to where it came down. */
        ARTILLERY_DRIFT(0xFFBF00),
        /** The dust and smoke of an earlier blast that still hangs over the board: a cloud, never a symbol. */
        BLAST_DUST(0xB0A088);

        private final int rgb;

        Kind(int rgb) {
            this.rgb = rgb;
        }

        public int rgb() {
            return rgb;
        }
    }

    /** How many rounds the dust of a blast that reached so many hexes stays in sight, the blast's own included. */
    public static int dustRounds(int reach) { return reach >= 8 ? 4 : reach >= 4 ? 3 : reach >= 2 ? 2 : 1; }

    public BoardMarker {
        label = label == null ? "" : label;
        rgb &= 0xFFFFFF;
    }

    public BoardMarker(Kind kind, Coords coords, float elevation, int rgb, String label, int density) {
        this(kind, coords, elevation, rgb, label, density, null, 0);
    }

    public BoardMarker(Kind kind, Coords coords, float elevation, int rgb, String label) {
        this(kind, coords, elevation, rgb, label, 0);
    }

    public BoardMarker(Kind kind, Coords coords, float elevation) {
        this(kind, coords, elevation, kind.rgb(), "");
    }
}
