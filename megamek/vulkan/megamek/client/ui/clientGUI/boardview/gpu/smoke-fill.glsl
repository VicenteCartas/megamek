#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// One frame of a recorded cloud. Two recorded moments are carried along the flow to the present and joined there, so
// the picture moves between them instead of fading from one into the other.
layout(local_size_x = 8, local_size_y = 8, local_size_z = 8) in;
// SMOKE_CLOUD
layout(binding = 3, rgba8) uniform writeonly image3D live;
layout(binding = 1) uniform sampler2DArray u_moments;
layout(binding = 2) uniform sampler2DArray u_flow;
layout(binding = 7) uniform sampler3D u_detail;
layout(push_constant) uniform Which { int u_index; };

// Density, share of dust and heat are layers of their own. A layer's fraction tells where among its tiles the moment begins.
vec4 slice(Cloud c, float layer, vec2 u, float z) {
    float across = c.grid.x, row = c.grid.z;
    z += fract(layer) * 1024.0;
    layer = floor(layer);
    vec2 tile = vec2(mod(z, row), floor(z / row));
    vec3 at = vec3((tile * across + clamp(u * across, .5, across - .5)) / float(MOMENT_SIDE), layer);
    if (int(c.slot.w) != STRIKE) return vec4(textureLod(u_moments, at, 0.0).r, 1.0, 0.0, 1.0);
    return vec4(textureLod(u_moments, at, 0.0).r, textureLod(u_moments, at + vec3(0.0, 0.0, 1.0), 0.0).r,
          textureLod(u_moments, at + vec3(0.0, 0.0, 2.0), 0.0).r, 1.0);
}

vec4 moment(Cloud c, float layer, vec2 box, vec3 p) {
    vec3 u = vec3(p.xy / (2.0 * box.x) + .5, p.z / box.y);
    if (any(greaterThan(abs(u - .5), vec3(.5)))) return vec4(0.0);
    float most = c.grid.y - 1.0, z = clamp(u.z * c.grid.y - .5, 0.0, most), low = floor(z);
    return mix(slice(c, layer, u.xy, low), slice(c, layer, u.xy, min(low + 1.0, most)), z - low);
}

vec2 flow(float at, vec2 box, float speed, vec2 place) {
    return (textureLod(u_flow, vec3(place / box, at), 0.0).rg * 255.0 - 128.0) / 127.0 * speed;
}

vec3 carry(vec3 p, vec2 speed, float seconds) {
    float r = length(p.xy);
    return vec3(p.xy * (max(r + speed.x * seconds, 0.0) / max(r, .001)), max(p.z + speed.y * seconds, .01));
}

// A round's bomblets, each worked out from where it came down: dust that spreads until all of it is one low carpet. Beside that every
// cell knows the bomblet that rules it, how far off and how old, for the burst of earth that the rays draw there (smoke-march.glsl).
vec4 carpet(Cloud c, vec3 p) {
    float dust = 0.0, room = 0.0, most = 1e-6;
    vec3 burst = vec3(TUFT, TUFT, AGED);
    int first = int(c.grid.x), last = first + int(c.grid.y);
    for (int k = first; k < last; k++) {
        vec4 b = u_bomblets[k];
        float t = c.smoke.x - b.w;
        vec2 off = p.xy - b.xy;
        float away = dot(off, off);
        if (t <= 0.0 || away > 300.0) continue;
        float spread = (1.3 + 2.9 * sqrt(t)) * b.z, low = (.7 + .8 * sqrt(t)) * b.z * (.7 + exp(-3.0 * away / (spread * spread)));
        dust += c.grid.z * exp(-away / (spread * spread) - p.z / low - t / 3.4) * smoothstep(.35, 1.3, t);
        // Too small to throw up more than dust.
        if (b.z < .5) continue;
        // Room for the burst itself, too thin to be seen.
        room = max(room, .07 * exp(-away / 40.0) * (1.0 - smoothstep(9.0, 12.0, p.z)) * (1.0 - smoothstep(.8, AGED, t)));
        float rules = exp(-away / 12.0 - 2.0 * t);
        if (rules > most) { most = rules; burst = vec3(off, t); }
    }
    // It lies in torn heaps, not in an even sheet.
    float heaps = .5 * textureLod(u_detail, vec3(p.xy / 34.0, p.z / 20.0) + c.size.w, 0.0).r + .5 * textureLod(u_detail, p / 13.0 + c.size.w, 0.0).r;
    return vec4(1.0 - exp(-room - dust * smoothstep(.38, .64, heaps)), clamp(burst.xy / TUFT * .5 + .5, 0.0, 1.0), min(burst.z / AGED, 1.0));
}

