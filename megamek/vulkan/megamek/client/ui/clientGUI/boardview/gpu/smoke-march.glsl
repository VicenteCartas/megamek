#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Looks through every cloud on the board along one ray for a block of pixels. smoke-draw.frag spreads the result over them.
layout(local_size_x = 8, local_size_y = 8) in;
// SMOKE_CLOUD
layout(binding = 9) uniform sampler2D u_depth;
layout(binding = 5) uniform sampler3D u_live;
layout(binding = 6) uniform sampler3D u_light;
layout(binding = 7) uniform sampler3D u_detail;
layout(binding = 2) uniform sampler2DArray u_flow;
layout(binding = 13) uniform sampler2D u_soil;
layout(binding = 10, rgba16f) uniform writeonly image2D seen;
layout(binding = 11, r32f) uniform writeonly image2D distance_;
layout(push_constant) uniform Area { ivec4 u_area; int u_block; int u_steps; float u_fine; };

// The map of the ground's dust: its colours near a blast and the ground's level, or in the second half the colours as they are when mixed
// on a longer way.
vec4 lifted(vec2 world, float half_) {
    vec2 u = clamp((world - u_ground.xy) * u_ground.zw, .006, .994);
    return textureLod(u_soil, vec2(u.x, .5 * (u.y + half_)), 0.0);
}
vec3 soil(Cloud c, vec3 world) {
    float way = smoothstep(40.0, 420.0, distance(world.xy, c.at.xy) * u_sunlight.w);
    return mix(mix(lifted(world.xy, 0.0).rgb, lifted(world.xy, 1.0).rgb, way), c.dust.rgb, c.dust.w);
}

float jitter(vec2 at) { return fract(52.9829189 * fract(dot(at, vec2(.06711056, .00583715)))); }

float lobe(float cosine, float g) { return (1.0 - g * g) / (4.0 * pow(1.0 + g * g - 2.0 * g * cosine, 1.5)); }

vec2 speed(Cloud c, vec3 p) {
    vec2 at = vec2(length(p.xy), p.z);
    vec2 a = (textureLod(u_flow, vec3(at / c.boxes.xy, c.grid.w), 0.0).rg * 255.0 - 128.0) / 127.0 * c.speeds.x;
    vec2 b = (textureLod(u_flow, vec3(at / c.boxes.zw, c.grid.w + 1.0), 0.0).rg * 255.0 - 128.0) / 127.0 * c.speeds.y;
    return mix(a, b, c.keys.z);
}

vec3 carry(vec3 p, vec2 flow, float seconds) {
    float r = length(p.xy);
    return vec3(p.xy * (max(r + flow.x * seconds, 0.0) / max(r, .001)), p.z + flow.y * seconds);
}

// Burning fuel boils: its lumps rise and grow with the whole of it. Carried along the flow, so small ones would be combed.
vec3 boiling(Cloud c, vec3 p) { return vec3(p.xy, p.z - c.box.y) * sqrt(75.0 / c.box.x); }

// The lumps ride with the gas. Two sets take turns, each fading out before the flow has torn it.
const float RIDE = 2.2;
// Around the foot of a strike they are finer, and drawn out along the rise in its stem (foot: how far, how much of it is stem). A torn
// sheet has large and small ones side by side.
float lumps(Cloud c, vec3 p, vec2 flow, vec2 foot, bool fine_) {
    float ride = RIDE;
    if (boils(c)) { p = boiling(c, p); flow = vec2(0.0); ride = 1.3; }
    float t = c.fire.z / ride + c.size.w, w = abs(2.0 * fract(t) - 1.0);
    vec3 seed = vec3(c.size.w, 0.0, 0.0);
    vec3 a = aslant(carry(p, flow, -fract(t) * ride) * c.look.z) + seed + floor(t) * .37;
    vec3 b = aslant(carry(p, flow, -fract(t + .5) * ride) * c.look.z) + seed + floor(t + .5) * .37 + .5;
    float coarse = mix(textureLod(u_detail, a, 0.0).r, textureLod(u_detail, b, 0.0).r, w);
    float spread = inversesqrt(w * w + (1.0 - w) * (1.0 - w));
    coarse = .46 + (coarse - .46) * spread;
    bool torn = c.slot.w < .5 && c.smoke.w > .5;
    if (torn) {
        float broad = textureLod(u_detail, a * .29 + .3, 0.0).r;
        float small = mix(textureLod(u_detail, a * 2.3 + .2, 0.0).r, textureLod(u_detail, b * 2.3 + .2, 0.0).r, w);
        coarse = mix(coarse, small, .54 * smoothstep(.3, .62, broad)) + .35 * (broad - .46);
    }
    if (foot.y > .02) {
        const vec3 LONG = vec3(1.0, 1.0, .16);
        vec4 x = textureLod(u_detail, a * LONG * 2.6, 0.0), y = textureLod(u_detail, b * LONG * 2.6, 0.0);
        coarse = mix(coarse, .25 * coarse + .75 * (.46 + 2.0 * (.55 * mix(x.r, y.r, w) + .45 * mix(x.g, y.g, w) - .44)), foot.y);
    }
    if (fine_) {
        float size = torn ? 2.3 : 3.7;
        float fine = mix(textureLod(u_detail, a * size, 0.0).g, textureLod(u_detail, b * size, 0.0).g, w);
        coarse += (torn ? .5 : mix(.42 - .32 * c.fire.x, .6 - .36 * foot.y, foot.x)) * u_fine * (fine - .42) * spread;
    }
    return coarse;
}

