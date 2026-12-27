#version 450
layout(location = 0) out vec4 fragColor;
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Camera-facing puffs, droplets and mist launched by the dedicated spray vertex path.
layout(location=0) in vec3 world;
layout(location=1) in vec2 v_diffuseUV;
layout(location=2) flat in vec4 v_color;
layout(location=3) flat in float palette;
layout(location=4) flat in vec3 sunward;
layout(location=6) in vec3 lightPosition;
layout(binding=7) uniform sampler2DArray u_surfaceNoise;
layout(input_attachment_index=0, set=1, binding=0) uniform subpassInput sceneDepth;
#define WATER_DETAIL 0.0
// SPRAY_LIGHTING

void main() {
    waterStill = waterCoast = 0.0;
    vec4 mixture = waterPalette(palette);
    vec3 dx = dFdx(world / u_boardScale.x), dy = dFdy(world / u_boardScale.x);
    float pixels = inversesqrt(max(1e-10, max(dot(dx, dx), dot(dy, dy))));
    float effects = 1.0, detail = clamp((pixels - 28.0) / 60.0, 0.0, 1.0);
    float alpha;
    // Spray where a fall lands (GpuWaterfall): dense white puffs bursting up, bright droplets flung out in arcs
    // and mist billowing away, each particle a camera-facing quad that the vertex shader launched. Its colour
    // carries age, size seed, whether it is in the air and its kind.
    float age = v_color.r;
    float mist = step(0.75, v_color.a), droplet = step(0.25, v_color.a) - mist;
    vec2 corner = v_diffuseUV * 2.0 - 1.0;
    float ragged = texture(u_surfaceNoise, vec3(v_diffuseUV * mix(0.45, 0.3, mist) + v_color.g * 7.31 + age * 0.15, WATER_DETAIL)).b;
    float grain = texture(u_surfaceNoise, vec3(v_diffuseUV * 1.3 + v_color.g * 3.7 - age * 0.3, WATER_DETAIL)).b;
    // Puffs and mist are ragged and soft; a droplet is a small, crisp streak along its flight.
    float radius = length(corner);
    float soft = 1.0 - smoothstep(mix(0.15, 0.0, mist), 1.0, radius + (ragged - 0.5) * 0.9);
    soft *= 1.0 - smoothstep(mix(.72, .30, mist), 1.0, radius);
    float bead = (1.0 - smoothstep(0.1, 1.0, radius)) * (0.45 + 0.55 * smoothstep(-1.0, 0.6, corner.y));
    float shape = mix(soft, bead, droplet);
    // Puffs burst out dense and thin as they scatter; droplets stay bright until they drop back; mist swells and
    // fades away.
    float fade = smoothstep(0.0, mix(.06, .22, mist), age) * (1.0 - smoothstep(mix(mix(0.55, 0.8, droplet), 0.6, mist), 1.0, age))
          * v_color.b;
    float density = mix(mix(.86 * mix(.48, 1.0, grain), .97, droplet), .74, mist);
    alpha = shape * fade * density * mix(0.6, 1.0, detail) * effects;
    // Fade into the actual receiving pool or rock in metres. A hard depth cut
    // across a camera-facing puff otherwise draws a horizontal step in the mist.
    float z = subpassLoad(sceneDepth).r;
    float gap = (gl_FragCoord.z - z) / length(waterDepthGradient(z));
    float softness = mix(mix(.9 + 3.0 * age, .06, droplet), 8.0, mist) * u_boardScale.z;
    alpha *= smoothstep(0.0, softness, gap);
    // A billow is round: the side away from the sun lies in its own shade. Spray scatters sunlight forward,
    // so it glows when seen against the sun.
    vec2 at = v_diffuseUV * .8 + v_color.g * 5.7 + age * .1;
    float relief = texture(u_surfaceNoise, vec3(at, WATER_DETAIL)).b - texture(u_surfaceNoise, vec3(at + .05 * sunward.xy, WATER_DETAIL)).b;
    float lit = clamp(.5 + .5 * dot(vec3(corner, sqrt(max(0.0, 1.0 - dot(corner, corner)))), sunward) + 1.6 * relief, 0.0, 1.0);
    // Large sprites overlap in the mist. Light only what shows of them.
    if (alpha < .004) discard;
    vec3 sky = u_illumination[1].rgb;
    vec3 sunlight = sunlightAt(world);
    float incidence = max(0.0, -normalize(u_light[2].xyz).z);
    vec3 sun = directLight(sunlight, incidence);
    vec3 whiteLight = sky + max(sun, sunlight * .5) * incidence;
    float against = max(0.0, -sunward.z);
    // Mist in the shade gathers light from all sides and still stands out against dark rock.
    vec3 mistLight = sky * mix(1.1, 1.45, mist) + (whiteLight - sky) * mix(mix(.20, 1.04, lit), 1.15, droplet)
          + sunlight * (mix(.10, .24, mist) * incidence) + sun * (against * against * .5);
    // Bursts stand at different depths in the spray, some in the shade of others.
    mistLight *= mix(mix(.66, 1.06, smoothstep(.1, .8, fract(v_color.g * 7.0))), 1.0, max(droplet, mist));
    vec3 froth = waterFroth(mixture, .51 + .19 * droplet - .31 * mist);
    vec3 color = froth * mistLight * mix(mix(mix(.86, 1.06, grain), 1.25, droplet), mix(.84, 1.06, smoothstep(.15, .75, ragged)), mist);
    fragColor = vec4(exposed(color) * alpha, alpha);
}
