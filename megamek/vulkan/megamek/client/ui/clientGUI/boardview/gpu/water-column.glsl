// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// A fixed turn for detail maps, so their wave trains cross the simulated ones. Fixed in the world: a map turning with
// the wind would sweep across the whole board whenever the wind changed.
const mat2 CROSSING = mat2(0.52, 0.85, -0.85, 0.52);

#if !defined(UNIT_SPLASH)
// Project a world-space separation into the reversed depth difference from this
// fragment to depth z. Includes the change in clip.w under perspective.
vec3 waterDepthGradient(mat4 view, float z) {
    vec3 depth = vec3(view[0].z, view[1].z, view[2].z);
    vec3 w = vec3(view[0].w, view[1].w, view[2].w);
    return depth - z * w;
}

vec3 waterDepthGradient(float z) {
    return gl_FragCoord.w * waterDepthGradient(u_view, z);
}
#endif

// Light crosses the column down to the bed and back up to the board camera: optical path per level of depth.
const float WATER_PATH = 1.7;
// The surface never hides more than this share of what lies below it. Units keep the rest, so players find them in
// deep water. Beds take their column's whole absorption, which keeps the look of the water physical.
const float WATER_MAX_OPACITY = 0.5;
// The sea hides more, up to this share.
const float WATER_COAST_OPACITY = 0.75;

// Clear water comes in four kinds that grade into one another, at 6 m a level. A river (waterStill 0) carries silt and
// dissolved plant matter: a dull green that hides its stones within 6 m. A still lake or pond (waterStill 1) is a
// clearer, cooler green. A sea or a large lake along its coast (waterCoast 1) is turquoise over its sand and teal
// below. Far from land (waterOpen 1) it is the open sea, the clearest and blue. Whoever shades water sets all three
// before these functions (waterClearness, waterOffshore).
float waterStill = 1.0, waterCoast = 1.0, waterOpen = 0.0;
vec3 waterKind(vec3 river, vec3 lake, vec3 coast, vec3 open) {
    return mix(mix(mix(river, lake, waterStill), coast, waterCoast), open, waterOpen);
}

// The board file's tint is a dye in clear water. The purer its colour, the more it replaces the water's own green and
// blue; a grey one only lightens or darkens them.
float waterDye() {
    float high = max(u_waterTint.r, max(u_waterTint.g, u_waterTint.b));
    return 1.0 - min(u_waterTint.r, min(u_waterTint.g, u_waterTint.b)) / max(high, .001);
}

// Absorption per level of optical path. Red goes first, which turns shallow water over pale gravel turquoise.
vec4 waterPalette(float palette) {
    vec4 own = vec4(lessThan(abs(vec4(0.0, 1.0, 2.0, 3.0) - palette), vec4(.5)));
    // A dye also takes the place of a planet's own stain. A hazardous liquid keeps its warning colour.
    return mix(own, vec4(1.0, 0.0, 0.0, 0.0), smoothstep(0.0, .3, waterDye()) * (1.0 - own.w));
}

// Marsh, mud and quicksand affect only shallow margins. A coloured liquid retains more of its own hue.
float waterWetShore(vec4 habitat, float depth, vec4 palette) {
    return clamp(dot(habitat.yzw, vec3(3.0)), 0.0, 1.0)
          * (1.0 - smoothstep(.12, .65, depth)) * mix(.45, 1.0, palette.x);
}
float waterSlopeScale(vec4 habitat, float wetShore) {
    float marshShare = habitat.y / max(dot(habitat.yzw, vec3(1.0)), .0001);
    return 1.0 - wetShore * mix(.75, .25, marshShare);
}
vec3 waterSediment(vec4 habitat) {
    return mix(toLinear(vec3(.105, .14, .072)), toLinear(vec3(.24, .195, .105)),
          clamp((habitat.z + habitat.w) / max(dot(habitat.yzw, vec3(1.0)), .0001), 0.0, 1.0));
}

vec3 waterDyed(vec3 clear) {
    return min(mix(clear, vec3(dot(clear, vec3(.2126, .7152, .0722))), waterDye()) * u_waterTint, vec3(.9));
}