// Density after the lumps have eaten into the cloud's thin rim; its core stays whole.
float carved(Cloud c, float body, float lump, float foot) {
    float edge = mix(c.look.y, 1.15, foot) * (1.0 - lump);
    return clamp((body * (1.0 - .3 * foot) - edge * .5) / max(1.0 - edge, .1) * 2.2, 0.0, 1.0);
}

// What is thrown, by a shell in its first moments and without air for good, keeps the course it was thrown on: streaks run along those courses. The more has
// fallen, the wider are the gaps between the rest.
float streaks(Cloud c, vec3 p) {
    float t = c.smoke.x;
    vec3 way = normalize(vec3(p.xy, p.z + 4.905 * t * t));
    float broad = textureLod(u_detail, way * 2.3 + c.size.w, 0.0).r, thin = textureLod(u_detail, way * 7.0 + c.size.w, 0.0).r;
    if (int(c.slot.w) == SHELL) {
        // Grain and clods in the jets.
        float grain = textureLod(u_detail, way * 13.0 + length(p) / 11.0 + c.size.w, 0.0).g;
        return smoothstep(.40, .56, .35 * (broad + thin) + .3 * grain);
    }
    float late = smoothstep(3.0, 9.0, t);
    return smoothstep(.34 + .14 * late, .62 + .08 * late, .5 * broad + .5 * thin);
}

// What the jets leave of a shell's recorded cloud.
float jets(Cloud c, vec3 p, float recorded) { return clamp((recorded * 2.0 - 1.35 * (1.0 - streaks(c, p))) / .35, 0.0, 1.0); }

// The small burst of a carpet's bomblet, finer than the cells: its earth on its courses, and its flash.
vec2 tuft(Cloud c, vec3 p, vec3 u) {
    ivec3 i = ivec3(clamp(u * c.size.xyz, vec3(0.0), c.size.xyz - 1.0));
    vec4 q = texelFetch(u_live, ivec3(c.slot.xyz) + i, 0);
    float t = q.a * AGED;
    if (t > .97 * AGED) return vec2(0.0);
    vec2 off = p.xy - ((vec2(i.xy) + .5) / c.size.xy * 2.0 - 1.0) * c.box.x + (q.gb * 2.0 - 1.0) * TUFT;
    // No two alike: some throw their earth twice as high as others.
    vec3 other = vec3((p.xy - off) * .137, 0.0), way = vec3(off, p.z + .4 + 4.0 * t * t);
    float far = length(way), tall = 9.0 * (1.0 + 1.6 * (textureLod(u_detail, other + .3, 0.0).r - .46)) * (1.0 - exp(-7.0 * t));
    way /= far;
    // A few narrow jets on their courses, each with a reach of its own, thinner the farther out, over a low mound.
    float jet = .5 * textureLod(u_detail, way * 1.3 + other, 0.0).r + .5 * textureLod(u_detail, way * 3.2 + other, 0.0).r, strong = smoothstep(.36, .62, jet);
    float end_ = tall * (.25 + 1.15 * strong), out_ = far / max(end_, .1), wide = length(off);
    float jets = smoothstep(.0, .07, jet - mix(.42, .55, out_)) * (1.0 - smoothstep(.75, 1.0, out_)) * smoothstep(.35, .55, way.z) * (1.0 - smoothstep(4.0, 5.6, wide));
    float mound = .7 * (1.0 - smoothstep(.4, 1.0, wide / (.6 + 1.3 * (1.0 - exp(-4.0 * t))))) * (1.0 - smoothstep(.2, 1.0, p.z));
    float ragged = .7 + 2.4 * strong * strong;
    return vec2(max(jets * (1.0 - .5 * out_), mound) * exp(-1.1 * t) * (1.0 - smoothstep(.5 * AGED, .97 * AGED, t)),
          (1.0 - smoothstep(.55, 1.0, length(vec3(off, p.z - .8)) / ragged)) * (1.0 - smoothstep(.06, .16, t)) * c.smoke.w);
}

