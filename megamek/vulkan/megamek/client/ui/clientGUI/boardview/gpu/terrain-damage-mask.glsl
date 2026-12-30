// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Shared by terrain and grass. Directory texels name sparse, fixed-ground-size image layers.
layout(binding=13) uniform sampler2DArray u_groundDamage;
#define u_shockCount int(u_activeShocks)
// SHOCKS

// The directory texel of an 8 m tile: R and G name its image layer, B holds a nuclear blast's scorch, A the hex's
// authored scorch (GpuGroundDamage.author).
vec4 groundDamageEntry(ivec2 cell) {
    if (any(lessThan(cell, ivec2(0))) || any(greaterThanEqual(cell, ivec2(u_groundDamageGrid.yz)))) return vec4(0.0);
    int size = int(GROUND_DAMAGE_TILE);
    int address = cell.y * int(u_groundDamageGrid.y) + cell.x;
    return texelFetch(u_groundDamage, ivec3(address % size, (address / size) % size, address / (size * size)), 0);
}

// The scorch here, 0 to 1: x a nuclear blast's, y the hexes' authored one; bilinear between the tiles' centres, so its
// 8 m tiles never show. A blast's flash singes the ground at once; its ash and soot come with the front (terrain-shocks.glsl).
vec2 groundScorches(vec2 world) {
    if (u_groundScorch.x <= 0.0) return vec2(0.0);
    vec2 position = vec2(world.x, -world.y) / u_groundDamageGrid.x - .5;
    ivec2 cell = ivec2(floor(position));
    vec2 f = position - vec2(cell);
    vec2 near = mix(groundDamageEntry(cell).ba, groundDamageEntry(cell + ivec2(1, 0)).ba, f.x);
    vec2 far = mix(groundDamageEntry(cell + ivec2(0, 1)).ba, groundDamageEntry(cell + ivec2(1, 1)).ba, f.x);
    vec2 whole = mix(near, far, f.y);
    return vec2(max(whole.x * shockReached(world), min(whole.x, .2)), whole.y);
}

// The scorch that shows here: the stronger of a nuclear blast's and the authored one.
float groundScorchAt(vec2 world) {
    vec2 scorches = groundScorches(world);
    return max(scorches.x, scorches.y);
}

// Any authored or nuclear scorch clears grass, including the material's fading edge.
float scorchedGrass(vec2 world) { return groundScorchAt(world) > 0.0 ? 1.0 : 0.0; }

// One deposit evaluation for every land surface. Sculpt tops supply the authored reference maps; steep faces and
// plants use their average sites, without a stretched map or extra samples. All palette values are linear reflectance.
const vec3 SCORCH_SITES = vec3(.35, .22, .5); // cinder, ash, fused mineral
struct Scorched { vec3 albedo; float roughness; float coverage; float detail; };

float scorchCoverage(float severity) { return smoothstep(0.0, .55, severity); }

vec3 scorchSites(vec3 reference, float roughness) {
    float luminance = dot(reference, vec3(.2126, .7152, .0722));
    return vec3(1.0 - smoothstep(.03, .10, luminance), smoothstep(.10, .26, luminance),
          1.0 - smoothstep(.35, .65, roughness));
}

Scorched scorched(float severity, vec3 sites, float roughness, float height) {
    float fused = smoothstep(.78, .97, severity);
    float cinder = smoothstep(.12, .45, severity) * sites.x;
    float ash = smoothstep(.35, .68, severity) * sites.y * (1.0 - .65 * fused);
    float glass = fused * sites.z;
    vec4 weights = vec4((1.0 - glass) * (1.0 - ash) * (1.0 - cinder),
          (1.0 - glass) * (1.0 - ash) * cinder, (1.0 - glass) * ash, glass);
    vec3 pigment = weights.x * vec3(.060, .043, .026) + weights.y * vec3(.016, .018, .017)
          + weights.z * vec3(.230, .220, .200) + weights.w * vec3(.026, .026, .023);
    return Scorched(pigment * mix(.8, 1.2, height),
          dot(weights, vec4(.90, .86, .97, clamp(roughness, .60, .80))), scorchCoverage(severity),
          dot(weights, vec4(.5, .9, .35, .3)));
}

