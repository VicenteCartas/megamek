// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// A clear tongue rolls over the lip, white threads of air start in it and spread until they meet, and the
// falling water tears into veils of dense clumps with fading tails (WaterDetail.curtainBytes). A second
// set behind them, held back by the air, falls more slowly. V is the free-fall time, so whatever leaves the
// lip together is drawn out as it falls.
struct FallingWater {
    float cover;
    float spill;
    float air;
    float white;
    float light;
    float volume;
    vec2 ripple;
};

// Irradiance of the foam on a rounded veil. Every clump catches the sun from above, whichever way the fall
// faces, and light that enters the foam leaves it all round, so neither side is ever dark. Thin water seen
// against the sun lets it through. The folds lose the sun first and keep the sky's cool light.
vec3 fallIrradiance(vec3 ambient, vec3 sunlight, vec3 n, vec3 L, vec3 V, FallingWater stream) {
    float facing = dot(n, L), against = max(0.0, -dot(V, L));
    float lit = .44 + .42 * max(facing, 0.0) + .26 * max(-facing, 0.0);
    lit += .5 * (1.0 - stream.white) * against * against;
    // An upright face sees half of the sky, and the bright pool for the other half.
    return ambient * (mix(.5 + .5 * stream.light, 1.0, .3) * (.78 + .22 * n.z)) + sunlight * (lit * stream.light * stream.light);
}

// Break up the smooth reflection as the water rolls over the lip. The horizontal
// tangent vanishes at the upstream seam, where the pool still owns the normal.
vec3 fallNormal(vec3 n, vec2 ripple) {
    vec3 across = vec3(-n.y, n.x, 0.0);
    return normalize(n + across * ripple.x + cross(across, n) * ripple.y);
}

vec4 fallSample(vec2 uv, vec2 scale, vec2 dx, vec2 dy) {
    return textureGrad(u_detail, vec3(uv * scale, 1.0), dx * scale, dy * scale);
}

