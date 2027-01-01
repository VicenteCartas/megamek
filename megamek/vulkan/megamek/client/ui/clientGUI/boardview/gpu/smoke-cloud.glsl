// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// A cloud of smoke, dust and fire on the board. Its shape comes from a recorded flow (smoke-fill.glsl) and stands in one
// slot of the live volumes for this frame. Shaders think in the recording's metres; `at.w` turns world units into them.
// What a cloud is (slot.w): a front's low sheet of dust, the carpet that a round's bomblets lift, earth thrown up without air, a
// shell's burst, the cloud of a strike, dust that has settled into a layer.
// How far off a carpet's cell can tell its bomblet, in metres, and the age at which that one's burst has fallen back.
const float TUFT = 10.0, AGED = 1.6;
const int FRONT = 0, CARPET = 1, CURTAIN = 2, SHELL = 3, STRIKE = 4, SETTLED = 5, MOST = 16;
struct Cloud {
    vec4 at;     // the foot of the cloud in the world, recorded metres per world unit
    vec4 box;    // half width and height of the live box, cosine and sine of the cloud's turn
    vec4 slot;   // first cell of its slot; what it is
    vec4 size;   // cells of its slot, seed
    vec4 grid;   // the recording's cells across and up, tiles in a row, first of the two moments in the table of speeds; a carpet: its first bomblet, how many, whether there is air
    vec4 keys;   // the layers of the two recorded moments, and in 1024ths the tile at which each begins there, the share of the later one, seconds from the first to now; settled: how far the wind has moved the lumps, how much ash lies on water
    vec4 boxes;  // half width and height of each moment's box; settled: height of the even part, height over which it thins above
    vec4 speeds; // metres a second of a full value in each moment's table, seconds from now to the later one, how much taller than recorded it stands; settled: how many columns smoulder in it and how they lean
    vec4 drift;  // the wind's push at the height in z, in metres; opacity
    vec4 look;   // extinction per metre, how far the detail eats in, detail per metre, step in metres
    vec4 smoke;  // colour of what the fire made, how much hotter than recorded it burns; a front: how far it has run, how closed its sheet is, how thin its rim, 1 where its rim is torn into tongues; other dust and earth: its clock, how evenly its billows are shaded; settled: how much soot hangs over ground zero
    vec4 dust;   // a colour the dust of the ground leans to, how far
    vec4 fire;   // how far burning fuel has died down, how much longer a charge flashes than a small shell's or how torn a collapse's dust is, its clock
};
layout(std430, binding = 0) readonly buffer Clouds {
    mat4 u_pixelToWorld;
    vec4 u_sun;        // towards the light, height of a level in the world
    vec4 u_sunlight;   // on a face turned to it, metres per world unit
    vec4 u_sky;        // from above, clouds in use
    vec4 u_bounce;     // from the ground
    vec4 u_ground;     // corner of the map of the ground's dust and level, 1 / its size (its second half lies above it)
    vec4 u_fire;       // the brightest fireball: its middle in the world, 1 / the distance its light reaches
    vec4 u_firelight;  // its colour and power
    Cloud clouds[MOST];
    vec4 u_bomblets[];  // where each comes down in its cloud's metres, its size, when
};
#define u_clouds int(u_sky.w)
const vec3 ATLAS = vec3(LIVE_WIDTH, LIVE_WIDTH, LIVE_DEPTH);

// How far from anything a place may be told to lie, in cells; the light's fourth value counts up to it.
const float FAR = 24.0;

// Fire of fuel or an explosion, whose lumps are finer than those of a nuclear strike.
bool boils(Cloud c) { return int(c.slot.w) == STRIKE && c.look.z > .016; }

float drifted(Cloud c, float height) { float k = clamp(height / c.drift.z, 0.0, 1.6); return k * (.25 + .75 * k); }

// The volume of lumps repeats itself, and along the flat ground that would show; on a slant through it nothing comes back.
vec3 aslant(vec3 at) { return vec3(at.xy, at.z + dot(at.xy, vec2(.382, .236))); }

// World to the recording's metres: sideways about the foot, up from the ground.
vec3 place(Cloud c, vec3 world) {
    vec3 p = (world - c.at.xyz) * c.at.w;
    p.z /= c.speeds.w;
    p.xy -= c.drift.xy * drifted(c, p.z);
    return vec3(p.x * c.box.z + p.y * c.box.w, p.y * c.box.z - p.x * c.box.w, p.z);
}

vec3 placed(Cloud c, vec3 way) {
    return vec3(way.x * c.box.z + way.y * c.box.w, way.y * c.box.z - way.x * c.box.w, way.z);
}

// Where a place lies in the cloud's box, 0 to 1 on each side.
vec3 boxed(Cloud c, vec3 p) { return vec3(p.xy / (2.0 * c.box.x) + .5, p.z / c.box.y); }

vec3 cell(Cloud c, vec3 u) { return (c.slot.xyz + clamp(u * c.size.xyz, vec3(.5), c.size.xyz - .5)) / ATLAS; }
