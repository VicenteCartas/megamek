#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The shadow of the blast clouds, laid into the map of the sunlight the weather's clouds let through (cloud-field.glsl),
// so that everything on the board that knows the one shadow knows the other.
layout(local_size_x = 8, local_size_y = 8) in;
// SMOKE_CLOUD
layout(binding = 5) uniform sampler3D u_live;
layout(binding = 12, rgba8) uniform image2D field;
layout(push_constant) uniform Map { vec4 u_bounds; vec3 u_slope; };
void main() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy), size = imageSize(field);
    if (any(greaterThanEqual(pixel, size))) return;
    vec2 at = u_bounds.xy + (vec2(pixel) + .5) / vec2(size) * u_bounds.zw;
    float sum = 0.0;
    for (int k = 0; k < u_clouds; k++) {
        Cloud c = clouds[k];
        if (int(c.slot.w) == SETTLED) continue;
        float rise = c.box.y * c.speeds.w / c.at.w / 14.0;
        for (int i = 0; i < 14; i++) {
            float z = c.at.z + (float(i) + .5) * rise;
            vec3 u = boxed(c, place(c, vec3(at - (u_slope.z - z) * u_slope.xy, z)));
            if (any(greaterThan(abs(u.xy - .5), vec2(.5)))) continue;
            sum += textureLod(u_live, cell(c, u), 0.0).r * c.look.x * c.drift.w * rise * c.at.w;
        }
    }
    if (sum < .01) return;
    vec4 light = imageLoad(field, pixel);
    imageStore(field, pixel, vec4(light.r * exp(-.7 * sum * length(vec3(u_slope.xy, 1.0))), light.gba));
}