// wander: a slow world-space drift of the pattern, so neighbouring mouths and tiles never match.
// facing: how squarely the curtain faces the eye, 0 where it turns out of sight.
// loose: only the strands that fly ahead of the curtain. They break up its outline.
FallingWater fallingWater(vec2 uv, vec2 dx, vec2 dy, vec3 channel, vec2 wander, float sunSide, float facing,
      bool loose) {
    float drop = channel.r, fed = channel.g, rate = channel.b;
    float travel = uv.y, flight = max(0.0, travel);
    // The lip's rocks part the flow in the same places all the time. Its veils spread from there.
    vec2 crest = vec2(uv.x + .6 * wander.x, .31 + .10 * travel);
    vec2 veilScale = vec2(1.0, .19);
    vec2 q = vec2(crest.x, travel - u_fallTime + 2.7 * wander.y);
    float notch = fallSample(crest, vec2(1.0), dx, dy).b;
    float veil = fallSample(q, veilScale, dx, dy).b;
    vec2 aside = vec2(.034 * sunSide, 0.0);
    float shield = fallSample(crest + aside, vec2(1.0), dx, dy).b + .8 * fallSample(q + aside, veilScale, dx, dy).b;
    // The streams spread as they fall and close the gaps between them. Where little water leaves the lip, it tears into
    // plumes instead.
    float torn = smoothstep(.4, 2.4, flight);
    fed = mix(fed, max(fed, .36), torn * smoothstep(.10, .34, fed));
    float volume = waterDischarge(uv.x, uv.y - u_fallTime, fed);
    float mass = fed * (.52 + 1.02 * mix(notch, .5, .15 + .6 * torn) + .95 * (veil - .46) + .80 * (volume - .6));
    // Each tongue leaves the lip with its own push, so the strands sway and spread a little.
    q.x += (notch - .5) * .045 * flight / (1.0 + .8 * flight) + .02 * (veil - .5);
    // Great bursts, the ropes in front and finer ones behind, which the air holds back.
    float burst = fallSample(q + .19, vec2(1.0, .37), dx, dy).r;
    vec4 near = fallSample(q, vec2(2.0, .62), dx, dy);
    vec2 late = vec2(q.x, flight * (1.0 + .15 * flight) + min(travel, 0.0) - u_fallTime);
    vec2 slow = vec2(1.0, 1.0 + .30 * flight);
    vec4 far = fallSample(late + .37, vec2(3.0, 1.49), dx * slow, dy * slow);
    // Close up, every rope is itself a bundle of threads and drops.
    vec4 fine = fallSample(late + .71, vec2(8.0, 3.7), dx * slow, dy * slow);
    float grain = fine.r + .6 * fine.g - .29;

    // On the way down every rope wears away to its core, and what it sheds fills the space between them.
    float ropes = smoothstep(.22 * torn, 1.0, near.r + .25 * near.g);
    float strands = mix(.42, .62, torn) * burst + mix(.56, .24, torn) * ropes + mix(.22, .34, torn) * far.r
          + mix(.18, .34, torn) * far.g + mix(.34, .46, torn) * grain;
    float fall = smoothstep(-.15, .0, travel);
    float spill = smoothstep(-.12, .26, travel + .12 * near.g);
    // Air reaches the surface soonest where the water is shallow. A deep tongue stays clear longer.
    float deep = smoothstep(.30, .95, mass);
    float air = smoothstep(-.16, .52, flight - .80 * deep + (.52 * strands + .5 * (veil - .5)) * smoothstep(-.1, .2, travel));
    // The river's foam and the first threads of air run through the clear tongue.
    air = max(air, .55 * smoothstep(.44, 1.0, near.r + .5 * far.r + .4 * near.g + .3 * grain) * smoothstep(-.12, .1, travel));
    // Where the curtain turns out of sight the eye looks along it, through all of its foam.
    air = max(air, (1.0 - smoothstep(.1, .4, facing)) * smoothstep(.1, .5, flight));
    float body = max(0.0, mass - .14);
    float spray = smoothstep(.35, 1.6, flight) * smoothstep(.0, .5, fed);
    float foot = smoothstep(.45, .92, drop + .3 * (veil - .5));
    float thickness = body * (1.1 + 3.6 * strands) + spray * (.25 + 1.3 * far.r + .7 * far.g + .8 * far.a)
          + 1.2 * foot * smoothstep(.0, .4, fed);
    // Where the curtain turns away, the eye looks through more of it.
    float white = 1.0 - exp(-1.7 * thickness / max(facing, .3));
    // Clear water keeps the lip closed. Farther down it only wets the space between the strands.
    float film = smoothstep(.02, .16, mass) * mix(1.0, .25 * smoothstep(.08, .35, mass), smoothstep(.3, 1.3, flight));
    float cover = mix(1.0, 1.0 - (1.0 - white * air) * (1.0 - film), fall);
    // Only the densest strands stand in front of the rock where little water falls.
    float wear = .28 * torn * (1.0 - smoothstep(.35, .8, fed));
    cover *= mix(1.0, smoothstep(-.06, .60, 1.2 * (fed + strands - .2 * grain - .35 - wear)), fall * smoothstep(.1, .8, flight));
    // The curtain ends in whole strands. The last trickles beside it would hang in front of the rock as loose dashes.
    cover *= mix(1.0, smoothstep(.25, .60, channel.g), torn);
    // The spray between the curtain and the rock hides the waterline behind it.
    float veiled = smoothstep(.72, 1.0, drop + .3 * (veil - .5)) * smoothstep(.06, .40, channel.g + .25 * (strands - .4));
    cover = max(cover, .65 * veiled);
    white = max(white, .65 * veiled);
    if (loose) {
        float flying = smoothstep(.30, 1.0, near.r + .35 * burst + .12 * near.g) * smoothstep(.4, 1.5, flight);
        cover = .9 * smoothstep(.10, .95, flying * (1.0 + 1.6 * grain)) * smoothstep(.2, .7, fed) * smoothstep(.2, .5, facing);
        // At the outline a strand hides the mist behind it. Only a solid one may do that.
        cover *= step(mix(.5, .1, smoothstep(.2, .5, facing)), cover);
        white = 1.0;
        air = 1.0;
    }
    // Nearer strands stand in the light and shade the ones behind. Mist evens it all out towards the pool.
    float fold = clamp(1.0 - 1.5 * (shield - notch - .8 * veil), .40, 1.40);
    float light = mix(.72, 1.12, smoothstep(-.05, .80, strands)) * mix(.80, 1.10, smoothstep(.05, .9, mass)) * fold;
    light = loose ? .86 + .24 * near.r + .5 * grain : mix(light, .86, .5 * foot + .18 * torn * (1.0 - foot));
    vec2 ripple = vec2(1.6 * (veil - .5) + .5 * (near.r - .2) + .6 * (burst - .2), .35 * (near.g - .15))
          * mix(1.0, .55, air);
    return FallingWater(cover, spill, air, white * air, light, clamp(mass, 0.0, 1.0), ripple);
}
