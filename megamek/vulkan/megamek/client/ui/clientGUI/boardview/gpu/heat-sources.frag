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
    float threshold = toDisplay(shoulder(vec3(HEAT_FLOOR * exposure))).r;
    // The free words of the mask's options: the exposed light from which lamps, fire and weapons glow, and their share.
    float lampFloor = u_fovEdge, lamps = u_dimmedDesaturation;
    float dimmest = lamps > 0.0 ? toDisplay(shoulder(vec3(lampFloor))).r : 1.0;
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
                light = min(light, vec3(LAMP_LIMIT));
                // Film spreads the warm part of a lamp's light furthest: its halo is deeper than the lamp.
                light *= mix(vec3(1.0), HALO, clamp(light.r / max(light.b, .001) - 1.0, 0.0, 1.0));
                weight = max(weight, lamps * smoothstep(lampFloor, 2.0 * lampFloor, max(light.r, max(light.g, light.b))));
            }
            sum += light * (weight * visibility * src.a);
        }
    }
    outColor = vec4(sum * (1.0 / 16.0), 1.0);
}
