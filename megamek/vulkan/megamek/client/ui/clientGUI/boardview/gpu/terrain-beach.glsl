// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// VulkanScene.beachEdges: centre in metres, water level, and in w the edge's slope (-1, 0 or 1). 2 marks the sea's sandy
// floor, 4 plus the slope one of its edges against another bed (TerrainShore.appendFloor), and 8 plus the slope the shore
// of a wet hex, which has no beach.
int beachFirst;
float u_beachShoreCount;
// How far the sea's sandy floor covers the bed here, set by beachCover.
float beachFloor;

void loadBeach(uint owner) {
    u_beachShoreCount = 0.0;
    if (owner == 0u || u_beachMaterial.x < 0.0) { return; }
    ivec2 range = groundRange(u_beachDirectory, owner);
    beachFirst = range.x;
    u_beachShoreCount = float((range.y - range.x) / 4);
}

// A beach can climb a quarter level over its 12 m reach on gentle ground: metres of reach a level of rise takes.
const float BEACH_CLIMB = 48.0;

// Offset from a shoreline segment in metres, including the rise away from its water level.
vec3 beachOffset(vec2 point, float level, vec4 edge) {
    const float halfHeight = 7.5 * BOARD_HEX.y / BOARD_HEX.x;
    bool horizontal = edge.w == 0.0;
    vec2 span = vec2(horizontal ? 7.5 : 3.75, edge.w * halfHeight);
    float scale = horizontal ? 1.0 / (7.5 * 7.5) : 1.0 / (3.75 * 3.75 + halfHeight * halfHeight);
    vec2 offset = point - edge.xy;
    offset -= span * clamp(dot(offset, span) * scale, -1.0, 1.0);
    return vec3(offset, (level - edge.z) * BEACH_CLIMB);
}

float sandOnSlope(float up) {
    return smoothstep(.25, .78, up);
}

// X is the dry margin (also for meadow roots), Y the broader fade into loose sand or river gravel. Z is how far a
// steep bank behind the beach is a dune face: sand, not soil, lies bare between its turf. It covers the foot (X) and
// thins out into the grass on the way up.
vec3 beachCover(vec2 point, float level, float up) {
    const float limit = 12.0;
    float nearest = 1e6, across = 1e6, rise = 0.0, border = 1e6, wet = 1e6;
    beachFloor = 0.0;
    for (int i = 0; i < int(u_beachShoreCount + .5); i++) {
        vec4 edge = groundRecord(beachFirst + 4 * i);
        if (edge.w > 6.5) {
            edge.w -= 8.0;
            vec3 bog = beachOffset(point, level, edge);
            wet = min(wet, dot(bog, bog));
            continue;
        }
        if (edge.w > 1.5) {
            // It thins out within 11 m of an edge.
            edge.w -= 4.0;
            vec2 side = beachOffset(point, level, edge).xy;
            if (edge.w > -1.5) { border = min(border, dot(side, side)); }
            beachFloor = smoothstep(0.0, 11.0, sqrt(border));
            continue;
        }
        vec3 offset = beachOffset(point, level, edge);
        nearest = min(nearest, dot(offset, offset));
        float plan = dot(offset.xy, offset.xy);
        if (plan < across) { across = plan; rise = offset.z / BEACH_CLIMB; }
    }
    // The sand narrows to nothing towards a wet hex's shore, so a beach between two of them is a crescent.
    float room = smoothstep(0.0, 5.0, sqrt(wet) - sqrt(nearest));
    if (nearest <= 1.0 && room == 1.0) return vec3(1.0, 1.0, 0.0) * sandOnSlope(up);
    // The rounded foot of the bank belongs to it, however gently it starts.
    float gentle = .13 * (1.0 - smoothstep(.15, .50, rise));
    float dune = (1.0 - smoothstep(.74 + gentle, .86 + gentle, up)) * (1.0 - smoothstep(10.0, 14.0, sqrt(across)))
          * (1.0 - smoothstep(1.0, 1.3, rise)) * room;
    if (nearest >= limit * limit && dune <= 0.0) return vec3(0.0);
    float distance = sqrt(nearest);
    // A narrow rim along some shores opens into a broad beach along others, over a few hexes, and meanders on land.
    // Over loose SAND the fine grain gives way to wind ripples across a wider band.
    // The same broad fade rounds the end of the sandy shelf into the river's pebbles.
    float broad = smoothstep(.28, .72, biomeNoise(point / 75.0 + 5.0));
    float reach = mix(1.8, 6.5, broad) + 2.0 * biomeNoise(point / 8.0) + biomeNoise(point / 3.0 + 17.0);
    // Turf ends in tufts and tongues over the sand, with single blades of ground between them.
    float tufts = 3.0 * (biomeNoise(point / 1.3 - 3.0) - .5) + 1.5 * (biomeNoise(point / .47 + 9.0) - .5);
    reach = mix(-1.0, reach + tufts, room);
    float soft = mix(.45, .85, broad);
    float margin = 1.0 - smoothstep(reach - soft, reach + soft, distance);
    float drift = room * (1.0 - smoothstep(3.5, limit, distance));
    float climb = 1.0 - smoothstep(-.3, .3, rise - mix(.18, .38, broad) - .16 * tufts);
    return vec3(max(margin * sandOnSlope(up), climb * dune), drift * sandOnSlope(up), dune);
}

float beachShelf(float depth, vec2 fields) {
    return 1.0 - smoothstep(.25, .6, depth + (dot(fields, vec2(.35, .65)) - .5) * .15);
}

// Open sand keeps a common wind direction across hex edges. Perturb the phase
// of the broad drifts in metres without bending or stretching the scanned grain.
// Sand collects on a long windward face with a shorter, steeper lee.
vec2 sandDrifts(vec2 p, vec3 fields, float dry, float footprint, float grain, inout vec3 tone) {
    float strength = dry * (1.0 - smoothstep(.28, .82, footprint));
    if (strength <= 0.0) { return vec2(0.0); }
    const vec2 wind = vec2(.2249, .9744);
    float phase = 2.22 * dot(wind, p) + dot(fields, vec3(6.8, 1.5, 4.7))
          + 4.87 * biomeNoise(p * .094) + .63 * biomeNoise(p * .42);
    strength *= 1.37 + .77 * fields.x;
    float crest = sin(phase);
    float trough = smoothstep(.22, 1.0, -crest + (.5 - grain) * 1.5);
    tone *= 1.0 + strength * (.081 - .29 * trough);
    return -.26 * wind * (strength * cos(phase) * (.9 + crest * .62));
}
