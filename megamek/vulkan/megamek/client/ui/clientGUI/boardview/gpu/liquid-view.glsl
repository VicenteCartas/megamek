// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
layout(set=1,binding=0) uniform sampler2D u_scene;
layout(set=1,binding=1) uniform sampler2D u_depth;

// Decode the RGBA8 snapshot before applying absorption. Bound saturated channels at the white code's
// lower edge so the inverse shoulder cannot amplify quantization into bright streaks under the surface.
vec3 incidentRadiance(vec3 display) {
    vec3 light = inverseShoulder(toLinear(min(display, vec3(254.51 / 255.0))));
    return undeveloped(light, u_contrast, u_lift) / u_illumination[1].w;
}

// The light from below at a pixel, and how much of the pixel is a unit, which unit.frag marks in the snapshot's alpha.
vec3 incident(vec2 pixel, out float unit) {
    vec4 below = textureLod(u_scene, pixel / vec2(textureSize(u_scene, 0)), 0.0);
    unit = max(0.0, 1.0 - abs((1.0 - below.a) * 255.0 - 1.0));
    return incidentRadiance(below.rgb);
}
vec3 incident(vec2 pixel) {
    float unit;
    return incident(pixel, unit);
}

// Project travel along the eye ray onto the undisturbed surface normal, in levels.
float submergedDepth(vec3 V, float plane, float z, float incidence) {
    float travel = (plane - z) / dot(V, waterDepthGradient(z));
    return incidence * travel / u_boardScale.y;
}

// Vertical depth to the opaque surface behind this pixel along the eye ray.
float submergedDepth(vec3 V, float z) { return submergedDepth(V, gl_FragCoord.z, z, V.z); }
