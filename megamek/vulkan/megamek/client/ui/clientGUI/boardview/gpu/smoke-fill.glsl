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

// Density, share of dust and heat are layers of their own.
vec4 slice(Cloud c, float layer, vec2 u, float z) {
    float across = c.grid.x, row = c.grid.z;
    vec2 tile = vec2(mod(z, row), floor(z / row));
    vec3 at = vec3((tile * across + clamp(u * across, .5, across - .5)) / float(MOMENT_SIDE), layer);
    if (c.slot.w < .5) return vec4(textureLod(u_moments, at, 0.0).r, 1.0, 0.0, 1.0);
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

void main() {
    Cloud c = clouds[u_index];
    ivec3 i = ivec3(gl_GlobalInvocationID);
    if (any(greaterThanEqual(vec3(i), c.size.xyz))) return;
    vec3 u = (vec3(i) + .5) / c.size.xyz;
    vec3 p = vec3((u.xy - .5) * 2.0 * c.box.x, u.z * c.box.y);
    bool front = c.slot.w < .5, torn = front && c.smoke.w > .5;
    if (front) {
        // Its rim frays: it runs a little ahead of the recorded one, here and there in a lobe. A torn one runs out in winding
        // tongues of uneven reach.
        vec2 away = p.xy;
        if (torn) away += 110.0 * (vec2(textureLod(u_detail, vec3(p.xy / 300.0 + vec2(c.size.w, 0.0), .2), 0.0).r, textureLod(u_detail, vec3(p.xy / 300.0 + vec2(0.0, c.size.w), .7), 0.0).r) - .46);
        away /= max(length(away), .001);
        if (torn) p.xy /= .62 + .43 * smoothstep(.25, .7, textureLod(u_detail, vec3(away * .3 + c.size.w, c.size.w), 0.0).r)
              + .27 * smoothstep(.25, .7, textureLod(u_detail, vec3(away * .95 + vec2(c.size.w, 0.0), c.size.w + .4), 0.0).r);
        else p.xy /= 1.04 + .14 * smoothstep(.3, .7, textureLod(u_detail, vec3(away * .33 + c.size.w, c.size.w), 0.0).r);
    }
    else {
        // Lumps of a tenth of the cloud, which grow with it, break up what the recording has too round.
        vec3 v = u * vec3(2.4, 2.4, 1.2 * c.box.y / c.box.x) + c.size.w;
        p += (vec3(textureLod(u_detail, v, 0.0).r, textureLod(u_detail, v + .37, 0.0).r, textureLod(u_detail, v + .71, 0.0).r) - .46) * .17 * c.box.x;
        // Its stem is ragged: rags half as wide as itself stand out of it and gaps cut in.
        p.xy *= 1.0 - 1.9 * (1.0 - smoothstep(.4, .56, u.z)) * (1.0 - smoothstep(.5, .95, length(p.xy) / c.box.x)) * (textureLod(u_detail, vec3(p.xy / 150.0, p.z / 210.0) + c.size.w, 0.0).r - .46);
        p.z = max(p.z, .01);
    }
    vec2 place = vec2(length(p.xy), p.z);
    vec2 speed = mix(flow(c.grid.w, c.boxes.xy, c.speeds.x, place), flow(c.grid.w + 1.0, c.boxes.zw, c.speeds.y, place), c.keys.z);
    vec4 before = moment(c, c.keys.x, c.boxes.xy, carry(p, speed, -c.keys.w));
    vec4 after = moment(c, c.keys.y, c.boxes.zw, carry(p, speed, c.speeds.z));
    vec4 now = mix(before, after, c.keys.z);
    if (!front) {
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
    imageStore(live, ivec3(c.slot.xyz) + i, now);
}
