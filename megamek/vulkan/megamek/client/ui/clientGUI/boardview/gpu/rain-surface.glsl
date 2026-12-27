// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Wet pigment: a susceptible fraction takes one additional internal scattering event.
// This cheap two-path approximation acts on linear pigment, not incoming light or the water-film BRDF.
// Susceptibility is an artistic material estimate, not a measured porosity or a gamma-space conversion.
vec3 wetAlbedo(vec3 dry, float absorption) {
    return dry * (1.0 - clamp(absorption, 0.0, 1.0) * (1.0 - clamp(dry, 0.0, 1.0)));
}

#if !defined(COVER_PASS) && !defined(IMPOSTOR_PASS)
// Shared by puddles and horizontal water. No scene capture, marching, or per-drop geometry.
layout(binding=11) uniform sampler2DArray u_surfaceNoise;
#define rainNoiseAt(uv) vec3(uv, 0.0)
#define u_rainTime u_levelClock

// Derivatives of position in hex widths. Fade a pattern of so many cells a hex on the most foreshortened axis first.
float rainRippleDetail(vec2 dx, vec2 dy, float cells) {
    float pixels = inversesqrt(max(1e-10, max(dot(dx, dx), dot(dy, dy)))) / cells;
    return clamp((pixels - 7.0) / 15.0, 0.0, 1.0);
}
const int RAIN_IMPACT_LAYERS = 6;
const float RAIN_RING_CELLS = 11.0; // Across a hex's width.

// The existing response measures surface water retention: loose absorbent ground retains less film.
float groundAbsorption(float wet, float response) {
    return clamp(wet, 0.0, 1.0) * mix(.5, .25, clamp(response, 0.0, 1.0));
}

// Absorbent peat is already dark. Only its remaining dry fraction takes pigment and a water film.
float rainCoating(float wet, float response, float damp, out float saturated, out float retention) {
    saturated = smoothstep(0.0, .28, damp);
    retention = mix(1.0, .15, saturated);
    return wet * max(0.0, response);
}

vec3 rainHash(vec3 value) {
    value = fract(value * vec3(0.1031, 0.1030, 0.0973));
    value += dot(value, value.yxz + 33.33);
    return fract((value.xxy + value.yzz) * value.zyx);
}

// XY is the surface slope; Z is the signed crest, used for subtle refractive contrast on open water.
vec3 rainRippleField(vec2 position, vec2 dx, vec2 dy) {
    float detail = rainRippleDetail(dx, dy, RAIN_RING_CELLS);
    if (detail <= 0.0 || u_wetness <= 0.0) return vec3(0.0);
    vec3 result = vec3(0.0);
    // Six independently staggered layers. A ring spreads to some seventy centimetres before it fades.
    for (int layer = 0; layer < RAIN_IMPACT_LAYERS; layer++) {
        vec2 point = position * RAIN_RING_CELLS + vec2(0.7549, 0.5698) * float(layer);
        vec2 cell = floor(point);
        vec3 seed = rainHash(vec3(cell, float(layer) + 7.0));
        float cycle = u_rainTime * mix(0.8, 1.5, u_wetness) + seed.z;
        float age = fract(cycle);
        vec3 impact = rainHash(vec3(cell + float(layer) * 19.19, floor(cycle)));
        if (impact.z > u_wetness) continue;
        vec2 delta = fract(point) - (0.32 + impact.xy * 0.36);
        float distance = length(delta);
        float front = distance - age * mix(0.21, 0.26, u_wetness);
        float envelope = (1.0 - smoothstep(0.02, 0.065, abs(front)))
              * smoothstep(0.0, 0.12, age) * (1.0 - smoothstep(0.65, 1.0, age));
        float wave = sin(front * 75.0) * envelope;
        result += vec3(delta / max(distance, 0.001) * wave * mix(0.16, 0.28, u_wetness), wave);
    }
    return result * detail;
}

float puddleNoise(vec2 uv) {
    // The Vulkan noise layer has one level. Coverage and wetness branches can differ within a quad.
    return textureLod(u_surfaceNoise, rainNoiseAt(uv), 0.0).r;
}

// Suspended silt of the local soil hides the bottom of a pool within a hand's depth.
vec3 siltyWater(vec3 bed, vec3 soil, float depth) {
    vec3 silt = mix(vec3(1.0), soil / max(dot(soil, vec3(.2126, .7152, .0722)), .02), .62) * vec3(.058, .062, .056);
    return mix(bed * .8, silt * mix(1.12, .74, smoothstep(.12, .45, depth)), smoothstep(0.0, .22, depth));
}

float rainPuddle(vec2 position, float wet, float response) {
    // Broad basins keep a stable shape as rain enlarges their edges and joins nearby patches.
    // Unevenness a few metres wide frays them.
    float field = puddleNoise(position / 72.0) * 0.75 + puddleNoise(position / 24.0 + 0.37) * 0.25
          + (puddleNoise(position / 5.3 + 0.61) - 0.5) * 0.16;
    float threshold = mix(0.80, 0.34, wet * mix(0.35, 1.0, response));
    return smoothstep(threshold, threshold + 0.08, field) * wet;
}
#endif