vec3 heatColour(float heat) {
    float kelvin = heat * 4000.0 + 300.0;
    vec3 hue = vec3(1.0, clamp((kelvin - 700.0) / 3300.0, 0.0, .95), clamp((kelvin - 1900.0) / 3400.0, 0.0, .9));
    float bright = clamp(kelvin / 1750.0, 0.0, 2.6);
    return hue * bright * bright * bright;
}

// The thin smoke of what still smoulders in the ruins: leaning columns, each looked through once where the ray passes its axis.
void columns(Cloud c, vec3 eye, vec3 way, float land, inout vec3 sum, inout float clear) {
    vec3 o = place(c, eye), d = placed(c, way);
    float scale = c.at.w;
    for (int j = 0; j < int(ceil(c.speeds.x)); j++) {
        float a = fract(c.size.w * 7.1 + float(j) * .618) * 6.2832, live = min(c.speeds.x - float(j), 1.0);
        vec3 foot = vec3(cos(a), sin(a), 0.0) * c.box.x * (.05 + .36 * fract(c.size.w * 3.7 + float(j) * .382));
        vec3 axis = normalize(vec3(c.speeds.yz + .12 * vec2(cos(a * 3.0), sin(a * 5.0)), 1.0)), away = o - foot;
        float across = dot(d, axis), slant = max(1.0 - across * across, .02);
        float t = (across * dot(away, axis) - dot(away, d)) / slant;
        vec3 p = o + d * t;
        vec2 where = (c.at.xy + foot.xy / scale - u_ground.xy) * u_ground.zw;
        if (any(greaterThan(abs(where - .5), vec2(.5)))) continue;
        float high = p.z - c.boxes.x, wide = 2.0 + .2 * max(high, 0.0), top = 90.0 + 80.0 * fract(a * 9.0);
        // It sways the more the higher it is.
        vec2 sway = textureLod(u_detail, vec3(high / 260.0 - c.keys.z, a, .3), 0.0).rg - .45;
        vec3 off = p - foot - axis * dot(p - foot, axis) + vec3(sway, 0.0) * max(high, 0.0) * .9;
        float past = dot(off, off) / (wide * wide);
        if (t < 0.0 || past > 5.0 || high > top || high < -12.0) continue;
        // Its lumps rise through it.
        vec3 at = vec3(p.xy - foot.xy - axis.xy / axis.z * p.z, p.z) / 46.0 - vec3(0.0, 0.0, c.keys.z * 6.0) + a;
        float lump = 0.0;
        for (int k = -1; k <= 1; k++) lump += textureLod(u_detail, at + d * (float(k) * wide * .7 / 46.0), 0.0).r / 3.0;
        // It leaves its fire thick and thins as it rises.
        float depth = (.7 + 1.5 * exp(-max(high, 0.0) / 22.0)) * exp(-past * (1.7 - lump)) * mix(.3 + .7 * smoothstep(.2, .6, lump), .8, exp(-max(high, 0.0) / 30.0)) * smoothstep(-4.0, 14.0, high) / sqrt(slant) * (1.0 - smoothstep(.2 * top, top, high)) * live;
        float cover = (1.0 - exp(-depth)) * c.drift.w * smoothstep(-wide, wide, land * scale - t);
        float side = .5 + .5 * dot(off / wide, placed(c, u_sun.xyz));
        // So thin a smoke would show the blue of the sky alone: its own dark brown counts for more.
        sum += clear * cover * vec3(.165, .148, .130) * (u_sunlight.rgb * .5 * side + mix(u_sky.rgb, vec3(dot(u_sky.rgb, vec3(.2126, .7152, .0722))), .8) + .4 * u_bounce.rgb);
        clear *= 1.0 - cover;
    }
}

