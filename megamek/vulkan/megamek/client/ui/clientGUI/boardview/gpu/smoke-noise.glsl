#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The billows' detail, once per session: a tiling volume of round lumps on lumps (one minus the distance to the nearest
// of scattered points), coarse in red and fine in green.
layout(local_size_x = 8, local_size_y = 8, local_size_z = 8) in;
layout(binding = 8, rgba8) uniform writeonly image3D detail;

vec3 scatter(ivec3 c, int cells) {
    c = ((c % cells) + cells) % cells;
    uvec3 h = uvec3(c) * uvec3(1597334673u, 3812015801u, 2798796415u);
    uint n = (h.x ^ h.y ^ h.z) * 1597334673u;
    n ^= n >> 15; n *= 2246822519u; n ^= n >> 13;
    return vec3(n & 1023u, n >> 10 & 1023u, n >> 20 & 1023u) / 1023.0;
}

float lumps(vec3 u, int cells) {
    vec3 p = u * float(cells);
    ivec3 base = ivec3(floor(p));
    float nearest = 9.0;
    for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        ivec3 at = base + ivec3(x, y, z);
        vec3 d = vec3(at) + scatter(at, cells) - p;
        nearest = min(nearest, dot(d, d));
    }
    return clamp(1.0 - sqrt(nearest), 0.0, 1.0);
}

void main() {
    ivec3 i = ivec3(gl_GlobalInvocationID);
    vec3 u = (vec3(i) + .5) / vec3(imageSize(detail));
    float a = lumps(u, 4), b = lumps(u + .13, 8), c = lumps(u + .37, 16), d = lumps(u + .71, 28);
    imageStore(detail, i, vec4(a * .56 + b * .29 + c * .15, b * .5 + c * .31 + d * .19, 0.0, 0.0));
}
