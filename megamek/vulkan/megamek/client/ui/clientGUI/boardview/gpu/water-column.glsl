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
// The surface never hides more than this share of what lies below it, so units stay readable in deep water. Beds
// take the rest of their column's absorption themselves, which keeps the look of the water physical.
const float WATER_MAX_OPACITY = 0.5;
// Still, coastal water hides more: a bed is tinted as under running water whatever lies over it (its hex cannot follow
// the surface's gradual change of kind), so the coast's veil is the surface's own, up to this share.
const float WATER_COAST_OPACITY = 0.75;

// Clear water comes in three kinds that grade into one another, at 6 m a level. A river or a pond (waterCoast 0) is
// green: dissolved plant matter takes the blue faster than the green, and its stones fade out within 6 m. A sea or a
// large lake along its coast (waterCoast 1) is clear, turquoise over its sand and teal below. Far from land
// (waterOpen 1) it is the open sea, blue. Whoever shades water sets both before these functions (waterSea,
// waterOffshore).
float waterCoast = 1.0, waterOpen = 0.0;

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
    vec3 clear = mix(vec3(1.9, .72, .95), vec3(2.6, .42, .34), waterCoast);
    // A dye lets its own colour pass and takes the others.
    clear = max(mix(clear, vec3(dot(clear, vec3(1.0 / 3.0))), waterDye()) - log(max(u_waterTint, .02)), vec3(.4));
    return weights.x * clear + weights.y * vec3(.75, 1.25, 2.4)
          + weights.z * vec3(.7, 1.4, 2.2) + weights.w * vec3(1.8, .82, 2.8);
}
vec3 waterAbsorption(float palette) { return waterAbsorption(waterPalette(palette)); }

// Linear colour of light scattered back out of a deep column lit by white light. Decode the authored palette
// before mixing its constituents; optical transmission and scattered light then share the scene's linear space.
vec3 waterScatter(vec4 weights) {
    vec3 clear = mix(mix(toLinear(vec3(.080, .212, .150)), toLinear(vec3(.016, .300, .410)), waterCoast),
          toLinear(vec3(.010, .170, .360)), waterOpen);
    return weights.x * waterDyed(clear) + weights.y * toLinear(vec3(.50, .36, .20))
          + weights.z * toLinear(vec3(.40, .16, .065)) + weights.w * toLinear(vec3(.17, .30, .055));
}
vec3 waterScatter(float palette) { return waterScatter(waterPalette(palette)); }

// Shallow water over a pale bed glows with the bed's light scattered back through it.
vec3 waterShallows(vec4 weights) {
    vec3 clear = mix(mix(toLinear(vec3(.20, .57, .54)), toLinear(vec3(.18, .58, .58)), waterCoast),
          toLinear(vec3(.08, .62, .66)), waterOpen);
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

// What a submerged surface keeps of its own color: the hue its column passes, less the brightness the surface above
// removes, which is all of it up to WATER_MAX_OPACITY.
vec3 waterBedTint(vec4 palette, float levels) {
    vec3 kept = waterTransmission(palette, levels);
    return kept / max(max(max(kept.r, kept.g), kept.b), 1.0 - WATER_MAX_OPACITY);
}
vec3 waterBedTint(float palette, float levels) { return waterBedTint(waterPalette(palette), levels); }