// What a nuclear blast leaves. The fire chars the ground where it is: its own texture stays, darker, more or less deep, and without a
// colour of its own. Pale ash lies on that (lay: where it has burnt deep and where the ash gathered, blastLay). Towards the rim dust has
// settled on ground that is only singed, and some of it lives. tex is the height in the ground's grain. Returns how deep the soot is.
float struck(float share, inout vec3 ground, vec2 lay, float tex, inout Scorched deposit) {
    float light = dot(ground, vec3(.2126, .7152, .0722)), grain = mix(1.0, clamp(dot(deposit.albedo, vec3(6.0)), .70, 1.22), .3);
    // Pavement, pale or strongly coloured ground would stand out from the dust around it long before the fire has reached it.
    float high = max(ground.r, max(ground.g, ground.b)), low = min(ground.r, min(ground.g, ground.b)), vivid = (high - low) / max(high, .001);
    float bare = max(smoothstep(.13, .28, light), max(1.0 - smoothstep(.10, .28, vivid), ground.r > ground.g ? smoothstep(.40, .60, vivid) : 0.0));
    // Where the heat only singes, the blades are gone (scorchedGrass) and the bare turf would lie there brighter than the meadow around it.
    // It turns to dull straw and then brown, and is green only at the outer edge.
    float grass = smoothstep(.72, .95, ground.g / max(ground.r, .001)) * smoothstep(.25, .5, 1.0 - ground.b / max(ground.g, .001));
    if (grass > 0.0) {
        vec3 straw = light * mix(vec3(.88, .74, .48), vec3(.64, .51, .38), smoothstep(.05, .24, share));
        ground = mix(ground * (1.0 - .27 * grass * smoothstep(0.0, .008, share)), straw, .92 * grass * smoothstep(0.0, .09, share));
        light = dot(ground, vec3(.2126, .7152, .0722));
    }
    float reached = smoothstep(0.0, .05, share), ragged = share + mix(.55, .2, bare) * lay.x;
    ground = mix(ground, light * mix(vec3(1.13, .95, .76), vec3(1.03, .98, .92), smoothstep(.08, .30, share)), .85 * reached * smoothstep(0.0, .26, ragged));
    // A pale ground stays a little paler than others.
    float own = .55 + .86 * light / (light + .117);
    float near = smoothstep(.62, .92, share), dusted = 1.0 - smoothstep(.07, .27, share);
    own *= 1.0 - .25 * bare * dusted;
    // Neither end is reached at once, or the darkest patches would lie there as flat plates.
    float depth = .08 + .16 * near - .44 * dusted + (5.4 + 2.2 * near) * lay.x, burnt = .5 + .5 * depth * inversesqrt(1.0 + depth * depth);
    vec3 burned = mix(mix(vec3(.176, .163, .146), vec3(.084, .0755, .066), min(2.0 * burnt, 1.0)), vec3(.018, .017, .016), max(2.0 * burnt - 1.0, 0.0));
    float ash = .80 * smoothstep(.03, .36, lay.y + .10 * (.5 - tex) - .35 * max(lay.x, 0.0)) * (1.0 - .5 * dusted);
    deposit.albedo = grain * mix(burned * own, vec3(.245, .238, .227) * sqrt(own), ash);
    // Ash dulls what the heat has fused: bare, it would mirror the sky in pale patches on ground as black as this.
    deposit.roughness = max(deposit.roughness, .9);
    deposit.coverage = .95 * reached * smoothstep(0.0, mix(.28, .08, bare), ragged);
    return smoothstep(.66, .96, burnt) * (1.0 - ash) * deposit.coverage;
}

