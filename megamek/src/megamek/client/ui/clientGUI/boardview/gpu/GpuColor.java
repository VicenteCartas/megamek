/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.Arrays;

import megamek.common.board.BoardTint;
import org.megamek.render.math.Color;

/** Exact sRGB input/output boundaries; matches color-space.glsl. Alpha and material data are never transformed. */
final class GpuColor {
    private static final float MIDDLE_GREY = linear(128 / 255f);

    private GpuColor() { }

    static float linear(float display) {
        float c = Math.max(0, display);
        return c <= .04045f ? c / 12.92f : (float) Math.pow((c + .055f) / 1.055f, 2.4);
    }

    static float display(float linear) {
        float c = Math.max(0, linear);
        return c <= .0031308f ? c * 12.92f : 1.055f * (float) Math.pow(c, 1 / 2.4) - .055f;
    }

    /** Quantize a filtered channel. Only the RGB channels of a colour texture need sRGB encoding. */
    static byte quantize(float value, boolean srgb) {
        return (byte) Math.round(Math.clamp(srgb ? display(value) : value, 0f, 1f) * 255);
    }

    /** The linear gains of a board's tints on its ground, then on its water, four floats each: one for middle grey. */
    static float[] gains(BoardTint tint) {
        float[] gains = new float[8];
        Arrays.fill(gains, 1);
        for (int i = 0; i < 2; i++) {
            String colour = i == 0 ? tint.terrain() : tint.water();
            if (colour == null) { continue; }
            Color linear = linear(Color.valueOf(colour));
            gains[4 * i] = linear.r / MIDDLE_GREY;
            gains[4 * i + 1] = linear.g / MIDDLE_GREY;
            gains[4 * i + 2] = linear.b / MIDDLE_GREY;
        }
        return gains;
    }

    static Color linear(Color display) {
        Color result = linear(display.r, display.g, display.b);
        result.a = display.a;
        return result;
    }

    /** {@code color} at another opacity. */
    static Color alpha(Color color, float opacity) {
        return new Color(color.r, color.g, color.b, opacity);
    }

    static Color linear(float r, float g, float b) {
        Color result = new Color();
        result.r = linear(r);
        result.g = linear(g);
        result.b = linear(b);
        result.a = 1;
        return result;
    }
}
