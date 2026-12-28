// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Keep midtones and the authored palette unchanged below the knee. Roll highlights toward white per channel.
const float KNEE = 0.6;

// The film response of every lit surface (BoardAtmosphere.Lighting.contrast and split), in stops of luminance below SHADE.
// The contrast deepens the shades. The darkest, below DEEP, are lifted again: the slope in the shadow of a hill keeps its
// ground. The split tone cools the shades, at the luminance of a grey surface.
const float SHADE = 0.3, DEEP = -1.25, LIFT = .7;
const vec3 COOL = vec3(-.204, .011, .488);
float shadeStops(vec3 light) { return log2(max(dot(light, vec3(.2126, .7152, .0722) / SHADE), 1e-3)); }
float shadeGain(float stops, float contrast) {
    return contrast * (clamp(stops, DEEP, 0.0) - LIFT * clamp(stops - DEEP, -5.6, 0.0));
}
vec3 coolShade(float stops, float split) { return 1.0 + COOL * (split * clamp(.04 - .7 * stops, 0.0, 1.0)); }
vec3 developed(vec3 light, float contrast, float split) {
    float stops = shadeStops(light), gain = shadeGain(stops, contrast);
    return light * coolShade(stops + gain, split) * exp2(gain);
}
// Exact for grey, within a few percent for the colours of the ground.
vec3 undeveloped(vec3 light, float contrast, float split) {
    float stops = shadeStops(light);
    float deep = (stops - (1.0 + LIFT) * contrast * DEEP) / (1.0 - LIFT * contrast);
    float gain = shadeGain(deep < DEEP ? deep : stops / (1.0 + contrast), contrast);
    return light / (coolShade(stops, split) * exp2(gain));
}

vec3 shoulder(vec3 c) {
    c = max(c, vec3(0.0));
    if (all(lessThanEqual(c, vec3(KNEE)))) return c;
    return min(c, vec3(KNEE)) + (1.0 - KNEE) * (1.0 - exp(-max(c - KNEE, vec3(0.0)) / (1.0 - KNEE)));
}

// Undo the shoulder in linear space. A quantized white sample must still return a finite radiance.
vec3 inverseShoulder(vec3 target) {
    if (all(lessThanEqual(target, vec3(KNEE)))) return target;
    vec3 above = vec3(KNEE) - (1.0 - KNEE) * log(max((1.0 - target) / (1.0 - KNEE), vec3(1e-7)));
    return mix(target, above, step(vec3(KNEE), target));
}
