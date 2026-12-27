// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Light on a submerged surface: the water scatters daylight in every direction, so below the surface orientation and
// shadows soften with depth toward the surface's own colour under that scattered light.
vec3 submergedLight(vec3 lit, vec3 pigment, vec3 scattered, float levels) {
    return mix(lit, pigment * scattered, smoothstep(0.0, 0.8, levels) * 0.75);
}

// Washing away the fine soil lightens sand and gravel alike. Keep the bank's own colour at the waterline
// and leave the changing brightness with depth to the light passing through the water.
vec3 washedBed(vec3 pigment, float levels, float beachSand) {
    vec3 stone = dot(pigment, vec3(.2126, .7152, .0722)) * vec3(1.10, 1.0, .84);
    vec3 clean = mix(pigment, stone, mix(.25, .75, beachSand));
    return mix(pigment, clean * 1.35, smoothstep(.012, .045, levels));
}

// Use the undisturbed footprint across the waterline. Both samples move over the bed in world space.
float waterBedCaustics(sampler2DArray detail, vec2 position, mat2 footprint, float levels, float time) {
    vec2 drift = vec2(.021, .013) * time;
    float first = textureGrad(detail, vec3(position * 1.35 + drift, 0.0), footprint[0] * 1.35, footprint[1] * 1.35).a;
    float second = textureGrad(detail, vec3(position * 1.1 - drift.yx * 1.3 + .41, 0.0),
          footprint[0] * 1.1, footprint[1] * 1.1).a;
    return min(first, second) * 2.6 * exp(-levels * 1.4) * smoothstep(0.0, .05, levels);
}
