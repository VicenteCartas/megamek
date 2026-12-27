// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// VulkanScene.groundRanges stores a pair of adjacent vector offsets for a one-based hex ID.
// Both the soil and the grass planting pass use these records, including across chunk seams.
ivec2 groundRange(float directory, uint owner) {
    int base = int(directory) * 4;
    int at = base + int(owner);
    return base + 4 * ivec2(intBitsToFloat(u_surfaceData[at - 1]), intBitsToFloat(u_surfaceData[at]));
}

vec4 groundRecord(int at) {
    return intBitsToFloat(ivec4(u_surfaceData[at], u_surfaceData[at + 1], u_surfaceData[at + 2], u_surfaceData[at + 3]));
}

// Distance in metres to a real building wall or court kerb in this ground cell.
float foundationDistance(uint owner, vec2 p) {
    if (u_wallDirectory < 0.0 || owner == 0u) { return 2.0; }
    ivec2 range = groundRange(u_wallDirectory, owner);
    float nearest = 4.0;
    for (int i = range.x; i < range.y; i += 4) {
        vec4 edge = groundRecord(i);
        vec2 q = p - edge.xy, span = edge.zw - edge.xy;
        q -= span * clamp(dot(q, span) / dot(span, span), 0.0, 1.0);
        nearest = min(nearest, dot(q, q));
    }
    return sqrt(nearest);
}

// The share of the ground beside a slab that creeps over its rim, that ground's slot in u_terrain and its family, then
// the thin dust or dirt that traffic and wind carry further in. Lobes a few metres wide reach in over a metre and leave
// a ragged seam between them.
vec4 kerbCreep(uint owner, vec2 p) {
    if (u_kerbDirectory < 0.0 || owner == 0u) { return vec4(0.0); }
    ivec2 range = groundRange(u_kerbDirectory, owner);
    float nearest = 81.0;
    vec2 ground = vec2(0.0);
    for (int i = range.x; i < range.y; i += 8) {
        vec4 edge = groundRecord(i);
        vec2 q = p - edge.xy, span = edge.zw - edge.xy;
        q -= span * clamp(dot(q, span) / dot(span, span), 0.0, 1.0);
        float d2 = dot(q, q);
        if (d2 < nearest) { nearest = d2; ground = groundRecord(i + 4).xy; }
    }
    if (nearest >= 81.0) { return vec4(0.0); }
    float lobes = .56 * biomeNoise(p / 3.7 + 11.0) + .29 * biomeNoise(p / 1.1 - 5.0) + .15 * biomeNoise(p / .31);
    float reach = 2.6 * smoothstep(.30, .82, lobes) + .7 * biomeNoise(p / .83 + 2.0);
    float far = sqrt(nearest);
    float drift = .46 * biomeNoise(p / 5.7 - 3.0) + .32 * biomeNoise(p / 1.7 + 19.0) + .22 * biomeNoise(p / .29);
    float dust = (1.0 - smoothstep(0.0, 9.0, far)) * smoothstep(.27 + .045 * far, .57 + .045 * far, drift);
    return vec4(1.0 - smoothstep(.72 * reach, reach + .08, far), ground, dust);
}

float foundationWear(float distanceToWall, vec2 p) {
    if (distanceToWall >= 1.65) { return 0.0; }
    float wear = .58 * biomeNoise(p / 2.4) + .42 * biomeNoise(p / .45);
    return 1.0 - smoothstep(.08, .30 + 1.35 * smoothstep(.18, .82, wear), distanceToWall);
}

// Share of woodland floor, then the contact shade directly around the trunks.
// Height keeps a tree above the lip from painting the ground at the foot of a cliff.
vec2 woodlandCover(uint owner, vec3 point, float up) {
    if (u_rootDirectory < 0.0 || owner == 0u || up <= .60) { return vec2(0.0); }
    ivec2 range = groundRange(u_rootDirectory, owner);
    float sky = 1.0, trunk = 1.0;
    for (int i = range.x; i < range.y; i += 4) {
        vec4 root = groundRecord(i);
        vec3 delta = point - root.xyz;
        float d2 = dot(delta, delta);
        // Taper each crown to zero before combining it with its neighbours.
        float crown = max(0.0, 1.0 - d2 * root.w * root.w);
        sky *= 1.0 - crown * crown;
        trunk = min(trunk, d2);
    }
    if (sky >= 1.0) { return vec2(0.0); }
    float drift = .46 * biomeNoise(point.xy / 1.6) + .54 * biomeNoise(point.xy / .34 + 13.0);
    float shade = 1.0 - smoothstep(.07, .95, trunk);
    float cover = 1.0 - sky;
    float litter = mix(cover * cover, 1.0 - sky * sky, smoothstep(.21, .85, drift));
    return vec2(litter, shade) * smoothstep(.60, .89, up);
}