vec3 waterAbsorption(vec4 weights) {
    vec3 clear = waterKind(vec3(1.7, .60, .85), vec3(2.0, .50, .66), vec3(2.6, .38, .34), vec3(2.3, .32, .20));
    // A dye lets its own colour pass and takes the others.
    clear = max(mix(clear, vec3(dot(clear, vec3(1.0 / 3.0))), waterDye()) - log(max(u_waterTint, .02)), vec3(.2));
    return weights.x * clear + weights.y * vec3(.75, 1.25, 2.4)
          + weights.z * vec3(.7, 1.4, 2.2) + weights.w * vec3(1.8, .82, 2.8);
}
vec3 waterAbsorption(float palette) { return waterAbsorption(waterPalette(palette)); }

// Linear colour of light scattered back out of a deep column lit by white light. Decode the authored palette
// before mixing its constituents; optical transmission and scattered light then share the scene's linear space.
// The bed's light, scattered once more on its way up, brightens a shallower column. It outlives what a real river lets
// through, so that a player can tell 6 m from 24 m.
vec3 waterScatter(vec4 weights, float levels) {
    vec3 clear = waterKind(toLinear(vec3(.045, .135, .09)), toLinear(vec3(.03, .13, .115)),
          toLinear(vec3(.01, .14, .22)), toLinear(vec3(.008, .09, .32)));
    vec3 lit = waterKind(toLinear(vec3(.24, .385, .285)), toLinear(vec3(.19, .44, .40)),
          toLinear(vec3(.11, .55, .605)), toLinear(vec3(.03, .54, .79)));
    clear += 1.3 * exp(-.83 * levels) * smoothstep(.1, .8, levels) * lit;
    return weights.x * waterDyed(clear) + weights.y * toLinear(vec3(.50, .36, .20))
          + weights.z * toLinear(vec3(.40, .16, .065)) + weights.w * toLinear(vec3(.17, .30, .055));
}

// Shallow water over a pale bed glows with the bed's light scattered back through it.
vec3 waterShallows(vec4 weights) {
    vec3 inland = toLinear(vec3(.20, .57, .54));
    vec3 clear = waterKind(inland, inland, toLinear(vec3(.18, .58, .58)), toLinear(vec3(.08, .62, .66)));
    return weights.x * waterDyed(clear) + weights.y * toLinear(vec3(.66, .44, .20))
          + weights.z * toLinear(vec3(.64, .30, .12)) + weights.w * toLinear(vec3(.32, .50, .12));
}
vec3 waterShallows(float palette) { return waterShallows(waterPalette(palette)); }

// Bubbles scatter white light. The liquid between them keeps some of its shallow-column colour.
// Thin mist loses most of the stain while dense sheets and large droplets retain it.
vec3 waterFroth(vec4 palette, float stain) {
    return mix(toLinear(vec3(.94, .97, 1.0)), 2.0 * waterShallows(palette), stain * (1.0 - palette.x));
}

// Even depth-zero water has only about .056 levels over its bed. Build the tint within that thin column so it
// still reads as water, while fading continuously to clear at the actual waterline. The bed shares this curve.
vec3 waterTransmission(vec4 palette, float levels) {
    // Clear water's stronger absorption needs less of this stand-in column for the same tint.
    float optical = max(levels, 0.0)
          + (0.16 - palette.x * (0.04 + 0.04 * waterCoast)) * smoothstep(0.0, 0.05, levels);
    // Let more of the bed's warm tones through the shallow film. A coloured liquid keeps its stain.
    vec3 absorption = waterAbsorption(palette);
    float shallow = 1.0 - smoothstep(.04, .45, levels);
    vec3 clearer = mix(vec3(-.60, -.66, -.88), vec3(-.3, 0.0, -.55), waterCoast);
    absorption += mix(1.7 * absorption, mix(clearer, .6 * absorption, waterDye()), palette.x) * shallow;
    // A clear channel can pass all the incident light, especially blue over sand.
    return exp(-max(absorption, 0.0) * (optical * WATER_PATH));
}
vec3 waterTransmission(float palette, float levels) { return waterTransmission(waterPalette(palette), levels); }

float waterVeil() { return mix(WATER_MAX_OPACITY, WATER_COAST_OPACITY, waterCoast); }

// What a submerged surface keeps of its own color: the hue its column passes, less the brightness the surface above
// removes, which is all of it up to waterVeil.
// A unit (share {@code unit} of the pixel) keeps its own colours in all that the surface leaves of it.
vec3 waterBedTint(vec4 palette, float levels, float unit) {
    vec3 kept = waterTransmission(palette, levels);
    return mix(kept / max(max(max(kept.r, kept.g), kept.b), 1.0 - waterVeil()), vec3(1.0), unit);
}
vec3 waterBedTint(float palette, float levels, float unit) { return waterBedTint(waterPalette(palette), levels, unit); }
