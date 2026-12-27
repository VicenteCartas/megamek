// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Keep midtones and the authored palette unchanged below the knee. Roll highlights toward white per channel.
const float KNEE = 0.6;

// The daylight contrast (BoardAtmosphere.Lighting.contrast) deepens the shades below this luminance. The darkest, under
// the second share of it, are lifted again: the slope in the shadow of a hill keeps its ground.
const float SHADE = 0.3, DEEP_SHADE = .42, LIFT = 1.4;
float shadeGain(float shade, float contrast) {
    return pow(clamp(shade, DEEP_SHADE, 1.0), contrast) * pow(clamp(shade / DEEP_SHADE, .02, 1.0), -LIFT * contrast);
}
float shadeGain(vec3 light, float contrast) {
    return shadeGain(dot(light, vec3(.2126, .7152, .0722)) / SHADE, contrast);
}
float inverseShadeGain(vec3 shaded, float contrast) {
    float shade = max(dot(shaded, vec3(.2126, .7152, .0722)) / SHADE, 1e-5);
    float deep = pow(shade * pow(DEEP_SHADE, -(1.0 + LIFT) * contrast), 1.0 / (1.0 - LIFT * contrast));
    return 1.0 / shadeGain(deep < DEEP_SHADE ? deep : pow(shade, 1.0 / (1.0 + contrast)), contrast);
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