void main() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy) + u_area.xy;
    if (any(greaterThanEqual(pixel, u_area.zw))) return;
    ivec2 full = min(pixel * u_block + u_block / 2, textureSize(u_depth, 0) - 1);
    float depth = texelFetch(u_depth, full, 0).r;
    vec2 at = vec2(full) + .5;
    vec4 near4 = u_pixelToWorld * vec4(at, 1.0, 1.0), far4 = u_pixelToWorld * vec4(at, depth, 1.0);
    vec3 eye = near4.xyz / near4.w, end = far4.xyz / far4.w, way = end - eye;
    float land = length(way);
    way /= max(land, 1e-6);

    float enter[MOST], leave[MOST], rise[MOST], first = 1e9, last = 0.0, from = 1e9, to = 0.0, stride = 1e9;
    float ground = (lifted(end.xy, 0.0).a * 255.0 - 64.0) * u_sun.w;
    bool live = false;
    int count = min(u_clouds, MOST);
    float coarse = 1.2;
    for (int k = 0; k < count; k++) {
        Cloud c = clouds[k];
        int kind = int(c.slot.w);
        // Low dust lies on the ground it runs over, not on the houses; what is thrown up flies as it was thrown.
        rise[k] = kind <= CARPET ? ground - c.at.z : 0.0;
        // The cloud of a strike reaches down into its crater.
        float under = kind == STRIKE ? min(ground - c.at.z, 0.0) : 0.0;
        vec2 push = c.drift.xy * drifted(c, c.box.y);
        vec3 low = c.at.xyz + vec3(min(push, vec2(0.0)) - c.box.x * 1.415, 0.0) / c.at.w + vec3(0.0, 0.0, rise[k] + under);
        float top = kind == SETTLED ? c.boxes.x + 3.5 * c.boxes.y : c.box.y * c.speeds.w;
        vec3 high = c.at.xyz + vec3(max(push, vec2(0.0)) + c.box.x * 1.415, top) / c.at.w + vec3(0.0, 0.0, rise[k]);
        vec3 a = (low - eye) / way, b = (high - eye) / way, lo = min(a, b), hi = max(a, b);
        enter[k] = max(max(lo.x, lo.y), max(lo.z, 0.0));
        leave[k] = min(min(hi.x, hi.y), min(hi.z, land));
        if (enter[k] < leave[k]) { first = min(first, enter[k]); last = max(last, leave[k]); stride = min(stride, c.look.w / c.at.w); if (kind != SHELL && kind != CARPET) coarse = 3.0; }
        if (enter[k] < leave[k] && kind != SETTLED) { live = true; from = min(from, enter[k]); to = max(to, leave[k]); }
    }
    float clear = 1.0;
    vec3 sum = vec3(0.0);
    for (int k = 0; k < count; k++) if (int(clouds[k].slot.w) == SETTLED && clouds[k].speeds.x > 0.0) columns(clouds[k], eye, way, land, sum, clear);
    if (first >= last) {
        imageStore(seen, pixel, vec4(sum, clear));
        imageStore(distance_, pixel, vec4(land));
        return;
    }
    // A step need not be finer than these pixels, or three of them in a large cloud, and a long ray takes longer ones rather than ending early.
    vec4 beside4 = u_pixelToWorld * vec4(at + vec2(float(u_block), 0.0), 1.0, 1.0);
    float apart = distance(beside4.xyz / beside4.w, eye);
    stride = max(stride, coarse * apart);
    stride = max(stride, (live ? to - from : last - first) / float(u_steps) * .75);
    // Settled dust lies in even layers: rays that all begin at the same height show no bands and need no dither.
    float t = first + stride * (live ? jitter(vec2(pixel)) : .5);
    float taken = stride;
    for (int s = 0; s < u_steps && t < last && clear > .05; s++) {
        vec3 world = eye + way * t;
        // What lies behind smoke already is seen dimly: the ray takes longer steps through it.
        float pace = 1e6, deep = 2.3 - 1.3 * clear;
        for (int k = 0; k < count; k++) {
            if (enter[k] >= leave[k] || t > leave[k]) continue;
            if (t < enter[k]) { pace = min(pace, max((enter[k] - t) / stride, 1.0)); continue; }
            Cloud c = clouds[k];
            int kind = int(c.slot.w);
            vec3 p = place(c, world - vec3(0.0, 0.0, rise[k])), u = boxed(c, p);
            if (kind == STRIKE) u.z = max(u.z, 0.0);
            if (any(greaterThan(abs(u - .5), vec3(.5)))) { pace = min(pace, 1.8); continue; }
            float cosine = dot(way, u_sun.xyz);
            // The board ends in the open: what runs off its edge has no ground to lie on.
            vec2 over = max(abs((world.xy - u_ground.xy) * u_ground.zw - .5) - .5, 0.0) / u_ground.zw * u_sunlight.w;
            float beyond = smoothstep(4.0, 40.0, max(over.x, over.y));
            if (kind == SETTLED) {
                // Settled dust: slow drifting banks low over the ground with clear air between them, dense only about the crater.
                // Around a live cloud it takes longer steps than that, or the ray would end before it gets to the ground.
                float own = live ? max(.5 * c.look.w / c.at.w, stride) : stride;
                pace = min(pace, own / stride);
                vec3 at = aslant(p * c.look.z * vec3(1.0, 1.0, 2.2)) + c.size.w - vec3(c.keys.xy, 0.0);
                float bank = textureLod(u_detail, at, 0.0).r;
                // The smaller banks are turned against the large ones; in whole numbers, so that the wind's way still closes on itself.
                bank = .5 * bank + .5 * textureLod(u_detail, vec3(2.0 * at.x + at.y, 2.0 * at.y - at.x, 2.0 * at.z + .25 * bank - c.keys.z), 0.0).r;
                float out_ = length(p.xy) / c.box.x, soot = c.smoke.w * (1.0 - smoothstep(.0, .34, out_ + .3 * (bank - .5)));
                float core = 1.0 - smoothstep(.10, .36, out_), thick = mix(.75 * smoothstep(.50, .68, bank), smoothstep(.28, .66, bank), core);
                // A crater or a valley holds hardly more of it than level ground, or it would stand out as a pale patch.
                float above = p.z - c.boxes.x, layer = exp(-max(above, -5.0 * above) / (c.boxes.y * (1.0 + soot))) * (1.0 - smoothstep(.15, 1.0, out_)) * (1.0 + .6 * soot) * (1.0 - beyond);
                float cover = 1.0 - exp(-2.2 * thick * layer * c.look.x * c.drift.w * min(taken, own) * clamp((leave[k] - t) / own + .5, 0.0, 1.0) * c.at.w);
                vec3 lit = mix(soil(c, world), c.smoke.rgb, soot) * (u_sunlight.rgb * 3.1 * (lobe(cosine, .4) + .5 * lobe(cosine, -.2)) + u_sky.rgb + .5 * u_bounce.rgb);
                sum += clear * cover * lit;
                clear *= 1.0 - cover;
                continue;
            }
            bool thrown = kind == CURTAIN;
            // Low dust, fresh earth and black smoke would turn mauve under the blue of the sky alone: most of that light has been through more of them.
            vec3 sky = u_sky.rgb;
            if (kind == SHELL || kind == CARPET || boils(c)) sky = mix(sky, dot(sky, vec3(.2126, .7152, .0722)) * vec3(1.05, 1.0, .88), .9);
            // Thrown earth that has landed is drawn on the ground below.
            // Flames lick in wisps finer than the cells, whose steps would show as combs in the steep skin of a large fire.
            if (boils(c)) u = clamp(u + (textureLod(u_detail, aslant(boiling(c, p) * c.look.z * 2.9) + c.size.w, 0.0).rgr - .45) * 5.0 / c.size.xyz, vec3(0.0), vec3(1.0));
            vec4 q = textureLod(u_live, cell(c, thrown ? vec3(u.xy, max(u.z, 2.0 / c.size.z)) : u), 0.0);
            // Nothing ends in a straight cut where its box does.
            vec2 rim = min(u.xy, 1.0 - u.xy);
            q.r *= smoothstep(0.0, .05, min(rim.x, rim.y)) * smoothstep(0.0, .05, 1.0 - u.z);
            q.r *= 1.0 - beyond * (kind <= CARPET ? 1.0 : 1.0 - smoothstep(50.0, 110.0, (world.z - c.at.z) * u_sunlight.w));
            if (q.r < .03) {
                // Through the open it goes in leaps as wide as the light's rays have found it empty.
                float unit = min(2.0 * c.box.x / c.size.x, c.box.y / c.size.z);
                pace = min(pace, max(1.8, .5 * FAR * unit * textureLod(u_light, cell(c, u), 0.0).a / (stride * c.at.w)));
                continue;
            }
            vec2 burst = vec2(0.0);
            if (kind == CARPET) { burst = tuft(c, p, u); q = vec4(q.r, 1.0 - burst.y, burst.y, 1.0); }
            // Each cloud has its own step; a sample stands for the way since the last one, but never for a leap through the open.
            float own = max(c.look.w / c.at.w, stride) * deep;
            pace = min(pace, own / stride);
            vec2 flow = thrown || kind == CARPET ? vec2(0.0) : speed(c, p);
            // It thins against walls and roofs, which the recording knows nothing of, instead of being cut by them.
            // The foot of a strike's cloud, up to its cap, and the stem in it.
            float below = kind == STRIKE && !boils(c) ? 1.0 - smoothstep(.4, .56, u.z) : 0.0;
            vec2 foot = vec2(below, below * (1.0 - smoothstep(44.0, 72.0, length(p.xy))) * smoothstep(6.0, 26.0, p.z));
            bool torn = kind == FRONT && c.smoke.w > .5;
            float solid = kind == SHELL ? 1.3 - .35 * smoothstep(1.6, 4.0, c.smoke.x) : 2.0;
            float lump = thrown ? streaks(c, p) : lumps(c, p, flow, foot, u_fine > 0.0 && (torn || foot.x > .1 || q.r < .42 || kind == SHELL || boils(c)) && apart * c.at.w < (torn ? 2.2 : 1.3));
            float body = thrown ? min(q.r * 1.7, 1.0) * lump : carved(c, q.r * solid, lump, foot.x), early = kind == SHELL ? 1.0 - smoothstep(.9, 3.2, c.smoke.x) : 0.0;
            if (early > 0.0) body = mix(body, jets(c, p, q.r), early);
            body = max(body, max(burst.x, burst.y));
            float dense = body * c.drift.w * q.a * smoothstep(-.5, 3.0, (land - t) * u_sunlight.w);
            if (dense <= .002) continue;
            vec4 l = textureLod(u_light, cell(c, u), 0.0);
            // The lumps shade one another: a second look a short way towards the sun, where the sun gets to and it still shows. Low dust goes by
            // its creases alone.
            float shade = kind >= SHELL ? dense : dense * max(1.0 - 1.1 * lump, .1);
            if (clear > .45 && l.r > .3 && kind >= SHELL && c.drift.w > .3) {
                vec3 nearer = p + placed(c, u_sun.xyz) * (early > .5 ? 1.1 : .16 / c.look.z);
                shade = mix(shade, early > .5 ? jets(c, nearer, textureLod(u_live, cell(c, boxed(c, nearer)), 0.0).r) : carved(c, q.r * solid, lumps(c, nearer, flow, foot, false), foot.x),
                      smoothstep(.3, .45, c.drift.w));
            }
            // The thin skin of dense dust would shine as a line round each of its billows.
            if (kind == SHELL) shade = mix(shade, 1.0, c.smoke.y);
            float veil = shade * min(c.look.x, .45) * .16 / c.look.z * 1.3;
            float direct = 0.0, share = 1.0, reach = 1.0, g = .5;
            float through = max(l.r, 1.0 / 510.0);
            for (int m = 0; m < 3; m++) {
                direct += share * exp(-veil * reach) * pow(through, 4.0 * reach) * mix(lobe(cosine, -.2), lobe(cosine, g), .5);
                share *= .58; reach *= .34; g *= .45;
            }
            float heat = min(q.b * q.b, .95);
            // Only a strike's fire makes smoke of its own.
            vec3 colour = kind == STRIKE ? mix(c.smoke.rgb, soil(c, world), q.g) : soil(c, world);
            // The dust behind a front's rolling rim is what it has torn off the scorched ground.
            // Fresh earth stands dark in the paler dust.
            colour = mix(colour, c.dust.rgb * .36, .92 * min(2.2 * burst.x, 1.0));
            if (kind == FRONT) colour *= mix(.6, 1.12, smoothstep(.45, .95, length(p.xy) / c.smoke.x));
            float creases = kind == SHELL || kind == CARPET ? mix(.15, 1.35, lump) : mix(.42, 1.05, lump);
            // Such small bursts hand the sky's light on through all of them, or they would stand black on the ground at night.
            float open_ = kind == SHELL || kind == CARPET ? .6 + .6 * l.g : l.g;
            vec3 lit = colour * (u_sunlight.rgb * direct * 3.1 + sky * open_ * creases
                  + u_bounce.rgb * (.35 + .65 * l.g) * exp(-p.z / 90.0) * creases);
            float glow = l.b * l.b;
            lit += colour * vec3(1.0, .42, .12) * glow * 2.2 * min(c.smoke.w * c.smoke.w, 1.0);
            // A fireball lights the dust around it as it does the ground (lava-lighting.glsl); its own smoke has that light already.
            vec3 toFire = (u_fire.xyz - world) * u_fire.w;
            float near_ = max(0.0, 1.0 - .25 * dot(toFire, toFire));
            toFire.xy *= max(0.0, 1.0 - .42 / max(length(toFire.xy), .001));
            float lamp = 1.0 - exp(-u_firelight.w * near_ * near_ / (1.0 + 9.0 * dot(toFire, toFire)));
            lit += colour * u_firelight.rgb * lamp * (.35 + .65 * l.g) * mix(.2, 1.0, q.g);
            // The skin of the fire cools first: the hot inside shows through the cracks between its lumps.
            float crack = mix(1.3, .5, smoothstep(.3, .62, lump)), skin = mix(.55, 1.0, smoothstep(.12, .5, q.r)), glows = 1.0;
            if (boils(c)) {
                // Dying down, it keeps a few large pockets that go dark from the outside, and what no longer glows is smoke alone.
                float pocket = textureLod(u_detail, aslant(boiling(c, p) * c.look.z * .42) + c.size.w + .21, 0.0).r - .15 * (lump - .46);
                crack = mix(mix(1.45, .32, smoothstep(.34, .60, lump)), .1 + 1.25 * smoothstep(.48, .62, pocket) * smoothstep(.2, .7, q.r), c.fire.x);
            }
            float hot = heat * c.smoke.w * mix(crack, 1.05, smoothstep(.4, .75, heat) * (1.0 - c.fire.x)) * skin;
            if (boils(c)) glows = smoothstep(.10, .26, hot);
            lit += heatColour(hot) * glows * (1.0 - .6 * q.g);
            // A bomblet's jets are half a metre across and no less solid than a shell's.
            float cover = 1.0 - exp(-dense * (c.look.x + 4.5 * burst.x) * min(taken, own) * c.at.w);
            sum += clear * cover * lit;
            clear *= 1.0 - cover;
        }
        taken = stride * pace;
        t += taken;
    }
    // What has fallen back without air lies on the ground in the same streaks: the recording's lowest layer.
    for (int k = 0; k < count; k++) {
        Cloud c = clouds[k];
        if (int(c.slot.w) != CURTAIN) continue;
        vec3 p = place(c, end), u = boxed(c, p);
        if (any(greaterThan(abs(u.xy - .5), vec2(.5))) || abs(p.z) > 40.0) continue;
        float fallen = textureLod(u_live, cell(c, vec3(u.xy, 0.0)), 0.0).r;
        float streak = textureLod(u_detail, vec3(normalize(p.xy + .01) * 5.0, length(p.xy) / 700.0 + c.size.w), 0.0).r;
        float cover = min(fallen * .7, .42) * smoothstep(.36, .66, streak) * min(c.drift.w * 1.5, 1.0);
        sum += clear * cover * soil(c, end) * (u_sunlight.rgb * max(u_sun.z, 0.0) + u_sky.rgb);
        clear *= 1.0 - cover;
    }
    clear = max(clear - .05, 0.0) / .95;
    imageStore(seen, pixel, vec4(sum, clear));
    imageStore(distance_, pixel, vec4(land));
}