// The plants that a strike's scorch reaches and leaves standing dry out and char; soot blackens everything else that stands there.
float sooted(float burnt) { return smoothstep(.07, .36, burnt); }
vec3 charred(vec3 colour, float burnt, bool plant) {
    float light = dot(colour, vec3(.2126, .7152, .0722));
    // Soot makes pale and dark alike: a white wall ends little brighter than a brown one.
    if (!plant) {
        colour = mix(colour, light * vec3(1.05, 1.0, .93), .92 * smoothstep(.02, .15, burnt));
        return mix(colour, (.025 + .06 * light) * vec3(1.05, 1.0, .93), .94 * sooted(burnt));
    }
    colour = mix(colour, light * vec3(1.15, .98, .66), .85 * smoothstep(0.0, .15, burnt));
    return mix(colour, light * vec3(.24, .21, .18), smoothstep(.12, .5, burnt));
}

// A mark's height over the undisturbed ground in metres, fading with its coverage.
float scarHeight(vec4 scar) { return (2.0 * scar.a - scar.r) * SCAR_RELIEF; }

#ifdef GROUND_DAMAGE_FRAGMENT
vec3 cellNoise(vec2 cells); // mesh.frag: three independent values, blended between cells one unit wide

// Noise in patches some metres wide and drawn out away from ground zero, as wide at any distance from it.
float blastRays(vec3 ray, float wide, float long_, vec2 seed) {
    float level = log2(max(ray.z, wide) / wide), n = floor(level), f = smoothstep(0.0, 1.0, level - n);
    float a = cellNoise(ray.xy * (exp2(n) + ray.z / long_) + seed + 7.3 * n).r, b = cellNoise(ray.xy * (exp2(n + 1.0) + ray.z / long_) + seed + 7.3 * (n + 1.0)).r;
    return .5 + (mix(a, b, f) - .5) * inversesqrt(f * f + (1.0 - f) * (1.0 - f));
}
// Where the ground has burnt deep (x) and where ash lies on it (y), both from about -.4 to .4: patches of every size from a hundred metres
// down to grit, without a direction. Only in some sectors, and broken there, a faint trace of the blast's way outward lies over them; none
// in the crater, on a wall (flat_ 0) or far out.
vec2 blastLay(vec4 strike, vec2 metres, float share, float flat_, float pixel) {
    vec2 bent = metres + 16.0 * (cellNoise(metres / 41.0 + .3).rg - .5);
    vec2 lay = .30 * cellNoise(bent / 97.0 + 4.9).rg + .30 * cellNoise(mat2(.8, -.6, .6, .8) * bent / 38.0 + 1.7).rg
          + .28 * cellNoise(mat2(.28, -.96, .96, .28) * bent / 15.0 + 2.3).rg + .24 * cellNoise(mat2(.6, .8, -.8, .6) * metres / 6.1 + 5.3).rg
          + .17 * cellNoise(metres / 2.6 + .7).rg - .645;
    // Loose grit, as far as the pixels (metres each) can show it.
    float fine = 1.0 - smoothstep(.12, .35, pixel), grit = cellNoise(mat2(.6, -.8, .8, .6) * metres / 1.1).r - .5;
    if (fine > 0.0) { grit += .8 * fine * (cellNoise(metres / .37 + 2.9).g - .5); }
    lay += vec2(.10, -.10) * grit;
    float way = flat_ * smoothstep(.18, .42, share) * (1.0 - smoothstep(.86, .97, share));
    if (way > 0.0) {
        way *= smoothstep(.50, .74, cellNoise(strike.xy * 1.7 + strike.z / 260.0 + 5.5).r) * smoothstep(.40, .70, cellNoise(metres / 47.0 + 8.1).b);
        if (way > 0.0) {
            vec3 ray = vec3(strike.xy, max(strike.z, 1.0));
            way *= .45 * blastRays(ray, 11.0, 58.0, vec2(3.7)) + .33 * blastRays(ray, 4.3, 24.0, vec2(11.3)) + .22 * blastRays(ray, 1.7, 10.0, vec2(23.1)) - .5;
        }
    }
    // Behind what kept the heat off, and wherever less of it came, more has only been dusted (GpuGroundDamage#shade).
    float more = .25 * clamp(share - strike.w, -.4, .4);
    // Dust and ash lie on what is flat; a steep face keeps the bare soot, or a low sun would pick it out, pale among the burnt ground.
    float steep = (1.0 - flat_) * smoothstep(.04, .30, share);
    return lay + vec2(.35 * way + more + .24 * steep, -.25 * way - more - .30 * steep);
}