void main() {
    Cloud c = clouds[u_index];
    int kind = int(c.slot.w);
    ivec3 i = ivec3(gl_GlobalInvocationID);
    if (any(greaterThanEqual(vec3(i), c.size.xyz))) return;
    vec3 u = (vec3(i) + .5) / c.size.xyz;
    vec3 p = vec3((u.xy - .5) * 2.0 * c.box.x, u.z * c.box.y);
    if (kind == CARPET) {
        imageStore(live, ivec3(c.slot.xyz) + i, carpet(c, p));
        return;
    }
    bool front = kind == FRONT, torn = front && c.smoke.w > .5;
    if (front || kind == CURTAIN) {
        // Its rim frays: it runs a little ahead of the recorded one, here and there in a lobe. A torn one runs out in winding
        // tongues of uneven reach.
        vec2 away = p.xy;
        if (torn) away += 110.0 * (vec2(textureLod(u_detail, vec3(p.xy / 300.0 + vec2(c.size.w, 0.0), .2), 0.0).r, textureLod(u_detail, vec3(p.xy / 300.0 + vec2(0.0, c.size.w), .7), 0.0).r) - .46);
        away /= max(length(away), .001);
        if (torn) p.xy /= .62 + .43 * smoothstep(.25, .7, textureLod(u_detail, vec3(away * .3 + c.size.w, c.size.w), 0.0).r)
              + .27 * smoothstep(.25, .7, textureLod(u_detail, vec3(away * .95 + vec2(c.size.w, 0.0), c.size.w + .4), 0.0).r);
        else p.xy /= 1.04 + .14 * smoothstep(.3, .7, textureLod(u_detail, vec3(away * .33 + c.size.w, c.size.w), 0.0).r);
    }
    else if (kind == STRIKE) {
        // Lumps of a tenth of the cloud, which grow with it, break up what the recording has too round.
        vec3 v = u * vec3(2.4, 2.4, 1.2 * c.box.y / c.box.x) + c.size.w;
        p += (vec3(textureLod(u_detail, v, 0.0).r, textureLod(u_detail, v + .37, 0.0).r, textureLod(u_detail, v + .71, 0.0).r) - .46) * .17 * c.box.x;
        // Its stem is ragged: rags half as wide as itself stand out of it and gaps cut in.
        if (!boils(c)) p.xy *= 1.0 - 1.9 * (1.0 - smoothstep(.4, .56, u.z)) * (1.0 - smoothstep(.5, .95, length(p.xy) / c.box.x)) * (textureLod(u_detail, vec3(p.xy / 150.0, p.z / 210.0) + c.size.w, 0.0).r - .46);
        p.z = max(p.z, .01);
    }
    vec2 place = vec2(length(p.xy), p.z);
    vec2 speed = mix(flow(c.grid.w, c.boxes.xy, c.speeds.x, place), flow(c.grid.w + 1.0, c.boxes.zw, c.speeds.y, place), c.keys.z);
    vec4 before = moment(c, c.keys.x, c.boxes.xy, carry(p, speed, -c.keys.w));
    vec4 after = moment(c, c.keys.y, c.boxes.zw, carry(p, speed, c.speeds.z));
    vec4 now = mix(before, after, c.keys.z);
    if (kind == STRIKE || kind == SHELL) {
        // The recorded flow runs on past its box. The cloud ends before that, in lumps, or the box's sides would stand in it as straight edges.
        float rim = .98 - .45 * textureLod(u_detail, u * vec3(1.5, 1.5, 1.5 * c.box.y / (2.0 * c.box.x)) + c.size.w + .19, 0.0).r;
        float inside = clamp((rim - 2.0 * length(u.xy - .5)) / .16, 0.0, 1.0);
        now.r *= inside * inside * (3.0 - 2.0 * inside) * (1.0 - smoothstep(.90, .99, u.z));
    }
    if (front) {
        // Under the recorded billows lies a low sheet of dust, closed around ground zero at first and torn open later. It gets
        // thin towards the rim, not only less: that would crumble into flakes.
        float lump = textureLod(u_detail, aslant(vec3(p.xy / 210.0 + c.size.w, .3)), 0.0).r, out_ = place.x / max(c.smoke.x, 1.0);
        // It is a wall that runs outwards: thick at its rim, a thin veil behind.
        float wall = smoothstep(.6, .93, out_);
        float top = 6.0 + 20.0 * lump * lump * smoothstep(0.0, .5, out_) + 16.0 * wall * (.4 + lump);
        if (torn) top *= mix(1.0, .45, smoothstep(.55, 1.0, out_));
        float sheet = .34 * mix(.5, 1.3, wall) * c.smoke.y * (1.0 - smoothstep(.45 * top, top, p.z)) * (1.0 - smoothstep(torn ? .75 : .9, torn ? 1.05 : 1.02, out_));
        float bare = clamp((sheet - now.r) / .3, 0.0, 1.0);
        now.r = max(now.r, sheet);
        now.g = 1.0;
        now.a = (1.0 - c.smoke.z * smoothstep(.5, 1.05, out_ + .35 * (lump - .45))) * (1.0 - .6 * bare * smoothstep(.2, .7, out_));
        if (torn) now.a *= 1.0 - .92 * smoothstep(.45, 1.0, out_ + .5 * (lump - .45));
    }
    if (kind == SHELL) {
        float t = c.smoke.x;
        // The dust that stays does not hang as one ball: it tears into rags that thin and part. A large one's are wider and taller and
        // stand further apart, or those behind would close the gaps.
        float big = sqrt(c.fire.y), large = big - 1.0;
        vec3 at = u * vec3(1.0, 1.0, mix(.6, .35, large)) * mix(1.4, .8, large);
        float rag = .55 * textureLod(u_detail, at + c.size.w + vec3(0.0, 0.0, .02 * t), 0.0).r + .45 * textureLod(u_detail, at * 2.6 + c.size.w + .53, 0.0).r;
        now.r *= mix(1.0, 1.7 * smoothstep(.36 + .14 * large, .61, rag), smoothstep(1.2, 4.0, t * big));
        // The flash of the charge, seen between the jets of earth that it drives; a large one is a ball of fire for some moments.
        vec3 off = p * vec3(1.0, 1.0, 1.0 + .5 * large) - vec3(0.0, 0.0, 1.0 + 9.0 * t);
        float wide = (1.6 + 26.0 * min(t, .2)) * (1.0 + .5 * large) * mix(.4, 1.5, smoothstep(.32, .6, textureLod(u_detail, normalize(off + .001) * .6 + c.size.w, 0.0).r));
        float hot = (1.0 - smoothstep(.25 * wide, wide, length(off))) * (1.0 - smoothstep(.10 + .06 * large, .26, t / c.fire.y));
        now = vec4(mix(max(now.r, .7 * hot), .7, hot * large), 1.0 - hot, hot, 1.0);
    }
    imageStore(live, ivec3(c.slot.xyz) + i, now);
}
