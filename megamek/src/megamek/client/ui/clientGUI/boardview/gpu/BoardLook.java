/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import megamek.client.ui.clientGUI.GUIPreferences;

/**
 * How the 3D board looks: Neutral shows its light as it is, Cinematic as a film camera records it. A matter of taste,
 * not of quality. The two rows of numbers here are the only difference between them.
 */
enum BoardLook {
    NEUTRAL("Neutral",
          new Air(new float[] { .11f, .2f, .36f }, new float[] { .86f, 1, 1.22f }, .3f, .1f),
          new Film(.6f, 1, 1.35f, 1.05f, 1, 0, 0, 1, .22f, 1.4f, 0),
          new Night(1, 0, new float[] { .72f, .9f, 1.2f }, 1, 0), 0),
    CINEMATIC("Cinematic",
          new Air(new float[] { .07f, .21f, .5f }, new float[] { .8f, 1, 1.36f }, .28f, .05f),
          new Film(.26f, .93f, 1.8f, 1, 2.5f, .45f, 1, .67f, .62f, .7f, 1),
          new Night(.94f, .5f, new float[] { .66f, .9f, 1.3f }, 1.3f, 1.6f), .45f);

    /** What the board shows until the player chooses. */
    static final BoardLook DEFAULT = CINEMATIC;

    /**
     * The sunlight. {@code extinction}: optical depth per air mass of red, green and blue, Rayleigh scattering plus light
     * dust, by which a sinking sun dims, warms and reddens. {@code sky}: the day sky's fill, cooler than the sun as shade
     * is outdoors. It falls to the share {@code horizon} at sunset, and takes the share {@code glow} of the horizon's
     * warmth at dawn and dusk.
     */
    record Air(float[] extinction, float[] sky, float horizon, float glow) { }

    /**
     * The response ({@code developed} in tone-curve.glsl) to the day's light: exposure, deeper shades, cooler shades. It
     * sets in between the daylights {@code dusk} and {@code day}.
     *
     * @param gain      exposure against the light itself
     * @param snowGain  the same with snow in the frame, which burns out first
     * @param snow      how much of the frame a share of snow counts for, and {@code sand} a share of sand
     * @param lowSun    share of the light that level ground loses under a low sun which the exposure makes up for
     * @param glare     share of the extra exposure that glare and solar flares get
     * @param contrast  how much deeper the shades are
     * @param lift      how far the darkest shades rise again, against the contrast
     * @param split     how cool the shades are
     */
    record Film(float dusk, float day, float gain, float snowGain, float snow, float sand, float lowSun, float glare,
          float contrast, float lift, float split) { }

    /**
     * @param gain  exposure against the levels that every look starts from
     * @param moon  the share of the night sky's light that also moves into the moonlight: deeper shadows, brighter edges,
     *              with level ground as bright as before
     * @param rods  the hue dim surfaces take
     * @param lamps the light of lamps and lit windows against what they were made for
     * @param glow  the share of it that spreads in the camera. Fires and weapons glow in every look
     */
    record Night(float gain, float moon, float[] rods, float lamps, float glow) { }

    private final String label;
    private final Air air;
    private final Film film;
    private final Night night;
    private final float backcloth;

    BoardLook(String label, Air air, Film film, Night night, float backcloth) {
        this.label = label;
        this.air = air;
        this.film = film;
        this.night = night;
        this.backcloth = backcloth;
    }

    Air air() { return air; }
    Film film() { return film; }
    Night night() { return night; }

    /** How much darker and greyer the space behind the board is than the sky it stands for. 0 shows the sky's own blue. */
    float backcloth() { return backcloth; }

    /** The saved choice. */
    static BoardLook saved(GUIPreferences preferences) {
        for (var look : values()) {
            if (look.name().equalsIgnoreCase(preferences.getBoardLook())) { return look; }
        }
        return DEFAULT;
    }

    @Override
    public String toString() { return label; }
}