// A few patches of what a strike has burnt smoulder on: a soft red glow some metres wide, uneven like coals under ash.
vec3 smoulder(vec2 world, float metre) {
    float heat = u_groundScorch.y, burnt = heat > 0.0 ? groundScorches(world).x : 0.0;
    if (burnt < .5) return vec3(0.0);
    vec2 metres = world / metre;
    float patch_ = .6 * cellNoise(metres / 11.0 + 3.1).r + .4 * cellNoise(metres / 3.7).g;
    float live = smoothstep(1.0 - .5 * heat, 1.30 - .5 * heat, patch_) * smoothstep(.5, .75, burnt), coals = cellNoise(metres / .9).b;
    return live * live * (.03 + .16 * coals * coals) * heat * vec3(1.0, .15, .015);
}

// A mark and its height's slope along the page. Only pixels inside a mark read the two neighbours. They lie over a
// texel away, as closer ones would show the filter's facets, and within the page's border. Glass is smooth, so its
// neighbours lie farther apart: its highlights would show the steps of an eight-bit height.
vec4 scarAt(vec3 page, mat2 gradient, out vec2 slope) {
    vec4 scar = textureGrad(u_groundDamage, page, gradient[0], gradient[1]);
    slope = vec2(0.0);
    if (scar.r > 0.0) {
        float texels = GROUND_DAMAGE_TILE * max(length(gradient[0]), length(gradient[1]));
        float apart = clamp(texels, 1.2 + 2.4 * scar.b / scar.r, .75 * GROUND_DAMAGE_BORDER) / GROUND_DAMAGE_TILE;
        vec2 near = vec2(scarHeight(textureGrad(u_groundDamage, page + vec3(apart, 0.0, 0.0), gradient[0], gradient[1])),
              scarHeight(textureGrad(u_groundDamage, page + vec3(0.0, apart, 0.0), gradient[0], gradient[1])));
        slope = (near - scarHeight(scar)) / (apart * SCAR_PAGE_METRES);
    }
    return scar;
}

// Derivatives of (world.x, -world.y) before the material branches and tile wrapping.
vec4 groundDamageAt(vec2 world, mat2 mapGradient, out vec3 slope) {
    slope = vec3(0.0);
#else
vec4 groundDamageAt(vec2 world) {
#endif
    if (u_groundDamageSize.x <= 0.0) return vec4(0.0);
    vec2 position = vec2(world.x, -world.y) / u_groundDamageGrid.x;
    ivec2 bytes = ivec2(groundDamageEntry(ivec2(floor(position))).rg * 255.0 + .5);
    int layer = bytes.x + bytes.y * 256;
    if (layer == 0) return vec4(0.0);
    vec2 uv = (fract(position) * GROUND_DAMAGE_INNER + GROUND_DAMAGE_BORDER) / GROUND_DAMAGE_TILE;
#ifdef GROUND_DAMAGE_FRAGMENT
    mat2 gradient = mapGradient * (GROUND_DAMAGE_INNER / (GROUND_DAMAGE_TILE * u_groundDamageGrid.x));
    vec4 scar = scarAt(vec3(uv, float(layer)), gradient, slope.xy);
    slope.y = -slope.y;
    return scar;
#else
    return textureLod(u_groundDamage, vec3(uv, float(layer)), 0.0);
#endif
}

float groundScarCover(vec4 damage) {
    // Opaque, dark cores clear the turf; lighter debris and low-strength singeing retain some blades.
    return smoothstep(.04, .95, damage.r - damage.g * .45);
}
