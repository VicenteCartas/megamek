#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// How the light gets through a cloud: the sun's, the sky's and that of the fire inside it, on a coarser grid.
layout(local_size_x = 8, local_size_y = 8, local_size_z = 8) in;
// SMOKE_CLOUD
layout(binding = 4, rgba8) uniform writeonly image3D light;
layout(binding = 5) uniform sampler3D u_live;
layout(push_constant) uniform Which { int u_index; };

float near;
void meet(float dense, float t) { if (dense > .03) near = min(near, t); }

float through(Cloud c, vec3 p, vec3 way, int count, float first, float growth) {
    float sum = 0.0, stride = first, t = .5 * first;
    for (int k = 0; k < count; k++) {
        vec3 u = boxed(c, p + way * t);
        if (u.z < 0.0 || u.z > 1.0 || any(greaterThan(abs(u.xy - .5), vec2(.5)))) break;
        float dense = textureLod(u_live, cell(c, u), 0.0).r;
        meet(dense, t);
        sum += dense * stride;
        t += .5 * stride; stride *= growth; t += .5 * stride;
    }
    // Between a shell's jets there are gaps that this grid does not know.
    return sum * c.look.x * (int(c.slot.w) == SHELL ? .4 : 1.0);
}

void main() {
    Cloud c = clouds[u_index];
    ivec3 i = ivec3(gl_GlobalInvocationID);
    vec3 side = c.size.xyz * .5;
    if (any(greaterThanEqual(vec3(i), side))) return;
    vec3 u = (vec3(i) + .5) / side;
    vec3 p = vec3((u.xy - .5) * 2.0 * c.box.x, u.z * c.box.y);
    float unit = min(2.0 * c.box.x / c.size.x, c.box.y / c.size.z);
    near = FAR * unit;
    meet(textureLod(u_live, cell(c, u), 0.0).r, 0.0);
    float sun = through(c, p, placed(c, u_sun.xyz), 20, 1.6 * unit, 1.12);
    // Four slanted ways and one up stand for the sky.
    float sky = .3 * exp(-.4 * through(c, p, vec3(0.0, 0.0, 1.0), 8, 2.5 * unit, 1.35));
    for (int k = 0; k < 4; k++) {
        float turn = float(k) * 1.5708 + .6;
        sky += .175 * exp(-.4 * through(c, p, normalize(vec3(cos(turn), sin(turn), .55)), 7, 2.5 * unit, 1.4));
    }
    // The fire's light spreads through the smoke around it: what glows nearby, dimmed by what lies between.
    float glow = 0.0;
    for (int k = 0; k < 14; k++) {
        float h = (float(k) + .5) / 14.0 * 2.0 - 1.0, turn = float(k) * 2.39996;
        vec3 way = vec3(sqrt(1.0 - h * h) * vec2(cos(turn), sin(turn)), h);
        float clear = 1.0, stride = 1.5 * unit, t = stride;
        for (int s = 0; s < 6; s++) {
            vec3 v = boxed(c, p + way * t);
            if (v.z < 0.0 || v.z > 1.0 || any(greaterThan(abs(v.xy - .5), vec2(.5)))) break;
            vec4 q = textureLod(u_live, cell(c, v), 0.0);
            meet(q.r, t);
            float dense = 1.0 - exp(-q.r * stride * c.look.x * .7);
            if (int(c.slot.w) != CARPET) glow += clear * dense * q.b * q.b * q.b * q.b;
            clear *= 1.0 - dense;
            t += stride * 1.2; stride *= 1.45;
        }
    }
    imageStore(light, ivec3(c.slot.xyz * .5) + i, vec4(exp(-.25 * sun), sky, sqrt(min(glow / 14.0, 1.0)), near / (FAR * unit)));
}
