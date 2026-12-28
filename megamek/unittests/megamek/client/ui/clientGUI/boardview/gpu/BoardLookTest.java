/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import megamek.client.ui.clientGUI.GUIPreferences;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.Color;

/** Neutral shows the board's light as it is, Cinematic as a film does, and the player's choice outlasts the session. */
class BoardLookTest {
    private static final BoardAtmosphere.Settings CLEAR_DAY = new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0);
    private static final BoardAtmosphere.Settings NIGHT = new BoardAtmosphere.Settings(3, 0, 0, 2, 0, 0);

    private static BoardAtmosphere.Lighting light(BoardAtmosphere.Settings settings, BoardLook look) {
        return BoardAtmosphere.lighting(settings, BoardAtmosphere.MOONLIGHT_SHADOW_CONTRAST,
              BoardAtmosphere.DEFAULT_TAINT_STRENGTH, look);
    }

    private static float[] rgb(Color color) { return new float[] { color.r, color.g, color.b }; }

    @Test
    void onAClearDayNeutralHandsOverTheLightThatTheMaterialsWereMadeFor() {
        var day = light(CLEAR_DAY, BoardLook.NEUTRAL);
        assertArrayEquals(new float[] { .9068f, .8478f, .7444f }, rgb(day.direct()), .0002f);
        assertArrayEquals(new float[] { .1665f, .1986f, .2509f }, rgb(day.ambient()), .0002f);
        assertEquals(1.385f, day.exposure(0) * day.filmGain(0, 0), .0005f);
        assertEquals(1.05f, day.filmGain(1, 0), .0001f, "On snow");
        assertEquals(.22f, day.contrast(0), .0001f);
        assertEquals(0, day.split(0, 0));
        var night = light(NIGHT, BoardLook.NEUTRAL);
        assertEquals(1, night.filmGain(0, 0));
        assertEquals(1, night.filmGain(1, 0));
        assertEquals(0, GpuAtmosphere.lampGlow(night, 1), "Only lava glows");
        var sky = BoardAtmosphere.skyPalette(CLEAR_DAY, 1, false);
        assertArrayEquals(rgb(sky.sky()), rgb(sky.backcloth(BoardLook.NEUTRAL.backcloth()).sky()));
    }

    @Test
    void cinematicExposesTheSameDayLikeAFilm() {
        var neutral = light(CLEAR_DAY, BoardLook.NEUTRAL);
        var film = light(CLEAR_DAY, BoardLook.CINEMATIC);
        assertTrue(film.exposure(0) * film.filmGain(0, 0) > 1.2f * neutral.exposure(0) * neutral.filmGain(0, 0));
        assertTrue(film.contrast(0) > 2 * neutral.contrast(0));
        assertTrue(film.split(0, 0) > .9f, "Cool shades");
        assertTrue(film.ambient().b / film.ambient().r > 1.1f * neutral.ambient().b / neutral.ambient().r, "A bluer sky");
        assertTrue(GpuAtmosphere.lampGlow(light(NIGHT, BoardLook.CINEMATIC), 0) > 1);
    }

    @Test
    void theChoiceIsStoredApartFromTheQuality() {
        var preferences = GUIPreferences.getInstance();
        String look = preferences.getBoardLook(), quality = preferences.getBoardQuality();
        try {
            preferences.setBoardLook("");
            assertEquals(BoardLook.DEFAULT, BoardDisplaySettings.capture(preferences).look());
            for (var choice : BoardLook.values()) {
                preferences.setBoardLook(choice.name());
                assertEquals(choice, BoardDisplaySettings.capture(preferences).look());
                assertEquals(quality, preferences.getBoardQuality());
            }
        } finally {
            preferences.setBoardLook(look);
        }
    }
}
