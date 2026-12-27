// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
layout(location=0) in vec3 world;
layout(location=1) in vec3 direction;
layout(location=2) in vec2 v_coverData;
#ifdef REED_PASS
layout(location=3) in vec2 texCoord;
layout(location=4) flat in vec2 v_coverFade;
layout(binding=0) uniform texture2DArray albedoMap;
layout(binding=18) uniform sampler plantFilter;
#else
layout(location=3) in vec3 pigment;
layout(location=4) flat in vec3 v_coverRoot;
layout(binding=1) uniform texture2DArray finishMap;
layout(binding=16) uniform sampler groundFilter;
#endif
layout(location=5) flat in uint objectID;
layout(location=6) in vec3 lightPosition;
layout(location=0) out vec4 outColor;
layout(location=1) out uint outID;
#define specularAntialiasingFlag
// COVER_LIGHTING

void main() {
#ifdef REED_PASS
    const bool grounded = false;
#else
    // Grass follows the ground normal on both sides, and a crop's round stems and ears light alike from every side.
    // Crop ribbons tilt their visible normal up.
    bool grounded = v_coverData.x < .5;
#endif
    vec3 V = towardEye(world);
#ifdef REED_PASS
    bool turns = true;
#else
    bool turns = v_coverData.x > 1.0;
#endif
    vec3 leaf = normalize(direction) * (gl_FrontFacing || !turns ? 1.0 : -1.0);
    vec3 N = grounded ? leaf : normalize(mix(vec3(0.0, 0.0, 1.0), leaf, .45));
    float facing = dot(N, V);
    if (grounded && facing < .05) { N = normalize(N + V * (.05 - facing)); }
    float variance = specularVariance(N);
#ifdef REED_PASS
    // Sample before any discard. Adjacent detail levels own complementary intervals of the same pixel mask.
    vec4 plant = texture(sampler2DArray(albedoMap, plantFilter), vec3(texCoord, u_groundMap.y));
    float coverage = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(.06711056, .00583715))));
    if (coverage < v_coverFade.x || coverage >= v_coverFade.y || plant.a < .32) { discard; }
    // The bent clump supplies the material frame, even on the camera-facing distant card.
    if (facing < 0.0) { N = -N; }
    // Each card stands for many leaves turned every way. Seen edge-on, its one flat plane would mirror the sun and
    // flash white.
    N = normalize(N + V * max(0.0, .4 - abs(facing)));
    float rough = max(u_groundMap.z, .8);
    vec3 pigment = plant.rgb;
#else
    vec3 dx = dFdx(world), dy = dFdy(world);
    vec3 face = visibleFace(dx, dy, V);
    if (!grounded) { N = shadingNormal(N, face, V); }

    // A maize leaf's pale midrib, no finer than a pixel.
    float rib = abs(v_coverData.x - 2.0), fine = fwidth(v_coverData.x);
    vec3 pigment = v_coverData.x <= 1.0 ? pigment
          : mix(pigment, pigment * vec3(1.7, 1.55, 1.9),
                (1.0 - smoothstep(.05, .09 + fine, rib)) * min(1.0, .14 / max(fine, .001)));

    // Filter the root's finish by the blade's screen footprint. Crops keep their dry leaf finish.
    float rough = .86;
    if (grounded && u_coverParams.w >= 0.0) {
        vec4 entry = u_terrain[int(u_coverParams.w)];
        vec2 scale = vec2(entry.y, -entry.y);
        vec3 uv = vec3(v_coverRoot.xy * scale, entry.x);
        scale /= u_boardScale.z;
        rough = patchRead(finishMap, groundPatch(uv), mat2(dx.xy * scale, dy.xy * scale)).g * entry.z;
    }
#endif
    // Apply the same wet pigment and downhill grade as the ground under the blades.
    vec3 leafColor = materialReflectance(wetAlbedo(pigment, .25 * u_wetness));
    float level = min(world.z / u_boardScale.y, 0.0);
#ifndef REED_PASS
    if (v_coverRoot.z > 0.0) { level = v_coverRoot.z; }
#endif
#ifndef REED_PASS
    // Turf is the ground's own colour. Crops keep theirs, as trees do.
    if (grounded) { leafColor = tintedGround(leafColor, 1.0); }
#endif
    leafColor = levelGrade(leafColor, level, MEADOW_STOPS, 1.0);
    // A wet blade gleams along its midrib only: a full film would strew the meadow with sparks.
    float film = .3 * u_wetness;
    rough = boardRoughness(mix(clamp(rough, MIN_ROUGHNESS, 1.0), .06, film), variance);
    vec3 linear = boardBlade(leafColor, N, N, V, rough, film, v_coverData.y);
#ifdef REED_PASS
    linear += u_coverRun.rgb;
#else
    // A crop hides the ground's line. Draw it on the plants at their own height, wide enough to hold over their gaps.
    // Its own light and dark hide a faint line, so it takes the shade of three. It lies on the ears and top leaves: the
    // stalks at a field's open side would stand there black.
    linear *= grounded ? terrainGrid(v_coverRoot.xy * (u_boardScale.z / u_boardScale.x))
          : mix(1.0, pow(terrainGrid(world.xy / u_boardScale.x, .022), 3.5), smoothstep(.2, .6, v_coverData.y));
#endif
    outColor = vec4(toDisplay(exposed(linear)), 1.0);
    outID = objectID;
}
