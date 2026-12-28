// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
#version 450
#define BOARD_HEX_ONLY
layout(binding=2) uniform sampler2D u_color;
layout(binding=3) uniform sampler2D u_depth;
layout(location=0) out vec4 outColor;

// FIELD_OF_VIEW
// HEAT_RADIANCE

const vec3 HALO = vec3(1.15, .8, .45);

void main() {
    ivec2 first = ivec2(gl_FragCoord.xy) * 4;
    ivec2 size = textureSize(u_color, 0);
    vec3 sum = vec3(0.0);
    // Test each visible source before downsampling. Interpolation in encoded RGB would wash out hot cracks,
    // and even a single hidden texel must not illuminate its neighbours across the LOS boundary.
    // At night the meter can exceed the maximum light recoverable from RGBA8. Preserve clipped warm
    // emitters at full weight there. Even the next red code (254) is below the knee of this selection.
    float exposure = clamp(u_fovOptions.x, 0.0001, inverseShoulder(vec3(1.0)).r / HEAT_FULL);
    // Without lava on the board nothing passes for it.
    float threshold = u_fovOptions.x > 0.0 ? toDisplay(shoulder(vec3(HEAT_FLOOR * exposure))).r : 2.0;
    // The free words of the mask's options: the exposed light from which things glow, the share of lamps and lit windows,
    // and that of everything else as bright: fire, weapons and explosions. mesh.frag marks lamps and lava in the alpha.
    float glowFloor = u_fovEdge, lamps = u_dimmedDesaturation, fire = u_fovOptions.y;
    float dimmest = fire > 0.0 ? toDisplay(shoulder(vec3(glowFloor))).r : 1.0;
    // Most of the screen is cool and dark. Four gathers see a channel of all sixteen pixels. Heat is red, a lamp any colour.
    float hottest = 0.0, brightest = 0.0;
    for (int i = 0; i < 4; i++) {
        vec2 at = (vec2(first) + vec2(1 + 2 * (i & 1), 1 + (i & 2))) / vec2(size);
        vec4 red = textureGather(u_color, at), peak = red;
        if (fire > 0.0) { peak = max(red, max(textureGather(u_color, at, 1), textureGather(u_color, at, 2))); }
        hottest = max(hottest, max(max(red.x, red.y), max(red.z, red.w)));
        brightest = max(brightest, max(max(peak.x, peak.y), max(peak.z, peak.w)));
    }
    if (hottest < threshold && brightest <= dimmest) {
        outColor = vec4(sum, 1.0);
        return;
    }
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            ivec2 pixel = min(first + ivec2(x, y), size - 1);
            float visibility = 1.0;
            if (u_fovSize.x > 0.0) {
                vec2 uv = (vec2(pixel) + 0.5) / vec2(size);
                visibility = fovHeatTransmission(uv, texelFetch(u_depth, pixel, 0).r);
            }
            vec4 src = texelFetch(u_color, pixel, 0);
            // Near-white sky and daylight highlights may have only their red channel rounded up to 255.
            bool hot = src.r >= threshold && min(src.g, src.b) < 0.98;
            float peak = max(src.r, max(src.g, src.b));
            if (!hot && peak <= dimmest || visibility <= 0.0) continue;
            vec3 light = inverseShoulder(toLinear(src.rgb));
            float weight = hot ? heatWeight(light / exposure) : 0.0;
            if (peak > dimmest) {
                float brightest = max(light.r, max(light.g, light.b));
                light *= min(1.0, LAMP_LIMIT / brightest);
                // Film spreads the warm part of a lamp's light furthest: its halo is deeper than the lamp.
                light *= mix(vec3(1.0), HALO, clamp(light.r / max(light.b, .001) - 1.0, 0.0, 1.0));
                float mark = round((1.0 - src.a) * 255.0);
                float share = mark == 3.0 ? 0.0 : mark == 2.0 ? lamps : fire;
                weight = max(weight, share * smoothstep(glowFloor, 2.0 * glowFloor, brightest));
            }
            sum += light * (weight * visibility * src.a);
        }
    }
    outColor = vec4(sum * (1.0 / 16.0), 1.0);
}
